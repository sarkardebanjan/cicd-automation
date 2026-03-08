package poc.automation.cicdautomation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import poc.automation.cicdautomation.config.AppConfig;
import poc.automation.cicdautomation.config.ConfigLoader;
import poc.automation.cicdautomation.orchestrator.PipelineOrchestrator;
import poc.automation.cicdautomation.report.OrchestrationResult;

import java.io.FileWriter;
import java.nio.file.Paths;
import java.time.Instant;

/**
 * Entry point for the CI/CD Orchestrator.
 *
 * <p>Usage:
 * <pre>
 *   java -jar ci-orchestrator.jar [path/to/config.yaml] [trigger-iso-timestamp]
 * </pre>
 *
 * <p>Arguments (both optional):
 * <ul>
 *   <li>{@code config.yaml}  — path to config file (default: ./config.yaml)</li>
 *   <li>{@code trigger-iso-timestamp} — ISO-8601 instant representing "earliest
 *       workflow run to consider". Defaults to now-minus-2-minutes so you can
 *       start the orchestrator immediately after a push. Set explicitly when
 *       calling this from a GitHub Actions webhook / CI step.</li>
 * </ul>
 *
 * <p>Required environment variables:
 * <ul>
 *   <li>{@code GITHUB_TOKEN}  — GitHub PAT with repo + actions read/write scopes</li>
 *   <li>{@code HARNESS_API_KEY} — Harness API key with execute permissions</li>
 * </ul>
 */
public class CICDAutomationMain {

    private static final Logger log = LoggerFactory.getLogger(CICDAutomationMain.class);

    public static void main(String[] args) throws Exception {
        String configPath = args.length > 0 ? args[0] : "config.yaml";
        // Trigger time: when the source repo push happened.
        // If not supplied, default to 2 minutes ago to catch a recently triggered run.
        Instant triggerTime = args.length > 1
                ? Instant.parse(args[1])
                : Instant.now().minusSeconds(120);

        log.info("╔══════════════════════════════════════╗");
        log.info("║      CI/CD Orchestrator starting     ║");
        log.info("╚══════════════════════════════════════╝");
        log.info("Config : {}", Paths.get(configPath).toAbsolutePath());
        log.info("Trigger: {}", triggerTime);

        AppConfig config = ConfigLoader.load(configPath);
        PipelineOrchestrator orchestrator = new PipelineOrchestrator(config);

        OrchestrationResult result = orchestrator.run(triggerTime);
        String report = result.buildReport();

        // Always print to console
        System.out.println(report);
        log.info("Overall status: {}", result.overallStatus);

        // Optionally write report to file
        if (config.report != null && config.report.outputFilePath != null
                && !config.report.outputFilePath.isBlank()) {
            try (FileWriter fw = new FileWriter(config.report.outputFilePath, false)) {
                fw.write(report);
            }
            log.info("Report written to: {}", config.report.outputFilePath);
        }

        // Exit with non-zero code on failure (useful for CI pipelines)
        boolean success = result.overallStatus == OrchestrationResult.OverallStatus.SUCCESS;
        System.exit(success ? 0 : 1);
    }
}
