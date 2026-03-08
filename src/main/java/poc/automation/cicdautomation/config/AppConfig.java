package poc.automation.cicdautomation.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * Root configuration object — mirrors config.yaml exactly.
 * All string values support ${ENV_VAR} substitution at load time.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class AppConfig {

    public GitHubConfig github;
    public HarnessConfig harness;
    public SourceRepoConfig sourceRepo;
    public List<LhRepoConfig> lhRepos;
    public PollingConfig polling;
    public ReportConfig report;

    // ── GitHub ──────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GitHubConfig {
        public String token;
        public String org;
        public String apiBaseUrl = "https://api.github.com";
    }

    // ── Harness ─────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class HarnessConfig {
        public String apiKey;
        public String accountId;
        public String orgId;
        public String projectId;
        public String apiBaseUrl = "https://app.harness.io";
    }

    // ── Source Repo ──────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SourceRepoConfig {
        public String name;
        public String branch;
        public String snapshotWorkflowName;
        public String publishVersionRegex;
        public String publishStepName;
    }

    // ── LH Repo ──────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LhRepoConfig {
        public String name;
        public String branch;
        public String gradlePropertiesPath;
        public String versionPropertyKey;
        public String snapshotWorkflowName;
        public String publishImageVersionRegex;
        public String publishImageStepName;
        public LhHarnessConfig harness;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LhHarnessConfig {
        public String pipelineId;
        public String serviceId;
        public String environmentId;
        public List<String> inputSetIds;
        public Map<String, String> runtimeInputs;
    }

    // ── Polling ──────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PollingConfig {
        public int intervalSeconds = 30;
        public int workflowTimeoutMinutes = 60;
        public int deploymentTimeoutMinutes = 45;
        public int initialDelaySeconds = 15;
    }

    // ── Report ───────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ReportConfig {
        public boolean printToConsole = true;
        public String outputFilePath;
        public boolean sendEmail = false;
        public String emailTo;
        public SmtpConfig smtp;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SmtpConfig {
        public String host;
        public int port = 587;
        public String username;
        public String password;
        public String fromAddress;
    }
}
