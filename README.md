# CI/CD Orchestrator

A Java-based orchestration tool that automates the full promotion pipeline
from a merge in **App-1abc-DOTORI** through to **Harness deployments** of N
downstream LH repositories.

---

## Architecture

```
Developer merges PR into develop
        │
        ▼
[1] Monitor App-1abc-DOTORI Snapshot Workflow → wait for success
        │
        ▼
[2] Extract version string from "Publish" step logs (regex)
        │
        ▼
[3] Commit updated version into gradle.properties
    for all N LH repos in parallel
        │
        ▼
[4] Monitor N Snapshot Workflows in parallel
    Extract image version from "Publish Image" step logs
        │
        ▼
[5] Trigger Harness CD pipeline for each LH component
        │
        ▼
[6] Poll Harness executions in parallel
    Emit final SUCCESS / PARTIAL_FAILURE / FAILURE report
```

---

## Project Structure

```
ci-orchestrator/
├── pom.xml
├── config.yaml                          ← All configuration lives here
├── .github/
│   └── workflows/
│       └── ci-orchestrator.yml          ← Auto-trigger on PR merge
└── src/main/java/com/ciorchestrator/
    ├── Main.java                         ← Entry point
    ├── config/
    │   ├── AppConfig.java                ← Config POJO (mirrors config.yaml)
    │   └── ConfigLoader.java             ← YAML loader + env var substitution
    ├── github/
    │   └── GitHubService.java            ← All GitHub API calls
    ├── harness/
    │   └── HarnessService.java           ← All Harness API calls
    ├── orchestrator/
    │   └── PipelineOrchestrator.java     ← Coordination logic (the 6 steps)
    └── report/
        └── OrchestrationResult.java      ← Result model + report builder
```

---

## Prerequisites

| Tool      | Version  |
|-----------|----------|
| Java      | 17+      |
| Maven     | 3.8+     |

---

## Setup

### 1. Configure `config.yaml`

Edit `config.yaml`. The key sections are:

**GitHub settings:**
```yaml
github:
  org: "your-org"
  apiBaseUrl: "https://api.github.com"
```

**Source repo:**
```yaml
sourceRepo:
  name: "App-1abc-DOTORI"
  branch: "develop"
  snapshotWorkflowName: "Snapshot Workflow"   # exact GitHub Actions workflow name
  publishVersionRegex: "Published artifact version:\\s*([\\w.\\-]+)"
  publishStepName: "Publish"                  # exact step name in the workflow
```

**Each LH repo:**
```yaml
lhRepos:
  - name: "LH1"
    versionPropertyKey: "dotoriVersion"       # key to update in gradle.properties
    publishImageVersionRegex: "Pushed image:\\s*[\\w./\\-]+:([\\w.\\-]+)"
    publishImageStepName: "Publish Image"
    harness:
      pipelineId: "lh1_deploy_pipeline"
```

> **Regex tuning is crucial.** Run your Snapshot Workflow once manually,
> download its logs, and test your regex against the actual log lines.

### 2. Set environment variables

```bash
export GITHUB_TOKEN="ghp_..."        # PAT: repo + workflow + actions:read scopes
export HARNESS_API_KEY="pat.xxx..."  # Harness API key with pipeline execute permission
```

### 3. Build

```bash
cd ci-orchestrator
mvn package -DskipTests
```

---

## Running

### Option A — Triggered automatically via GitHub Actions

Add the `.github/workflows/ci-orchestrator.yml` to the **App-1abc-DOTORI** repo.
It fires automatically when a PR merges into `develop` and passes the merge
timestamp to the JAR so it can identify the correct Snapshot Workflow run.

GitHub Secrets to configure in App-1abc-DOTORI:
- `ORCHESTRATOR_GITHUB_TOKEN` — PAT (same as `GITHUB_TOKEN` above)
- `HARNESS_API_KEY`

### Option B — Run locally / from another CI system

```bash
java -jar target/ci-orchestrator-1.0.0.jar \
     config.yaml \
     "2024-06-01T10:30:00Z"   # ISO-8601 timestamp of the PR merge
```

The second argument tells the orchestrator to look for workflow runs created
**after** this timestamp, preventing it from picking up stale runs.

---

## Extending to More LH Repos

Just add another entry to `lhRepos` in `config.yaml`. No code changes needed:

```yaml
lhRepos:
  - name: "LH3"
    branch: "develop"
    gradlePropertiesPath: "gradle.properties"
    versionPropertyKey: "dotoriVersion"
    snapshotWorkflowName: "Snapshot Workflow"
    publishImageVersionRegex: "Pushed image:\\s*[\\w./\\-]+:([\\w.\\-]+)"
    publishImageStepName: "Publish Image"
    harness:
      pipelineId: "lh3_deploy_pipeline"
      serviceId: "lh3_service"
      environmentId: "dev"
      inputSetIds: []
      runtimeInputs:
        imageTag: ""
```

---

## Harness Runtime Input YAML

The orchestrator builds a simple pipeline-variable-based runtime input YAML.
If your Harness pipeline expects a different structure (e.g. artifact tag inside
a stage spec), edit the `buildRuntimeInputYaml` method in `HarnessService.java`:

```yaml
# Example: artifact tag in a CD stage
pipeline:
  identifier: lh1_deploy_pipeline
  stages:
    - stage:
        identifier: deploy_stage
        spec:
          artifacts:
            primary:
              spec:
                tag: <imageTag>
```

---

## Report Example

```
╔══════════════════════════════════════════════════════════════╗
║              CI/CD ORCHESTRATION REPORT                     ║
╚══════════════════════════════════════════════════════════════╝
  Overall Status : SUCCESS
  Started        : 2024-06-01T10:32:00Z
  Finished       : 2024-06-01T11:05:42Z
  Duration       : 2022 seconds

── Source Repo ─────────────────────────────────────────────────
  Repo           : App-1abc-DOTORI
  Workflow Run   : #142  (success)
  Extracted Ver  : 2.4.1-SNAPSHOT

── LH Repo Results ─────────────────────────────────────────────
  Repo: LH1    | Gradle: OK    | Snapshot: success    | Deploy: SUCCESS | ImageVersion: 2.4.1-20240601
  Repo: LH2    | Gradle: OK    | Snapshot: success    | Deploy: SUCCESS | ImageVersion: 2.4.1-20240601
  Repo: LH3    | Gradle: OK    | Snapshot: success    | Deploy: SUCCESS | ImageVersion: 2.4.1-20240601
```

---

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| `Regex did not match` | Download job logs manually and test your regex. Adjust `publishVersionRegex` / `publishImageVersionRegex`. |
| `Step 'Publish' not found` | Ensure `publishStepName` exactly matches the step `name:` in your workflow YAML. |
| Picks up wrong workflow run | Pass a more precise `trigger_time`. Ensure `snapshotWorkflowName` matches exactly. |
| Harness `planExecutionId` is null | Check the Harness API response shape. The `buildRuntimeInputYaml` YAML may need adjusting. |
| Timeout on LH workflow | Increase `workflowTimeoutMinutes` in `config.yaml`. |
