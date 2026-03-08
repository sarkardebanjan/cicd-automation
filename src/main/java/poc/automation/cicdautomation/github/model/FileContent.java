package poc.automation.cicdautomation.github.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class FileContent {

    public String name;
    public String path;
    public String sha;
    public String content;   // base64 encoded
    public String encoding;
    @JsonProperty("html_url")
    public String htmlUrl;
}
