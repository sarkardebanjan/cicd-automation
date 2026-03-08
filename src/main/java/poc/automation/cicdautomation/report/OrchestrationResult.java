package poc.automation.cicdautomation.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Accumulates the result of every stage in the pipeline for final reporting.
 */
public class OrchestrationResult {

    public enum OverallStatus { SUCCESS, PARTIAL_FAILURE, FAILURE, IN_PROGRESS }

    public final Instant startTime = Instant.now();
    public Instant endTime;
    public OverallStatus overallStatus = OverallStatus.IN_PROGRESS;

    // Source repo
    public String sourceRepo;
    public long sourceWorkflowRunId;
    public String sourceWorkflowUrl;
    public String sourceWorkflowConclusion;
    public String extractedSourceVersion;

    // Per-LH repo results
    public final List<LhRepoResult> lhResults = new ArrayList<>();

    // ── LH Repo Result ───────────────────────────────────────────────────────

    public static class LhRepoResult {
        public String repoName;

        // gradle.properties commit
        public String gradleCommitSha;
        public boolean gradleCommitSuccess;
        public String gradleCommitError;

        // Snapshot workflow
        public long snapshotWorkflowRunId;
        public String snapshotWorkflowUrl;
        public String snapshotConclusion;
        public String extractedImageVersion;
        public boolean snapshotSuccess;
        public String snapshotError;

        // Harness deployment
        public String harnessExecutionId;
        public String harnessExecutionUrl;
        public String harnessStatus;
        public boolean deploymentSuccess;
        public String deploymentError;

        public boolean isFullSuccess() {
            return gradleCommitSuccess && snapshotSuccess && deploymentSuccess;
        }

        @Override
        public String toString() {
            return String.format(
                    "  Repo: %-20s | Gradle: %-7s | Snapshot: %-10s | Deploy: %-10s | ImageVersion: %s",
                    repoName,
                    gradleCommitSuccess ? "OK" : "FAIL",
                    snapshotConclusion != null ? snapshotConclusion : "N/A",
                    harnessStatus != null ? harnessStatus : "N/A",
                    extractedImageVersion != null ? extractedImageVersion : "N/A");
        }
    }

    // ── Report Builder ───────────────────────────────────────────────────────

    public void finish() {
        this.endTime = Instant.now();
        boolean allSuccess = lhResults.stream().allMatch(LhRepoResult::isFullSuccess);
        boolean anySuccess = lhResults.stream().anyMatch(LhRepoResult::isFullSuccess);
        if (allSuccess) {
            overallStatus = OverallStatus.SUCCESS;
        } else if (anySuccess) {
            overallStatus = OverallStatus.PARTIAL_FAILURE;
        } else {
            overallStatus = OverallStatus.FAILURE;
        }
    }

    public String buildReport() {
        long durationSecs = endTime != null
                ? endTime.getEpochSecond() - startTime.getEpochSecond() : -1;

        StringBuilder sb = new StringBuilder();
        sb.append("╔══════════════════════════════════════════════════════════════╗\n");
        sb.append("║              CI/CD ORCHESTRATION REPORT                     ║\n");
        sb.append("╚══════════════════════════════════════════════════════════════╝\n");
        sb.append(String.format("  Overall Status : %s\n", overallStatus));
        sb.append(String.format("  Started        : %s\n", startTime));
        sb.append(String.format("  Finished       : %s\n", endTime != null ? endTime : "N/A"));
        sb.append(String.format("  Duration       : %d seconds\n", durationSecs));
        sb.append("\n── Source Repo ─────────────────────────────────────────────────\n");
        sb.append(String.format("  Repo           : %s\n", sourceRepo));
        sb.append(String.format("  Workflow Run   : #%d  (%s)\n",
                sourceWorkflowRunId, sourceWorkflowConclusion));
        sb.append(String.format("  Run URL        : %s\n", sourceWorkflowUrl));
        sb.append(String.format("  Extracted Ver  : %s\n", extractedSourceVersion));
        sb.append("\n── LH Repo Results ─────────────────────────────────────────────\n");

        for (LhRepoResult r : lhResults) {
            sb.append(r.toString()).append("\n");
            if (r.gradleCommitError != null)
                sb.append("    ⚠  Gradle Error : ").append(r.gradleCommitError).append("\n");
            if (r.snapshotError != null)
                sb.append("    ⚠  Snapshot Error: ").append(r.snapshotError).append("\n");
            if (r.deploymentError != null)
                sb.append("    ⚠  Deploy Error  : ").append(r.deploymentError).append("\n");
            if (r.harnessExecutionUrl != null)
                sb.append("    🔗 Harness URL   : ").append(r.harnessExecutionUrl).append("\n");
        }

        sb.append("────────────────────────────────────────────────────────────────\n");
        return sb.toString();
    }
}
