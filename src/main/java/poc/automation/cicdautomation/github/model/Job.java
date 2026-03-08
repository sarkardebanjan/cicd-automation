package poc.automation.cicdautomation.github.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Job {

    public long id;
    public String name;
    public String status;
    public String conclusion;
    @JsonProperty("run_id")
    public long runId;
    public List<Step> steps;

    @Override
    public String toString() {
        return String.format("Job{id=%d, name='%s', status='%s'}", id, name, status);
    }
}
