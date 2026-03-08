package poc.automation.cicdautomation.github.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Step {

    public String name;
    public String status;
    public String conclusion;
    @JsonProperty("number")
    public int stepNumber;
}
