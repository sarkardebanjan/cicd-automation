package poc.automation.cicdautomation.github.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class JobsResponse {

    @JsonProperty("total_count")
    public int totalCount;
    public List<Job> jobs;
}
