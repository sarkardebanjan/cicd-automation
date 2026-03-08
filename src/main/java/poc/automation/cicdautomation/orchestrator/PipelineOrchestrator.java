package poc.automation.cicdautomation.orchestrator;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import poc.automation.cicdautomation.config.AppConfig;
import poc.automation.cicdautomation.github.GitHubService;
import poc.automation.cicdautomation.harness.HarnessService;
import poc.automation.cicdautomation.report.OrchestrationResult;
import poc.automation.cicdautomation.report.OrchestrationResult.LhRepoResult;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;

/**
 * Central coordinator that drives the entire 6-step CI/CD pipeline.
 *
 * <pre>
 *  Step 1 → Monitor App-1abc-DOTORI Snapshot Workflow until success
 *  Step 2 → Extract version string from Publish step logs
 *  Step 3 → Commit updated version into gradle.properties for all N LH repos
 *  Step 4 → Monitor N Snapshot Workflows in parallel; extract image versions
 *  Step 5 → Trigger Harness deployments for all N components
 *  Step 6 → Poll Harness executions in parallel; emit final success/failure report
 * </pre>
 */
public class PipelineOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(PipelineOrchestrator.class);

    private final AppConfig cfg;
    private final GitHubService github;
    private final HarnessService harness;

    // Executor for parallelising LH repo operations
    private final ExecutorService executor;

    public PipelineOrchestrator(AppConfig cfg) {
        this.cfg = cfg;
        this.github = new GitHubService(cfg.github);
        this.harness = new HarnessService(cfg.harness);
        this.executor = Executors.newFixedThreadPool(
                Math.max(cfg.lhRepos.size(), 1), r -> {
                    Thread t = new Thread(r, "lh-worker");
                    t.setDaemon(true);
                    return t;
                });
    }

    // ── Entry point ─────────────────────────────────────────────────────────

    public OrchestrationResult run(Instant triggerTime) throws Exception {
        OrchestrationResult result = new OrchestrationResult();
        result.sourceRepo = cfg.sourceRepo.name;

        try {
            // ── STEP 1: Wait for source repo Snapshot Workflow ───────────────
            log.info("═══ STEP 1 ─ Waiting for source Snapshot Workflow ═══");
            JsonNode sourceRun = waitForSourceWorkflow(triggerTime, result);

            // ── STEP 2: Extract version string from Publish step ─────────────
            log.info("═══ STEP 2 ─ Extracting version from Publish step ═══");
            String sourceVersion = extractSourceVersion(sourceRun, result);

            // ── STEP 3: Commit version into all LH repos ─────────────────────
            log.info("═══ STEP 3 ─ Committing version {} to {} LH repos ═══",
                    sourceVersion, cfg.lhRepos.size());
            List<LhRepoResult> lhResults = commitToLhRepos(sourceVersion);
            result.lhResults.addAll(lhResults);

            // ── STEP 4: Monitor LH Snapshot Workflows in parallel ─────────────
            log.info("═══ STEP 4 ─ Monitoring {} LH Snapshot Workflows ═══",
                    cfg.lhRepos.size());
            Instant postCommitTime = Instant.now();
            monitorLhWorkflows(lhResults, postCommitTime);

            // ── STEP 5 + 6: Trigger & monitor Harness deployments ─────────────
            log.info("═══ STEP 5+6 ─ Triggering and monitoring Harness deployments ═══");
            triggerAndMonitorDeployments(lhResults);

        } catch (Exception e) {
            log.error("Orchestration failed with unrecoverable error", e);
            result.overallStatus = OrchestrationResult.OverallStatus.FAILURE;
        } finally {
            executor.shutdownNow();
            result.finish();
        }

        return result;
    }

    // ── Step 1 ───────────────────────────────────────────────────────────────

    private JsonNode waitForSourceWorkflow(Instant triggerTime, OrchestrationResult result)
            throws IOException, InterruptedException {

        AppConfig.SourceRepoConfig src = cfg.sourceRepo;
        long pollMs = cfg.polling.intervalSeconds * 1000L;
        long timeoutMs = cfg.polling.workflowTimeoutMinutes * 60_000L;
        long initialDelay = cfg.polling.initialDelaySeconds * 1000L;
        long deadline = System.currentTimeMillis() + timeoutMs;

        log.info("Watching for '{}' workflow on branch '{}' in repo '{}'",
                src.snapshotWorkflowName, src.branch, src.name);
        Thread.sleep(initialDelay);

        // Poll until we find a run created after triggerTime
        JsonNode run = null;
        while (System.currentTimeMillis() < deadline) {
            Optional<JsonNode> opt = github.getLatestRunAfter(
                    src.name, src.snapshotWorkflowName, src.branch, triggerTime);
            if (opt.isPresent()) {
                run = opt.get();
                log.info("Found source run #{} ({})", run.path("run_number").asInt(),
                        run.path("status").asText());
                break;
            }
            log.info("No run found yet for '{}', retrying in {}s...",
                    src.name, cfg.polling.intervalSeconds);
            Thread.sleep(pollMs);
        }

        if (run == null) {
            throw new RuntimeException("Timed out waiting for source workflow run to appear");
        }

        long runId = run.path("id").asLong();
        result.sourceWorkflowRunId = runId;
        result.sourceWorkflowUrl = run.path("html_url").asText();

        // Now wait for it to complete
        JsonNode completedRun = github.waitForRunCompletion(
                src.name, runId, pollMs, timeoutMs);

        result.sourceWorkflowConclusion = completedRun.path("conclusion").asText();
        if (!"success".equalsIgnoreCase(result.sourceWorkflowConclusion)) {
            throw new RuntimeException(
                    "Source workflow run #" + runId + " ended with conclusion: "
                    + result.sourceWorkflowConclusion);
        }

        log.info("Source workflow run #{} completed successfully ✓", runId);
        return completedRun;
    }

    // ── Step 2 ───────────────────────────────────────────────────────────────

    private String extractSourceVersion(JsonNode sourceRun, OrchestrationResult result)
            throws IOException, InterruptedException {

        AppConfig.SourceRepoConfig src = cfg.sourceRepo;
        long runId = sourceRun.path("id").asLong();

        String version = github.extractVersionFromRunLogs(
                src.name, runId, src.publishStepName, src.publishVersionRegex);

        result.extractedSourceVersion = version;
        log.info("Extracted source version: {}", version);
        return version;
    }

    // ── Step 3 ───────────────────────────────────────────────────────────────

    private List<LhRepoResult> commitToLhRepos(String sourceVersion)
            throws InterruptedException, ExecutionException {

        List<Callable<LhRepoResult>> tasks = new ArrayList<>();

        for (AppConfig.LhRepoConfig lhCfg : cfg.lhRepos) {
            tasks.add(() -> {
                LhRepoResult r = new LhRepoResult();
                r.repoName = lhCfg.name;
                try {
                    String sha = github.updateGradleProperties(
                            lhCfg.name,
                            lhCfg.branch,
                            lhCfg.gradlePropertiesPath,
                            lhCfg.versionPropertyKey,
                            sourceVersion);
                    r.gradleCommitSha = sha;
                    r.gradleCommitSuccess = true;
                    log.info("[{}] gradle.properties updated ✓ (commit {})", lhCfg.name, sha);
                } catch (Exception e) {
                    r.gradleCommitSuccess = false;
                    r.gradleCommitError = e.getMessage();
                    log.error("[{}] Failed to update gradle.properties: {}", lhCfg.name, e.getMessage());
                }
                return r;
            });
        }

        List<Future<LhRepoResult>> futures = executor.invokeAll(tasks);
        List<LhRepoResult> results = new ArrayList<>();
        for (Future<LhRepoResult> f : futures) {
            results.add(f.get());
        }
        return results;
    }

    // ── Step 4 ───────────────────────────────────────────────────────────────

    private void monitorLhWorkflows(List<LhRepoResult> lhResults, Instant postCommitTime)
            throws InterruptedException, ExecutionException {

        long pollMs = cfg.polling.intervalSeconds * 1000L;
        long timeoutMs = cfg.polling.workflowTimeoutMinutes * 60_000L;
        long initialDelay = cfg.polling.initialDelaySeconds * 1000L;

        Thread.sleep(initialDelay);

        List<Callable<Void>> tasks = new ArrayList<>();

        for (int i = 0; i < cfg.lhRepos.size(); i++) {
            final AppConfig.LhRepoConfig lhCfg = cfg.lhRepos.get(i);
            final LhRepoResult repoResult = lhResults.get(i);

            if (!repoResult.gradleCommitSuccess) {
                log.warn("[{}] Skipping workflow monitor — gradle commit failed", lhCfg.name);
                repoResult.snapshotError = "Skipped: gradle commit failed";
                continue;
            }

            tasks.add(() -> {
                try {
                    long deadline = System.currentTimeMillis() + timeoutMs;

                    // Wait for workflow run to appear
                    JsonNode run = null;
                    while (System.currentTimeMillis() < deadline) {
                        Optional<JsonNode> opt = github.getLatestRunAfter(
                                lhCfg.name, lhCfg.snapshotWorkflowName,
                                lhCfg.branch, postCommitTime);
                        if (opt.isPresent()) {
                            run = opt.get();
                            break;
                        }
                        log.info("[{}] Waiting for Snapshot Workflow run to appear...", lhCfg.name);
                        Thread.sleep(pollMs);
                    }

                    if (run == null) {
                        throw new RuntimeException("Timed out waiting for workflow run");
                    }

                    long runId = run.path("id").asLong();
                    repoResult.snapshotWorkflowRunId = runId;
                    repoResult.snapshotWorkflowUrl = run.path("html_url").asText();
                    log.info("[{}] Found Snapshot Workflow run #{}", lhCfg.name, runId);

                    // Wait for completion
                    JsonNode completedRun = github.waitForRunCompletion(
                            lhCfg.name, runId, pollMs, timeoutMs);
                    repoResult.snapshotConclusion = completedRun.path("conclusion").asText();

                    if (!"success".equalsIgnoreCase(repoResult.snapshotConclusion)) {
                        repoResult.snapshotSuccess = false;
                        repoResult.snapshotError = "Workflow conclusion: " + repoResult.snapshotConclusion;
                        log.warn("[{}] Snapshot Workflow failed: {}", lhCfg.name, repoResult.snapshotConclusion);
                        return null;
                    }

                    // Extract image version
                    String imageVersion = github.extractVersionFromRunLogs(
                            lhCfg.name, runId,
                            lhCfg.publishImageStepName,
                            lhCfg.publishImageVersionRegex);

                    repoResult.extractedImageVersion = imageVersion;
                    repoResult.snapshotSuccess = true;
                    log.info("[{}] Snapshot Workflow success ✓ imageVersion={}", lhCfg.name, imageVersion);

                } catch (Exception e) {
                    repoResult.snapshotSuccess = false;
                    repoResult.snapshotError = e.getMessage();
                    log.error("[{}] Snapshot workflow monitoring error: {}", lhCfg.name, e.getMessage());
                }
                return null;
            });
        }

        List<Future<Void>> futures = executor.invokeAll(tasks);
        for (Future<Void> f : futures) f.get(); // surface any exceptions
    }

    // ── Step 5 + 6 ───────────────────────────────────────────────────────────

    private void triggerAndMonitorDeployments(List<LhRepoResult> lhResults)
            throws InterruptedException, ExecutionException {

        long pollMs = cfg.polling.intervalSeconds * 1000L;
        long timeoutMs = cfg.polling.deploymentTimeoutMinutes * 60_000L;

        List<Callable<Void>> tasks = new ArrayList<>();

        for (int i = 0; i < cfg.lhRepos.size(); i++) {
            final AppConfig.LhRepoConfig lhCfg = cfg.lhRepos.get(i);
            final LhRepoResult repoResult = lhResults.get(i);

            if (!repoResult.snapshotSuccess || repoResult.extractedImageVersion == null) {
                log.warn("[{}] Skipping deployment — Snapshot Workflow did not succeed", lhCfg.name);
                repoResult.deploymentError = "Skipped: Snapshot Workflow failed";
                continue;
            }

            tasks.add(() -> {
                try {
                    // Step 5: Trigger Harness deployment
                    String planExecId = harness.triggerPipeline(
                            lhCfg.harness, repoResult.extractedImageVersion);
                    repoResult.harnessExecutionId = planExecId;
                    repoResult.harnessExecutionUrl = harness.getExecutionUrl(planExecId);
                    log.info("[{}] Harness pipeline triggered → {}", lhCfg.name, planExecId);

                    // Step 6: Monitor deployment
                    String finalStatus = harness.waitForExecution(
                            lhCfg.harness.pipelineId, planExecId, pollMs, timeoutMs);
                    repoResult.harnessStatus = finalStatus;
                    repoResult.deploymentSuccess = "SUCCESS".equalsIgnoreCase(finalStatus);

                    if (repoResult.deploymentSuccess) {
                        log.info("[{}] Deployment SUCCESS ✓", lhCfg.name);
                    } else {
                        log.warn("[{}] Deployment ended with status: {}", lhCfg.name, finalStatus);
                    }

                } catch (Exception e) {
                    repoResult.deploymentSuccess = false;
                    repoResult.deploymentError = e.getMessage();
                    log.error("[{}] Deployment error: {}", lhCfg.name, e.getMessage());
                }
                return null;
            });
        }

        List<Future<Void>> futures = executor.invokeAll(tasks);
        for (Future<Void> f : futures) f.get();
    }
}
