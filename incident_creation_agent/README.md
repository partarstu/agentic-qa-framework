# Incident Creation Agent

## Overview

The incident creation agent turns a failed test execution into a bug in Jira. QuAIA's orchestrator sends it every automated test execution that failed; the agent looks for an already reported bug first and creates a new one only when it finds no duplicate.

The agent runs on the shared runtime of `agent_core` (`AgentTaskExecutor`, `GenericAiAgent`, the clients of the `clients` package) and adds only its own agents, tools, prompts and result records.

## How a task is served

`IncidentTaskExecutor` runs one task at a time. It hands the task's text, delimited as the failed test execution, and the task's files to `IncidentCreationAgent`, which works through its prompt (`prompt_templates/system/agents/incident_creation/<version>/`):

1. It searches the vector database for already reported bugs of the same project (a dense search in `QDRANT_TICKETS_COLLECTION_NAME`, filtered on the project key, the bug issue type and the non-terminal statuses, gated by `INCIDENT_CREATION_MIN_SIMILARITY_SCORE`); the tool keeps the bugs it finds for the duplicate check, so the model never copies them.
2. It runs one duplicate check, which reads the bugs linked to the test case itself (the test case key of the request's incident input, the links of the test management system, their content from the Jira REST API, kept when their type is `JIRA_BUG_ISSUE_TYPE` and their status no terminal one), adds the bugs the search found and keeps one candidate per Jira key (case-insensitive): the sub-agent `DuplicateDetectionAgent` (prompt `incident_duplicate_detection/<version>/`) decides which of them describe the same incident, and only its verdicts on actual candidates count. Confirmed duplicates end the task with them in the result, and no bug is created.
3. Otherwise it creates the bug through the Atlassian MCP server (summary, description that starts with the test case key and name, the data table row the run used and its start time in UTC, then the environment, the steps, the expected and the actual result, a priority from `INCIDENT_CREATION_PRIORITY_VALUES`), links it to the test case and then attaches the request's files to it over the Jira REST API.

The agent reports its progress as working status messages, and it ends a run it cannot complete with the interruption tool and its reason, which fails the task with that reason.

### Tools

| Tool | What it does |
|------|--------------|
| `searchDuplicateCandidates` | The dense duplicate search in the vector database, through the embedding service |
| `checkAllDuplicates` | The duplicate check of the `DuplicateDetectionAgent` over the open bugs linked to the test case in Zephyr Scale or Xray (`TEST_MANAGEMENT_SYSTEM`), which it reads itself, and the bugs the search found, all at once |
| `linkIssueToTestCase` | Links the created bug to the test case with the link type it names (in Xray a Jira issue link of that type) |
| `attachFiles` | Uploads the request's files to the bug of the given key over the Jira REST API, one request per file, each named by the last segment of its name (`attachment` without one) after a random 8-character prefix and an underscore, with the media type of its name; a key that is no issue key of the incident's project goes back to the model. A file whose upload fails is named in the answer and logged as a warning, and the other files are still attached; a repeated call uploads only the files not attached yet |
| `reportActivity` | Sends a working status message to the caller |
| `jira_create_issue` | The only tool of the Atlassian MCP server the agent may call (the priority goes into `additional_fields`); each task opens its own MCP session, authenticated with the basic auth of `JIRA_USERNAME` and `JIRA_API_TOKEN`, and closes it at its end |

A failure to read the linked bugs in `checkAllDuplicates`, of `searchDuplicateCandidates` (also a blank project key) or of `linkIssueToTestCase` ends the task with ERROR and the error in its result, so that no bug is created without the duplicate check and no created bug stays unlinked unnoticed; the error of a failed link says that the bug exists. Jira refuses a whole search that names an issue it cannot find or show (HTTP 400), so after such a refusal `checkAllDuplicates` reads each linked issue on its own and leaves out, with a warning, every one Jira refuses to read. A request whose text is no incident input of the orchestrator names no test case, so its duplicate check covers only the bugs the search found. Any other failing tool may be called `MAX_RETRIES` (3) more times in a row, a Jira tool once more. A Jira tool whose session broke is repeated on a fresh session only when it is read-only or idempotent, and a failed creation tells the model that the issue may already exist.

## Request and response

- **Request**: `message/stream` (or `message/send`) with the incident input JSON of the orchestrator (`projectKey`, `testCase`, `testExecutionResult`, `testStepResults`, `startTimestamp`, `dataRow`, `systemDescription`, `issuePriorityFieldId`) in a text part and the execution's screenshots and files as further parts. The text is passed to the model as it is; a request with neither text nor files fails.
- **`agentExecutionResult`**: the result as JSON with every field written, nulls included: `incidentId` (the numeric Jira id, an integer), `incidentKey`, `duplicates` (`issueId`, `issueKey`, `message`) and `llmComments` with the model's comments on gaps. A failed task carries its error JSON here instead.
- **`agentUsage`**: the task's usage per operation (`create_incident` for the main agent, `detect_duplicate_bugs`) and model with its estimated cost (`MODEL_PRICING`), as `usage.json`.
- **`logs`**: the task's JSON log lines (S12 fields, `agentName` and `taskId` included), streamed every 2 s as `text/plain` chunks of one artifact, the last marked as such.

## Agent card

Name `Incident Creation Agent`, description `Model: <MODEL_NAME><br>Version: <version><br>Skill: Incident Creation`, one skill `incident-creation` ("Creation of detailed incident reports in Jira based on test execution results", tag `qa`), input mode `text`, output modes `text` and `image`, streaming, one JSON-RPC interface at `AGENT_BASE_URL:EXTERNAL_PORT`. `GET /source` points to this repository.

## Configuration

The shared settings (model providers, the prompt guard, run limits, pricing and metrics, logging, and the QuAIA settings for Qdrant, the embedding service, the Atlassian MCP server, Zephyr, Xray and Jira) are those of `AgentConfig` in the [main README](../README.md#core-configuration). This agent's own settings, with their defaults in `src/main/resources/config.properties`:

| Property | Environment variable | Default | Description |
|----------|----------------------|---------|-------------|
| `port` | `PORT` | `8007` | Server port |
| `agent.version` | `INCIDENT_CREATION_AGENT_VERSION` | `1.0.0` | Version advertised in the agent card |
| `model.name` | `MODEL_NAME` | `anthropic:claude-haiku-5-5` | Model of the agent and its sub-agent, with its provider prefix (`anthropic:`, `google-gla:`, `google-vertex:`, `openai:`, `groq:`, `qwen:`) |
| `incident.creation.thinking.level` | `INCIDENT_CREATION_THINKING_LEVEL` | `medium` | Thinking effort of both models |
| `incident.creation.max.output.tokens` | `INCIDENT_CREATION_MAX_OUTPUT_TOKENS` | `MAX_OUTPUT_TOKENS` | Output cap of one model response |
| `incident.creation.min.similarity.score` | `INCIDENT_CREATION_MIN_SIMILARITY_SCORE` | `0.75` | Lowest similarity at which a stored bug is a duplicate candidate |
| `incident.creation.priority.values` | `INCIDENT_CREATION_PRIORITY_VALUES` | `High:immediate fix,Medium:normal release,Low:backlog` | Priorities the agent may assign, as `<value>:<description>` pairs |
| `incident.creation.terminal.statuses` | `INCIDENT_CREATION_TERMINAL_STATUSES` | `Closed,Done,Duplicate,Rejected,Won't Fix,Cannot Reproduce,Resolved` | Comma-separated Jira statuses whose bugs are no duplicate candidates; each is trimmed and a blank one dropped |
| `incident.creation.agent.prompt.version` | `INCIDENT_CREATION_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the agent's prompt |
| `incident.creation.duplicate.detection.agent.prompt.version` | `INCIDENT_CREATION_DUPLICATE_DETECTION_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the duplicate check's prompt |
| `agent.request.limit.per.task` | `AGENT_REQUEST_LIMIT_PER_TASK` | `50` | Model requests of one task; the token budget of a task is the shared `AGENT_TOKEN_BUDGET` (root README) |
| `agent.tool.calls.limit.per.task` | `AGENT_TOOL_CALLS_LIMIT_PER_TASK` | `30` | Tool calls of one task, the calls of the result tools left out; the agent reports its activity, so its tasks may make 60 |
| `model.max.retries` | `MAX_RETRIES` | `3` | Retries of a failing tool and transport retries of the model clients |
| `otel.service.name` | `OTEL_SERVICE_NAME` | `incident-creation-agent` | The service the token metrics are recorded under; the meter is the shared `quaia.gen_ai` of every agent |

A prompt can be replaced without a new image by a file at `<PROMPT_OVERRIDES_DIR>/<agent path>/<version>/<file name>`.

## Integration Tests

`org.quaia.integration.IncidentAgentA2aIntegrationTest` starts the agent from its real bean scope and sends a failed test execution over A2A; only the LLM is scripted (`FakeChatModel`), and Jira (the Atlassian MCP server), Zephyr, Qdrant, the embedding service and the prompt guard are the WireMock doubles of `agent_core`'s test-jar. It asserts that the bug reaches Jira in the given project with the execution's environment and executing agent in its description, that the result carries its numeric id and that it is linked to the test case; that the duplicate search is a dense query gated by the threshold and filtered on the project; that the task's log lines carry the agent's name and the task id; that a failure of the linked-issue read or of the duplicate search fails the task before any bug is created, and a failed link fails it saying that the bug exists; and that, with the prompt guard on, a screened text runs while a flagged one fails the task with the guard's reason before the model sees it.

```bash
# Run from the reactor root so agent_core is compiled fresh.
mvn -B test -pl incident_creation_agent -am -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false
```

## Deployment

The image is built from the shaded jar by `deployment/Dockerfile.cloud`; build the jar with `mvn clean package -pl agent_core,incident_creation_agent -am -DskipTests` first (without `clean` the jar can carry a module of `agent_core` that stops the agent at start). The Cloud Run service is deployed with internal ingress, `--memory=3Gi`, `--concurrency=2`, `--max-instances=1`, `--port=8001`, mounts for the attachments folder and the prompt overrides. Measured in the hermetic stack under these limits (one vCPU), the agent answers its card about 3 s after the container starts and uses about 250 MiB when idle and 300 MiB with two tasks; the JVM's default heap (a quarter of the memory) needs no flag.

### Local development

The IntelliJ IDEA configuration *Incident Creation Agent* (`.run/`, not tracked, because it holds secrets) starts `org.quaia.IncidentCreationServer` with every variable the agent reads that QuAIA's `.env` holds, inline. From the command line:

```bash
mvn clean install -pl incident_creation_agent -am -DskipTests
GOOGLE_API_KEY=<key> ATLASSIAN_MCP_SERVER_URL=http://localhost:9000/mcp JIRA_USERNAME=<user> JIRA_API_TOKEN=<token> java --sun-misc-unsafe-memory-access=allow -jar incident_creation_agent/target/incident-creation-agent-3.1.0-SNAPSHOT.jar
```
