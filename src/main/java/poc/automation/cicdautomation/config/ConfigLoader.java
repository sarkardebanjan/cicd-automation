package poc.automation.cicdautomation.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads config.yaml, substitutes ${ENV_VAR} placeholders with real
 * environment variable values, then deserialises into {@link AppConfig}.
 */
public class ConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(ConfigLoader.class);
    private static final Pattern ENV_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    public static AppConfig load(String configPath) throws IOException {
        log.info("Loading configuration from: {}", configPath);

        File file = new File(configPath);
        if (!file.exists()) {
            throw new IOException("Config file not found: " + configPath);
        }

        String raw = Files.readString(file.toPath());
        String resolved = resolveEnvVars(raw);

        ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
        mapper.findAndRegisterModules();
        AppConfig config = mapper.readValue(resolved, AppConfig.class);

        validate(config);
        log.info("Configuration loaded successfully. Found {} LH repos.", config.lhRepos.size());
        return config;
    }

    /**
     * Replaces every ${VAR_NAME} token with the value of the corresponding
     * environment variable. Throws if any required variable is missing.
     */
    private static String resolveEnvVars(String yaml) {
        Matcher m = ENV_PATTERN.matcher(yaml);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String varName = m.group(1);
            String value = System.getenv(varName);
            if (value == null) {
                log.warn("Environment variable '{}' is not set — placeholder left as-is", varName);
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(value));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static void validate(AppConfig cfg) {
        if (cfg.github == null || cfg.github.token == null || cfg.github.token.startsWith("${")) {
            throw new IllegalStateException("GitHub token is not configured. Set GITHUB_TOKEN env var.");
        }
        if (cfg.harness == null || cfg.harness.apiKey == null || cfg.harness.apiKey.startsWith("${")) {
            throw new IllegalStateException("Harness API key is not configured. Set HARNESS_API_KEY env var.");
        }
        if (cfg.lhRepos == null || cfg.lhRepos.isEmpty()) {
            throw new IllegalStateException("No LH repos defined in config.yaml.");
        }
    }
}
