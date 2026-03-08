package poc.automation.cicdautomation.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import poc.automation.cicdautomation.config.AppConfig;

import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * All interactions with the GitHub REST API v3.
 *
 * <p>Key capabilities:
 * <ul>
 *   <li>List and poll workflow runs</li>
 *   <li>Find the latest run created after a given timestamp</li>
 *   <li>Download job logs and extract version strings via regex</li>
 *   <li>Read and commit gradle.properties changes</li>
 * </ul>
 */
public class GitHubService {

    private static final Logger log = LoggerFactory.getLogger(GitHubService.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final AppConfig.GitHubConfig cfg;
    private final OkHttpClient http;
    private final ObjectMapper om;

    public GitHubService(AppConfig.GitHubConfig cfg) {
        this.cfg = cfg;
        this.http = new OkHttpClient.Builder()
                .addInterceptor(chain -> chain.proceed(
                        chain.request().newBuilder()
                                .header("Authorization", "Bearer " + cfg.token)
                                .header("Accept", "application/vnd.github+json")
                                .header("X-GitHub-Api-Version", "2022-11-28")
                                .build()))
                .build();
        this.om = new ObjectMapper();
    }

    // ── Workflow Runs ────────────────────────────────────────────────────────

    /**
     * Returns the most recent workflow run for the given workflow/branch that
     * was created at or after {@code notBefore}.  Returns empty if none found.
     */
    public Optional<JsonNode> getLatestRunAfter(String repo, String workflowName,
                                                String branch, Instant notBefore)
            throws IOException, InterruptedException {

        // Encode workflow name for URL
        String encodedName = workflowName.replace(" ", "%20");
        String url = String.format("%s/repos/%s/%s/actions/runs?branch=%s&per_page=20",
                cfg.apiBaseUrl, cfg.org, repo, branch);

        JsonNode body = get(url);
        JsonNode runs = body.path("workflow_runs");

        // Find the most recent run with matching workflow name created after threshold
        JsonNode best = null;
        Instant bestTime = null;

        for (JsonNode run : runs) {
            String name = run.path("name").asText("");
            String createdAt = run.path("created_at").asText("");
            if (!name.equals(workflowName)) continue;
            if (createdAt.isEmpty()) continue;

            Instant created = Instant.parse(createdAt);
            if (created.isBefore(notBefore)) continue;
            if (bestTime == null || created.isAfter(bestTime)) {
                best = run;
                bestTime = created;
            }
        }

        return Optional.ofNullable(best);
    }

    /**
     * Polls until a workflow run reaches "completed" status or timeout is reached.
     *
     * @param repo       repository name
     * @param runId      GitHub Actions run ID
     * @param pollMs     polling interval in milliseconds
     * @param timeoutMs  maximum total wait time in milliseconds
     * @return final run node
     */
    public JsonNode waitForRunCompletion(String repo, long runId, long pollMs, long timeoutMs)
            throws IOException, InterruptedException {

        long deadline = System.currentTimeMillis() + timeoutMs;
        log.info("[{}] Waiting for run #{} to complete...", repo, runId);

        while (System.currentTimeMillis() < deadline) {
            JsonNode run = getWorkflowRun(repo, runId);
            String status = run.path("status").asText();
            String conclusion = run.path("conclusion").asText("—");
            log.info("[{}] Run #{} status={} conclusion={}", repo, runId, status, conclusion);

            if ("completed".equalsIgnoreCase(status)) {
                return run;
            }
            Thread.sleep(pollMs);
        }
        throw new RuntimeException(
                String.format("[%s] Timed out waiting for run #%d after %d ms", repo, runId, timeoutMs));
    }

    /** Fetches a single workflow run by ID. */
    public JsonNode getWorkflowRun(String repo, long runId) throws IOException, InterruptedException {
        String url = String.format("%s/repos/%s/%s/actions/runs/%d",
                cfg.apiBaseUrl, cfg.org, repo, runId);
        return get(url);
    }

    // ── Log Extraction ───────────────────────────────────────────────────────

    /**
     * Downloads the log archive for a workflow run, finds the job+step whose
     * name matches {@code stepName}, and applies {@code regex} to extract
     * capture group 1.
     *
     * <p>GitHub logs are returned as a ZIP of text files, one per job.
     *
     * @return extracted version string
     * @throws RuntimeException if the step or pattern is not found
     */
    public String extractVersionFromRunLogs(String repo, long runId,
                                            String stepName, String regex)
            throws IOException, InterruptedException {

        log.info("[{}] Downloading logs for run #{}, looking for step '{}' with regex '{}'",
                repo, runId, stepName, regex);

        // Step 1: get jobs to find the right job ID
        String jobsUrl = String.format("%s/repos/%s/%s/actions/runs/%d/jobs",
                cfg.apiBaseUrl, cfg.org, repo, runId);
        JsonNode jobsBody = get(jobsUrl);

        Long targetJobId = null;
        for (JsonNode job : jobsBody.path("jobs")) {
            for (JsonNode step : job.path("steps")) {
                if (step.path("name").asText("").equals(stepName)) {
                    targetJobId = job.path("id").asLong();
                    log.info("[{}] Found step '{}' in job '{}' (id={})",
                            repo, stepName, job.path("name").asText(), targetJobId);
                    break;
                }
            }
            if (targetJobId != null) break;
        }

        if (targetJobId == null) {
            throw new RuntimeException(
                    String.format("[%s] Step '%s' not found in run #%d", repo, stepName, runId));
        }

        // Step 2: download logs for that specific job
        String logsUrl = String.format("%s/repos/%s/%s/actions/jobs/%d/logs",
                cfg.apiBaseUrl, cfg.org, repo, targetJobId);
        String logs = downloadTextWithRedirect(logsUrl);

        // Step 3: apply regex
        Pattern p = Pattern.compile(regex);
        Matcher m = p.matcher(logs);
        if (m.find()) {
            String version = m.group(1);
            log.info("[{}] Extracted version '{}' from step '{}'", repo, version, stepName);
            return version;
        }

        throw new RuntimeException(
                String.format("[%s] Regex '%s' did not match any line in logs for step '%s'",
                        repo, regex, stepName));
    }

    // ── gradle.properties ────────────────────────────────────────────────────

    /**
     * Reads gradle.properties from the repo, updates the given key to the new
     * version, and commits the change directly to the specified branch.
     *
     * @return the SHA of the new commit
     */
    public String updateGradleProperties(String repo, String branch,
                                         String filePath, String key, String newVersion)
            throws IOException, InterruptedException {

        log.info("[{}] Updating {}: {}={} on branch '{}'",
                repo, filePath, key, newVersion, branch);

        // 1. Read current file
        String fileUrl = String.format("%s/repos/%s/%s/contents/%s?ref=%s",
                cfg.apiBaseUrl, cfg.org, repo, filePath, branch);
        JsonNode fileNode = get(fileUrl);
        String currentSha = fileNode.path("sha").asText();
        String encodedContent = fileNode.path("content").asText().replace("\n", "").replace("\r", "");
        byte[] decoded = Base64.getDecoder().decode(encodedContent);
        String currentContent = new String(decoded);

        // 2. Replace or append the property
        String updatedContent = setProperty(currentContent, key, newVersion);

        // 3. Commit the updated file
        String encodedUpdated = Base64.getEncoder().encodeToString(updatedContent.getBytes());

        ObjectNode body = om.createObjectNode();
        body.put("message", String.format("chore: update %s to %s [ci-orchestrator]", key, newVersion));
        body.put("content", encodedUpdated);
        body.put("sha", currentSha);
        body.put("branch", branch);

        String commitUrl = String.format("%s/repos/%s/%s/contents/%s",
                cfg.apiBaseUrl, cfg.org, repo, filePath);
        JsonNode response = put(commitUrl, body.toString());

        String commitSha = response.path("commit").path("sha").asText();
        log.info("[{}] Committed {}={} → commit SHA {}", repo, key, newVersion, commitSha);
        return commitSha;
    }

    /**
     * In a .properties file body, replaces the line {@code key=...} with
     * {@code key=newValue}. Appends a new line if the key does not exist.
     */
    private String setProperty(String content, String key, String value) {
        Pattern linePattern = Pattern.compile(
                "^(" + Pattern.quote(key) + "\\s*=).*$", Pattern.MULTILINE);
        Matcher m = linePattern.matcher(content);
        if (m.find()) {
            return m.replaceFirst("$1" + Matcher.quoteReplacement(value));
        }
        // Key not present — append it
        String newLine = (content.endsWith("\n") ? "" : "\n") + key + "=" + value + "\n";
        return content + newLine;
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

    private JsonNode put(String url, String jsonBody) throws IOException, InterruptedException {
        RequestBody body = RequestBody.create(jsonBody, JSON);
        Request req = new Request.Builder().url(url).put(body).build();
        try (Response resp = http.newCall(req).execute()) {
            String bodyStr = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException(
                        String.format("PUT %s → HTTP %d: %s", url, resp.code(), bodyStr));
            }
            return om.readTree(bodyStr);
        }
    }

    private JsonNode post(String url, String jsonBody) throws IOException, InterruptedException {
        RequestBody body = RequestBody.create(jsonBody, JSON);
        Request req = new Request.Builder().url(url).post(body).build();
        try (Response resp = http.newCall(req).execute()) {
            String bodyStr = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException(
                        String.format("POST %s → HTTP %d: %s", url, resp.code(), bodyStr));
            }
            return om.readTree(bodyStr);
        }
    }

    /**
     * Follows GitHub's redirect to the actual log file and returns plain text.
     * GitHub log endpoints return HTTP 302 to a time-limited S3 URL.
     */
    private String downloadTextWithRedirect(String url) throws IOException {
        // OkHttp follows redirects automatically; logs come as plain text (not zip for single job)
        Request req = new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + cfg.token)
                .header("Accept", "application/vnd.github+json")
                .build();

        OkHttpClient followClient = http.newBuilder().followRedirects(true).build();
        try (Response resp = followClient.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException(
                        String.format("GET logs %s → HTTP %d", url, resp.code()));
            }
            return resp.body() != null ? resp.body().string() : "";
        }
    }
}
