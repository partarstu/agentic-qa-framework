---
name: adding-orchestrator-workflow
description: Adds a workflow route to the QuAIA orchestrator (the orchestrator module) that receives a Jira webhook or an API call, delegates the work to agents over A2A and answers with the result, including the architecture-first check and the CALM update, the route and its workflow class, the agent selection, the dashboard, the README, the orchestrator version bump, unit tests, the acceptance tests the project requires and integration tests where worthwhile. Use when creating or extending an orchestrator workflow route or a multi-agent flow.
---

# Adding an Orchestrator Workflow

The workflows live in `orchestrator/src/main/java/org/quaia/orchestrator/workflows/`, one `@Singleton` class per group of routes that implements `OrchestratorServer.RouteGroup`; Avaje Inject hands every such bean to `OrchestratorServer`, which registers its routes at the start. Model a new workflow on the closest existing one:

| Pattern | Reference |
|---------|-----------|
| Jira webhook → one agent | `JiraWorkflows#reviewRequirements` (`/new-requirements-available`) |
| Agent task with a structured data part and its own timeout | `JiraWorkflows#design` (`/story-ready-for-test-case-generation`): `TaskDispatcher#send` with a `DataPart` and `TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS` |
| JSON request, a service that is no agent | `SyncRoutes` (`/update-jira-db`, `/update-test-case-db`, `/update-confluence-db`, `/update-sharepoint-db`) with `RagSyncTrigger` |
| Exclusive run and parallel fan-out to agents | `ExecutionWorkflow#executeExclusively` (`/execute-tests`), with `TestGroupRun` and `SingleTestRun` |
| Explicitly chosen agent, no routing model | `ExecutionWorkflow` (`/execute-test`), which passes the chosen agent as `pinnedAgentId` |

Copy this checklist and track progress:

```
- [ ] 1. Architecture check (architecture first)
- [ ] 2. Request and result records
- [ ] 3. Route and workflow class
- [ ] 4. Agent selection
- [ ] 5. Dashboard
- [ ] 6. CALM model
- [ ] 7. README documentation
- [ ] 8. Orchestrator version
- [ ] 9. Unit tests
- [ ] 10. Integration tests
```

## 1. Architecture check (architecture first)

Decide first whether the workflow alters the topology in `calm/architecture/execution-agents.arch.json`:

- A call to a service, agent or external system the orchestrator has no edge to yet → a `connects` relationship (or an `interacts` edge for a new agent fan-out).
- A new authentication or protection mechanism → a control on the node or relationship, with its requirement schema in `calm/controls/requirements/`.

A workflow that reuses existing agents and edges needs no change; say so explicitly. When the topology changes, *Architecture first (CALM)* in `AGENTS.md` applies: when the approved plan carries its approval line, continue with the next step; otherwise carry out steps 1-4 of its procedure before anything below.


## 2. Request and result records

- The request is a record nested in the workflow class, read with `JavalinAppFactory#requestBody`, which answers `422` with the reason when the body is malformed or the record's compact constructor refuses it; validate every field there (`JAVA_GUIDELINES.md` § 11), as `JiraWorkflows.StoryWebhook` does. A Jira webhook reads only the issue key, with `JiraWorkflows#issueKeyOf`.
- The agent's result reuses a record of `org.quaia.core.dto` when one fits (e.g. `TestCaseDesignResult`), since the agent sends the same record; otherwise a record only this workflow reads is nested in its class.

## 3. Route and workflow class

Start from [resources/ExampleWorkflow.java](resources/ExampleWorkflow.java), which compiles in the `workflows` package as it is. Rules:

- Add the route's path to `WORKFLOW_PATHS` of `OrchestratorServer`, which puts the `X-API-Key` check (`ORCHESTRATOR_API_KEY`) in front of it.
- Every failure goes through `ErrorRecorder#fail`, which records it for the dashboard and builds the `HttpFailure` that answers the request. The workflow lets a failure that already is an `HttpFailure` pass unchanged, so it is never recorded twice, and rethrows an `Error` unchanged after recording it, as `JiraWorkflows#failureOf` and the template do.
- A workflow that must not overlap with itself takes a lock as `ExecutionWorkflow#executeExclusively` does (`ReentrantLock#lockInterruptibly`, released in `finally`).
- Fan out to agents as `JAVA_GUIDELINES.md` § 9 describes, as `ExecutionWorkflow` does with `TestGroupRun`.
- A new setting (e.g. a timeout) goes into `OrchestratorConfig` and the orchestrator's `config.properties` (*Project conventions* in `AGENTS.md`).

## 4. Agent selection

`TaskDispatcher` sends a task to an agent and follows it to its end; `TaskArtifacts` reads what the agent answered:

| Helper | Purpose |
|--------|---------|
| `TaskDispatcher#sendText(input, taskDescription, pinnedAgentId)` | Selects an agent by the task description with the routing model (`RoutingAgent`), or takes the pinned agent, and sends a text task |
| `TaskDispatcher#send(message, taskDescription, pinnedAgentId, timeout)` | The same with an A2A `Message` (e.g. a `DataPart`); the timeout bounds the wait for a free agent and the task together |
| `TaskArtifacts#artifactsOf(task, taskDescription)` | Checks the task's status and returns its artifacts; fails when there are none |
| `TaskArtifacts#requireCompleted(task, taskDescription)` | The status check only, when no artifacts are needed |
| `TaskArtifacts#textsOf(artifacts, taskDescription, isTextRequired)` | The text parts |
| `TaskArtifacts#replyOf(artifacts, taskDescription, type)` | The agent's structured result as `AgentReply.Result`, or its `AgentExecutionError` as `AgentReply.Failure` |
| `TaskArtifacts#filesOf(artifacts)` | The file parts, without the usage report |
| `AgentRouter`, `MultiRoutingAgent` | The agents for a set of labels at once, as the execution workflow selects them per test type |

The routing model picks the agent whose card fits the task description best, so the description names what the agent is asked to do in the words of its card's skill. A task for a new kind of agent needs that agent first (the `creating-new-agent` skill).

## 5. Dashboard

Every task the dispatcher sends appears in the dashboard's task history with its agent, status, usage and logs, and every failure recorded through `ErrorRecorder` in its error history, so a workflow on `TaskDispatcher` and `ErrorRecorder` needs nothing more. A workflow that adds a state of its own the dashboard should show (as the RAG syncs show `rag-sync-status`) extends `DashboardService` and `DashboardRoutes`, and the UI in `orchestrator/ui` with its tests (*Commands* in `AGENTS.md`).

## 6. CALM model

When the topology changes, the CALM files carry the change the user approved in step 1 and validate (*Commands* in `AGENTS.md`).

## 7. README documentation

Add the route to the *Routes* table of `orchestrator/README.md` (guard and purpose, with the request's fields), and every new setting to its *Configuration* table. When this completes every item of the workflow's plan, move what the plan records that is still needed into the READMEs and move the plan file into `plans/done/` (*Working with the user* in `AGENTS.md`).

## 8. Orchestrator version

A new or changed workflow alters the orchestrator's logic, so bump `agent.version` in `orchestrator/src/main/resources/config.properties` (`ORCHESTRATOR_VERSION`) as *Versioning* in `AGENTS.md` prescribes; a new route is MINOR. While the version freeze of *Versioning* in `AGENTS.md` is in force, bump nothing.

## 9. Unit tests

Use the `writing-unit-tests` skill and model the tests on `orchestrator/src/test/java/org/quaia/orchestrator/workflows/JiraWorkflowsTest.java`, which starts the server from its bean scope on a free port (`TestOrchestratorConfig#startableWith`) with a mocked `TaskDispatcher` and calls the routes over HTTP. Cover the answer of a completed task, an agent's `AgentExecutionError`, a failed or missing task, an invalid body (`422`) and a missing or wrong API key (`401`).

```bash
mvn test -pl orchestrator -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=<WorkflowClass>Test
```

## 10. Integration tests

Where the plan decides they are worthwhile, with the `writing-integration-tests` skill: on `OrchestratorStack` in `orchestrator/src/test/java/org/quaia/orchestrator/integration/` (model them on `WebhookIntegrationTest`).

