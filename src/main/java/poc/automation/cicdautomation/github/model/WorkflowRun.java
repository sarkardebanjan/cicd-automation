package poc.automation.cicdautomation.github.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class WorkflowRun {

    public long id;
    public String name;
    public String status;       // queued | in_progress | completed
    public String conclusion;   // success | failure | cancelled | skipped | null
    @JsonProperty("html_url")
    public String htmlUrl;
    @JsonProperty("created_at")
    public String createdAt;
    @JsonProperty("updated_at")
    public String updatedAt;
    @JsonProperty("head_branch")
    public String headBranch;
    @JsonProperty("head_sha")
    public String headSha;
    @JsonProperty("run_number")
    public int runNumber;

    public boolean isCompleted() {
        return "completed".equalsIgnoreCase(status);
    }

    public boolean isSuccess() {
        return isCompleted() && "success".equalsIgnoreCase(conclusion);
    }

    @Override
    public String toString() {
        return String.format("WorkflowRun{id=%d, name='%s', status='%s', conclusion='%s'}",
                id, name, status, conclusion);
    }
}
