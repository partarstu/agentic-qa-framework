# Orchestrator

## Overview

The orchestrator is QuAIA's central service and no agent: it receives the Jira webhooks and the requests of its dashboard, discovers the A2A agents on the configured hosts and ports, routes each task to an agent with its routing model, runs the requirements review, test case design and test execution workflows, starts the RAG syncs, takes the requests one agent delegates to another on its own A2A endpoint, and serves the dashboard UI with its API, login and live event streams.

It runs on the shared runtime of `agent_core` (the A2A client and executor, `GenericAiAgent`, `ModelFactory`, `BudgetManager`, `HttpCalls`, the Zephyr and Xray clients, the Qdrant metadata records, the sync locks and outcomes, the structured logging) and adds only its own components:

| Package | Components |
|---------|------------|
| `agents` | the registry of the discovered agents with their capacity, the discovery (which also re-reads the card of every known agent and takes over a changed one, e.g. of an agent restarted in another mode, unless the agent is busy), health checks and stuck-task recovery, the routing and multi-agent routing models, the dispatch of a task with its streamed events and artifacts |
| `workflows` | the Jira workflows (review, design), the execution of a project's automated test cases and of a single one with its incidents and reporting, the RAG sync trigger and its routes |
| `reporting` | the Allure report of the execution results |
| `dashboard` | the login and its rate limit, the read routes, the global and per-agent event streams, the task history, the error history, the log buffer and the persisted state in Qdrant |
| `a2a` | the delegation endpoint and its card |

## Routes

| Route | Guard | Purpose |
|-------|-------|---------|
| `POST /new-requirements-available` | `X-API-Key` | Requirements review of the story `issueKey` |
| `POST /story-ready-for-test-case-generation` | `X-API-Key` | Test case design of the story `issueKey`, after the update of its project's test case index (*Test case design*) |
| `POST /execute-tests` | `X-API-Key` | Execution of the project's ready, automated test cases (`projectKey`), grouped by their test-type label, with incidents for the failed ones, the upload to the test management system and the report |
| `POST /execute-test` | `X-API-Key` | Execution of one test case (`testCaseKey`) on the chosen agent (`agentId`), answering only its runs: a list of `TestCaseRun` in camelCase, one per row of the test case's data table (one without a table), with no upload and no incident |
| `POST /update-jira-db`, `/update-test-case-db`, `/update-confluence-db`, `/update-sharepoint-db` | `X-API-Key` | RAG sync of a scope, as a Cloud Run job execution (`RAG_SYNC_JOB_NAME`) or through the local sync service (`RAG_SYNC_SERVICE_URL`); 409 while the scope's lock is held |
| `/a2a`, `/a2a/.well-known/agent-card.json` | `X-API-Key` with `INTERNAL_SERVICE_API_KEY` (503 while unset) | The A2A delegation endpoint and its card; the dashboard names a delegated task by the request's optional `taskName` (at most 120 characters), or by its `capability` when it has none |
| `POST /api/auth/login`, `/api/auth/logout`, `GET /api/auth/verify` | rate limit | The dashboard login, answering a bearer token |
| `GET /api/dashboard/summary`, `agents`, `tasks`, `errors`, `logs`, `rag-sync-status`; `POST /api/dashboard/discovery`, `stream-token` | bearer token | The dashboard's read routes, the manual discovery and the short-lived stream token |
| `GET /api/dashboard/stream`, `/api/dashboard/agents/{agentId}/stream` | stream token | The global and per-agent event streams (SSE) |
| `GET /api/source` | none | The source offer of the service (`SOURCE_URL`) |
| `GET /`, the UI's files and paths | none | The dashboard UI, served from `static` next to the jar; any other UI path gets its page |

### Test case design

`POST /story-ready-for-test-case-generation` with `{"issueKey": "<key>"}` runs one design of the story and answers when it has ended:

1. A body without a Jira issue key gets 422 and starts nothing. A story whose design the orchestrator already handles (waiting for its index update or a design agent, or running) gets 409 at once with `A test case design for Jira user story <key> is already running.`; designs of other stories run at the same time. The orchestrator runs as one instance, so it keeps these stories in memory.
2. Before the design it updates the index of the existing test cases of the story's project (the key before the story key's last hyphen) with the test case sync of `/update-test-case-db`, called in process: while another sync of the project holds its lock, it tries again every 10 s for at most 5 minutes, then answers 503 with `Test case design failed for user story <key>: a sync of the test cases of project <PROJ> has been running for more than 5 minutes; send the story again later.` and starts no design. Its own sync ends when the project's sync outcome is no longer `running` (checked every 10 s); `completed` means updated. A failed start (no sync runtime, a refused or unconfirmed job), another outcome, a lock that ended without an outcome at two checks in a row, or no outcome within `RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS` means not updated: a failed start is recorded in the Errors view as `/update-test-case-db` records it, even when the design then succeeds, and the orchestrator logs a warning and sends the design anyway with `existingTestCasesNotUpdated: true`, which the design agent states in the duplicate check of every review comment.
3. The design task gets `TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS` from the moment a design agent takes it, however long the index update and the wait for an agent took; the wait itself is bounded by the same value. A design that runs out of time is cancelled through the recovery of its agent and answered 504 with `Test case design for Jira user story <key> did not finish within <limit> seconds and was cancelled.`
4. A completed design answers 200 with `{"message": "Test case design for Jira user story <key> completed.", "testCaseKeys": [...], "reviewIterations": <n>, "stopReason": "<converged|iteration_limit|no_progress>"}`, and the log line names the same keys, iterations and stop reason. A failed design answers 500 with `Test case design failed for user story <key>: <the agent's reason>`, recorded in the Errors view with the task and the agent; a failure of the orchestrator itself answers 500 with `Test case generation workflow failed: <error>`. Every refusal and failure above is recorded in the Errors view with the text of the answer.

A request closed early (Cloud Run ends a request after 3,500 s) leaves the design running to its end, and its task and outcome stay on the dashboard.

The orchestrator, not the design agent, starts the index update, so that one component triggers syncs and a refusal (503) comes before any task exists. Known limits: a sync run that crashes holds its project's lock for up to `RAG_SYNC_LOCK_TTL_SECONDS`, and the designs of that project get 503 meanwhile; the running stories are kept in memory, so a restart of the orchestrator forgets them; the time the index update and the wait for an agent take is unmeasured, and with the design's 3,300 s they can outlast the request's 3,500 s.

## Agents, routing and recovery

The overall flow of the workflows, the discovery and the recovery is drawn in the [flow diagram](../flow_diagram.html) ([German version](../flow_diagram_DE.html)).

### Agent states

The registry keeps a status for every discovered agent:

| Status | Meaning |
|--------|---------|
| `AVAILABLE` | The agent has a free task slot |
| `BUSY` | Its running tasks fill the capacity its card declares (one task unless it declares more) |
| `BROKEN` | The agent gets no task until it is recovered, for one of two reasons: `OFFLINE` (it did not answer a health check or a call) or `TASK_STUCK` (it is reachable, but a task of it timed out or was cancelled while the agent may still run it; the stuck task's ID is kept for the recovery) |

An agent whose card declares the extension `urn:quaia:extensions:task-capacity:v1` with the parameter `capacity` (a whole number from 1 to 32, built by `AgentCardProducer#taskCapacityExtension`) runs that many tasks at once and becomes `BUSY` only when all of them are taken; any other declared value is logged and counts as one, as does a card without the extension. The dashboard lists the running tasks of every agent.

### Discovery and health checks

* The discovery fetches the agent card of every host of `AGENT_DISCOVERY_HOSTS` on every port of `AGENT_DISCOVERY_PORTS`, at the start, every 5 minutes and on `POST /api/dashboard/discovery`, one run at a time. It registers a new agent as `AVAILABLE` at the URL it reached it on (a card that advertises another URL is rewritten to it), takes over the changed card of a known agent that runs no task (e.g. one restarted in another mode), and skips a card without an interface.
* The manual run also probes every registered agent: a reachable broken one becomes `AVAILABLE` again, and an unreachable one that runs no task is removed.
* The health check probes every idle `AVAILABLE` agent every 60 seconds and marks one that does not answer `BROKEN` (`OFFLINE`).

### Routing

A task for one agent (a requirements review, a test case design, an incident creation, a delegated task) is routed by one call of the routing model over **every** registered agent, each listed with its ID, name, card description, skills and availability (`available`, or `not available (<status>)`), so the model can tell a busy agent from an incapable one. Every decision carries a justification and is logged with the task ID, the outcome and the selected agent. The model answers with one of three result tools:

| Outcome | What the orchestrator does |
|---------|----------------------------|
| `AgentSelected` | Reserves a slot of the agent, selection and reservation under one lock so that no slot is taken twice. An ID that names no registered `AVAILABLE` agent is logged as invalid and handled like `SuitableAgentBusy`. |
| `SuitableAgentBusy` | Waits 10 seconds and tries again; the model is asked again only when the registry it saw has changed. When the wait runs out (500 seconds, the limit of a delegated task, which covers the wait and the task together, or `TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS`, which the design task gets again from its pickup), the request fails with 503 and the last justification. |
| `NoSuitableAgent` | Records a dashboard error and fails at once with 404 and the justification instead of waiting. When an earlier decision of the same wait selected an agent that is still registered, it logs a warning and keeps waiting for that agent instead. |

A request fails at once with 404 when no agent is registered. The execution of a project (`/execute-tests`) asks the multi-agent routing model once per test-type label for every agent that can execute it among the agents available at that moment, and logs the justification whenever the selection is empty or partial; a label without an agent is skipped with a warning. `/execute-test` pins the chosen agent instead of routing: 404 for an unknown agent, 503 for a broken one and 409 for one without a free slot.

### Broken agent recovery

* A dispatch marks its agent `BROKEN`: `TASK_STUCK` when the task times out (504 for every workflow, with the design's own message for a test case design) or is cancelled, `OFFLINE` when the agent cannot be reached; the health check marks it `OFFLINE`. Every broken agent is queued for the recovery.
* The recovery checks the queued agents one at a time on one thread, each again 60 seconds after its last check: an `OFFLINE` agent becomes `AVAILABLE` once its card answers; for a `TASK_STUCK` agent the orchestrator cancels the stuck tasks over A2A and makes the agent `AVAILABLE` once they are cancelled, or once it answers although a cancel failed (logged as a warning), and marks it `OFFLINE` when it no longer answers.
* An agent not recovered 24 hours after it was queued is given up and stays `BROKEN` until a manual discovery finds it reachable; an agent whose card is no longer registered leaves the queue.
* In a project's execution, a failed run of a test case marks its agent `BROKEN` and stops the agent's worker; the test case goes back to the group's queue for the other agents, and ends as an error result only when every agent of the group is broken.

## Dashboard event streams

A browser's `EventSource` cannot send the bearer token as a header, so a stream is opened with a short-lived stream token:

1. `POST /api/dashboard/stream-token` (bearer token) answers `{"streamToken", "expiresAt"}`: a random 256-bit token valid for 5 minutes.
2. The stream routes take it as the query parameter `streamToken`: 422 without one, 401 for an unknown or expired one.
3. When the token expires, the stream ends with an `authError` event, and the client opens it again with a new token.

Every event is a Server-Sent Event named by its type, with camelCase JSON that carries `version` (`1`) and `type`; a `heartbeat` event with `{}` follows every 15 seconds without another event.

| Stream | Events |
|--------|--------|
| `GET /api/dashboard/stream` | First a `snapshot` (every registered agent with its status and running task IDs, every running task with its current activity), then `agentActivity` (`taskId`, `agentId`, `text`: the working status an agent streams, e.g. from its `reportActivity` tool or before a test step) and `taskDone` (`taskId`, `agentId`, `status`, `errorMessage`) |
| `GET /api/dashboard/agents/{agentId}/stream` | First a `heartbeat`, which makes a proxy that holds the headers until the first bytes release them, then the agent's `logBatch` (`taskId` and the parsed log `entries`, each with its stable `id`) and `taskDone` events |

The log lines an agent streams in its `logs` artifact go only to the task's logs in the history and to the agent's stream; the task's result keeps no file of them. The task's artifacts hold only what the agent returned, so an incident, the Allure report and the test management upload get only the log files the agent sent with its result (an execution agent's `execution_logs_<test case>.log`), and the task's logs in the history are replaced by those files when there are any.

Each open stream buffers at most 256 events: a newer `agentActivity` of a task replaces its undelivered one, and when the buffer is full the oldest and the new event are dropped and a `gap` event (`reason` `queueOverflow`, `since`, `until`: the numbers of the lost events) marks the loss; the dashboard UI then reloads its data through the read routes, as it does after the `snapshot` of a reconnect.

## Configuration

The shared settings (model providers, run limits, pricing, logging, Qdrant, the test management system, the internal-service key, the orchestrator's URL, and the RAG sync's timeout, lock lifetime and start allowance) are those of `AgentConfig` in the [main README](../README.md#core-configuration). The orchestrator's own settings, with their defaults in `src/main/resources/config.properties`:

| Property | Environment variable | Default | Description |
|----------|----------------------|---------|-------------|
| `agent.version` | `ORCHESTRATOR_VERSION` | `1.0.0` | The version on the dashboard and in the delegation card |
| `orchestrator.thinking.level` | `ORCHESTRATOR_THINKING_LEVEL` | `medium` | Thinking level of the routing and multi-agent routing models; `none` turns thinking off |
| `orchestrator.max.output.tokens` | `ORCHESTRATOR_MAX_OUTPUT_TOKENS` | the shared output cap | Output cap of the orchestrator's models |
| `orchestrator.routing.agent.prompt.version` | `ORCHESTRATOR_ROUTING_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the routing prompt |
| `orchestrator.multi.routing.agent.prompt.version` | `ORCHESTRATOR_MULTI_ROUTING_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the multi-agent routing prompt |
| `host`, `port` | `AGENT_HOST`, `PORT` | `localhost`, `8000` | The interface and port the orchestrator listens on, as every service; its image sets `AGENT_HOST` to `0.0.0.0`, and Cloud Run sets `PORT` |
| `source.url` | `SOURCE_URL` | `https://github.com/partarstu/agentic-qa-framework` | The source the service offers on `/api/source` |
| `orchestrator.url` | `ORCHESTRATOR_URL` | `http://localhost:8000` | The address the delegation card on `/a2a` advertises with `/a2a/`, which the agents stream their delegated requests to; set it wherever the agents reach the orchestrator at another address (a container network, Cloud Run's service URL), because it does not follow `PORT` |
| `test.environment.label` | `TEST_ENVIRONMENT_LABEL` | `Standard Test Environment` | The environment of an execution whose agent describes none, handed to the incident creation |
| `test.case.design.task.timeout.seconds` | `TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS` | `3300` | Longest run of a test case design from the moment a design agent takes it, and longest wait for one; the index update before it and the wait come on top, so such a request can outlast Cloud Run's 3,500 s |
| `test.execution.task.timeout.seconds` | `TEST_EXECUTION_TASK_TIMEOUT_SECONDS` | `500` | Longest run of a task without a limit of its own (a test execution, an incident creation, a requirements review) on an unattended agent |
| `supervised.test.execution.task.timeout.seconds` | `SUPERVISED_TEST_EXECUTION_TASK_TIMEOUT_SECONDS` | `3300` | Longest run of such a task on an agent whose skill carries the `supervised` tag, whose operator may take long to answer; keep it below the orchestrator's request timeout |
| `agent.discovery.ports` | `AGENT_DISCOVERY_PORTS` | `8001-8007` | The port range (`start-end`) or the single port (e.g. `8001`) the discovery probes on every host |
| `agent.discovery.hosts` | `AGENT_DISCOVERY_HOSTS` | `AGENT_BASE_URL` | Comma-separated base URLs of the hosts the discovery probes; blank turns the discovery off |
| `agent.tls.pinned.hosts` | `AGENT_TLS_PINNED_HOSTS` | (empty) | Comma-separated agent hosts (e.g. the UI agent's VM address) that the orchestrator reaches only over TLS 1.3 and only when they present the certificate of `AGENT_TLS_PINNED_CERT`; a plain-HTTP URL or any other certificate of such a host is refused |
| `agent.tls.pinned.cert` | `AGENT_TLS_PINNED_CERT` | (empty) | The PEM certificate of the pinned hosts (in the deployment, the secret `AGENT_TLS_CERT`); required when a host is pinned |
| `agent.auth.token` | `AGENT_AUTH_TOKEN` | (empty) | The agents' shared bearer token, which the orchestrator sends with every message and cancel to an agent |
| `orchestrator.api.key` | `ORCHESTRATOR_API_KEY` | (empty) | Key the workflow routes require as `X-API-Key` (503 while unset) |
| `issue.priority.field.id` | `ISSUE_PRIORITY_FIELD_ID` | `priority` | The Jira field of an incident's priority |
| `allure.home` | `ALLURE_HOME` | (empty) | The Allure command line's directory; unset, `allure` is taken from the path |
| `dashboard.username` | `DASHBOARD_USERNAME` | (empty) | The dashboard's user; the start fails without it |
| `dashboard.password.hash` | `DASHBOARD_PASSWORD_HASH` | (empty) | The bcrypt hash of the user's password; the start fails without a valid one |
| `dashboard.jwt.secret` | `DASHBOARD_JWT_SECRET` | (empty) | The secret the bearer tokens are signed with; the start fails without it |
| `dashboard.jwt.expire.hours` | `DASHBOARD_JWT_EXPIRE_HOURS` | `24` | Lifetime of a bearer token |
| `login.rate.limit.attempts` | `LOGIN_RATE_LIMIT_ATTEMPTS` | `5` | Login attempts of a client per window before 429 |
| `login.rate.limit.window.seconds` | `LOGIN_RATE_LIMIT_WINDOW_SECONDS` | `60` | The window of the login rate limit |
| `login.rate.limit.trusted.proxy.hops` | `LOGIN_RATE_LIMIT_TRUSTED_PROXY_HOPS` | `0` | Proxies in front of the service whose `X-Forwarded-For` entries are skipped to find the client (`1` on Cloud Run) |
| `dashboard.persistence.enabled` | `DASHBOARD_PERSISTENCE_ENABLED` | `false` | Whether the task history, errors and logs are persisted in Qdrant and restored at the start (`true`, `1` or `t`) |
| `qdrant.dashboard.collection.name` | `QDRANT_DASHBOARD_COLLECTION_NAME` | `dashboard_state` | The collection of the persisted dashboard state |
| `dashboard.log.retention.days` | `DASHBOARD_LOG_RETENTION_DAYS` | `1` | How long persisted log lines are kept |
| `dashboard.history.retention.days` | `DASHBOARD_HISTORY_RETENTION_DAYS` | `7` | How long persisted tasks and errors are kept |
| `dashboard.maintenance.interval.seconds` | `DASHBOARD_MAINTENANCE_INTERVAL_SECONDS` | `3600` | Interval of the pruning of the persisted state; must be positive |
| `rag.sync.job.name` | `RAG_SYNC_JOB_NAME` | (empty) | The Cloud Run job a sync starts (job mode) |
| `rag.sync.job.region` | `RAG_SYNC_JOB_REGION` | `us-central1` | The job's region, kept for the deployment's configuration |
| `rag.sync.service.url` | `RAG_SYNC_SERVICE_URL` | (empty) | The local sync service a sync is forwarded to (local mode) when no job is configured |


## Integration Tests

`WebhookIntegrationTest`, `DesignIndexUpdateIntegrationTest`, `DashboardIntegrationTest`, `ExecutionAgentModeIntegrationTest`, `DataDrivenExecutionIntegrationTest` and `RoutingIntegrationTest` of `org.quaia.orchestrator.integration`, tagged `integration`, start the orchestrator from its real bean scope (`OrchestratorStack`) in the test JVM. Qdrant, Zephyr, Xray and the local sync service are the doubles of `agent_core`'s test-jar, and the review, design, incident creation and execution agents and an agent that takes delegated tasks are `A2aAgentDouble`s on consecutive ports, which the discovery finds over its port range, each answering with its own task and its log, usage and result artifacts; only the routing models are scripted. They cover what needs control inside the process: one 409 of two concurrent syncs while the first holds its scope's lock, the index update before a design through the sync service under the project's lock and the flag the design agent gets when the sync fails, the login's rate limit, the delegated tasks with their usage in the task history, the task history after a restart, the routing model's result tools and thinking level, a data-driven test case of Xray run once per row of its dataset and uploaded as the iterations of one test run, and the card of an execution agent restarted in another mode taken over by the discovery with the task timeout of that mode (supervised or unattended).

```bash
mvn -B test -pl orchestrator -am -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false
```

## Deployment

The image is built by `deployment/Dockerfile` from the repository root after `mvn -B clean package -pl agent_core,orchestrator -am -P linux -DskipTests`: a Node stage builds the dashboard UI from `ui/` (`npm ci`, `npm run build`), the Allure command line `2.46.2` is downloaded and checked against its SHA-256, and the final image runs the shaded jar on the Corretto 27 JRE with the UI in `/app/static`, `ALLURE_HOME` set and the report directories `/app/allure-results` and `/app/allure-report`. The Cloud Run service is deployed as `orchestrator` with the flags `--memory=4Gi`, `--max-instances=1` (the agent registry and the running tasks live in memory, so a redeployment waits until no task runs), `--concurrency=80`, `--timeout=3500s`, the Allure report bucket mounted at `/app/allure-report`, and Cloud Run's `PORT`. Measured under these limits with one CPU, Cloud Run's default: the service answers about 4 seconds after the container starts and uses about 290 MiB at rest, under the JVM's default heap limit of a quarter of the memory (1 GiB).

### Local development

The IntelliJ IDEA configuration *Orchestrator* (`.run/`, not tracked, because it holds secrets) starts `org.quaia.orchestrator.OrchestratorServer` with every variable the orchestrator reads that QuAIA's `.env` holds; when that file has no dashboard login, *Orchestrator* carries a generated local one, whose user name and password are in `.run/http-client.private.env.json` next to the API key the trigger requests of `.run/Orchestrator triggers.http` use. The dashboard UI is developed with `npm run dev` in `ui/` (`ORCHESTRATOR_PORT` names the orchestrator the dev server proxies `/api` to) and tested with `npm test`.
