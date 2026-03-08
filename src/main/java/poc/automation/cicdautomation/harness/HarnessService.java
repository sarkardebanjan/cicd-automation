package poc.automation.cicdautomation.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import poc.automation.cicdautomation.config.AppConfig;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * All interactions with the Harness REST API.
 *
 * <p>Uses the Harness Next-Gen (NG) API:
 * <ul>
 *   <li>Trigger a CD pipeline execution with runtime image tag</li>
 *   <li>Poll the pipeline execution until terminal status</li>
 * </ul>
 *
 * <p>API docs: https://apidocs.harness.io
 */
public class HarnessService {

    private static final Logger log = LoggerFactory.getLogger(HarnessService.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    // Terminal statuses for a Harness pipeline execution
    private static final List<String> TERMINAL_STATUSES =
            List.of("SUCCESS", "FAILED", "ABORTED", "EXPIRED", "ERRORED", "APPROVAL_REJECTED");

    private final AppConfig.HarnessConfig cfg;
    private final OkHttpClient http;
    private final ObjectMapper om;

    public HarnessService(AppConfig.HarnessConfig cfg) {
        this.cfg = cfg;
        this.http = new OkHttpClient.Builder()
                .addInterceptor(chain -> chain.proceed(
                        chain.request().newBuilder()
                                .header("x-api-key", cfg.apiKey)
                                .header("Content-Type", "application/json")
                                .build()))
                .followRedirects(true)
                .build();
        this.om = new ObjectMapper();
    }

    // ── Trigger Pipeline ─────────────────────────────────────────────────────

    /**
     * Triggers a Harness CD pipeline and returns the planExecutionId.
     *
     * @param hCfg        per-repo Harness config (pipelineId, serviceId, env, etc.)
     * @param imageTag    the container image tag to deploy
     * @return planExecutionId (used to poll execution status)
     */
    public String triggerPipeline(AppConfig.LhHarnessConfig hCfg, String imageTag)
            throws IOException, InterruptedException {

        log.info("Triggering Harness pipeline '{}' with imageTag='{}'",
                hCfg.pipelineId, imageTag);

        // Build runtime input YAML — Harness accepts runtime inputs as YAML
        String runtimeInputYaml = buildRuntimeInputYaml(hCfg, imageTag);

        String url = String.format(
                "%s/pipeline/api/pipeline/execute/%s?accountIdentifier=%s&orgIdentifier=%s&projectIdentifier=%s",
                cfg.apiBaseUrl, hCfg.pipelineId,
                cfg.accountId, cfg.orgId, cfg.projectId);

        // Append input set identifiers if present
        if (hCfg.inputSetIds != null && !hCfg.inputSetIds.isEmpty()) {
            url += "&inputSetIdentifiers=" + String.join(",", hCfg.inputSetIds);
        }

        RequestBody body = RequestBody.create(runtimeInputYaml,
                MediaType.get("application/yaml; charset=utf-8"));
        Request req = new Request.Builder().url(url).post(body)
                .header("Content-Type", "application/yaml")
                .build();

        try (Response resp = http.newCall(req).execute()) {
            String bodyStr = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException(String.format(
                        "Harness trigger failed for pipeline '%s' → HTTP %d: %s",
                        hCfg.pipelineId, resp.code(), bodyStr));
            }
            JsonNode root = om.readTree(bodyStr);
            String planExecId = root.path("data").path("planExecution").path("uuid").asText(null);
            if (planExecId == null || planExecId.isEmpty()) {
                // Try alternate response shape
                planExecId = root.path("data").asText(null);
            }
            if (planExecId == null || planExecId.isEmpty()) {
                throw new IOException("Could not extract planExecutionId from response: " + bodyStr);
            }
            log.info("Pipeline '{}' triggered → planExecutionId={}", hCfg.pipelineId, planExecId);
            return planExecId;
        }
    }

    // ── Poll Execution ───────────────────────────────────────────────────────

    /**
     * Polls a pipeline execution until it reaches a terminal state or times out.
     *
     * @param planExecutionId Harness execution ID returned by triggerPipeline
     * @param pollMs          polling interval in milliseconds
     * @param timeoutMs       maximum wait time in milliseconds
     * @return final execution status string (e.g. "SUCCESS", "FAILED")
     */
    public String waitForExecution(String pipelineId, String planExecutionId,
                                   long pollMs, long timeoutMs)
            throws IOException, InterruptedException {

        long deadline = System.currentTimeMillis() + timeoutMs;
        log.info("Waiting for Harness execution '{}' (pipeline='{}')...",
                planExecutionId, pipelineId);

        while (System.currentTimeMillis() < deadline) {
            String status = getExecutionStatus(planExecutionId);
            log.info("Pipeline '{}' execution '{}' → status={}",
                    pipelineId, planExecutionId, status);

            if (TERMINAL_STATUSES.contains(status.toUpperCase())) {
                return status;
            }
            Thread.sleep(pollMs);
        }

        throw new RuntimeException(String.format(
                "Timed out waiting for Harness execution '%s' (pipeline='%s') after %d ms",
                planExecutionId, pipelineId, timeoutMs));
    }

    // ── Get Execution Detail ─────────────────────────────────────────────────

    public String getExecutionStatus(String planExecutionId)
            throws IOException, InterruptedException {

        String url = String.format(
                "%s/pipeline/api/pipelines/execution/%s?accountIdentifier=%s&orgIdentifier=%s&projectIdentifier=%s",
                cfg.apiBaseUrl, planExecutionId,
                cfg.accountId, cfg.orgId, cfg.projectId);

        JsonNode root = get(url);
        // Response: data.pipelineExecutionSummary.status
        String status = root.path("data")
                .path("pipelineExecutionSummary")
                .path("status").asText("UNKNOWN");
        return status;
    }

    public String getExecutionUrl(String planExecutionId) {
        return String.format(
                "%s/account/%s/cd/orgs/%s/projects/%s/pipelines/executions/%s/pipeline",
                cfg.apiBaseUrl, cfg.accountId, cfg.orgId, cfg.projectId, planExecutionId);
    }

    // ── Runtime Input YAML ───────────────────────────────────────────────────

    /**
     * Builds the Harness runtime input YAML block for a pipeline execution.
     *
     * <p>Shape expected by Harness NG:
     * <pre>
     * pipeline:
     *   identifier: &lt;pipelineId&gt;
     *   stages:
     *     - stage:
     *         identifier: deploy
     *         spec:
     *           serviceConfig:
     *             serviceDefinition:
     *               spec:
     *                 artifacts:
     *                   primary:
     *                     spec:
     *                       tag: &lt;imageTag&gt;
     * </pre>
     *
     * <p><b>Adjust the YAML structure to match your actual Harness pipeline definition.</b>
     * The exact path depends on how your pipeline's artifact input is parameterised.
     */
    private String buildRuntimeInputYaml(AppConfig.LhHarnessConfig hCfg, String imageTag) {
        // Merge configured runtimeInputs, overriding imageTag
        Map<String, String> inputs = new java.util.LinkedHashMap<>();
        if (hCfg.runtimeInputs != null) inputs.putAll(hCfg.runtimeInputs);
        inputs.put("imageTag", imageTag);

        // Build a minimal runtime input YAML.
        // !! Customise the YAML path below to match your Harness pipeline structure !!
        StringBuilder sb = new StringBuilder();
        sb.append("pipeline:\n");
        sb.append("  identifier: ").append(hCfg.pipelineId).append("\n");
        sb.append("  variables:\n");
        for (Map.Entry<String, String> e : inputs.entrySet()) {
            sb.append("    - name: ").append(e.getKey()).append("\n");
            sb.append("      value: \"").append(e.getValue()).append("\"\n");
        }
        return sb.toString();
    }

    // ── HTTP Helpers ─────────────────────────────────────────────────────────

    private JsonNode get(String url) throws IOException, InterruptedException {
        Request req = new Request.Builder().url(url).get().build();
        try (Response resp = http.newCall(req).execute()) {
            String bodyStr = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException(
                        String.format("GET %s → HTTP %d: %s", url, resp.code(), bodyStr));
            }
            return om.readTree(bodyStr);
        }
    }
}
