# QuAIA™ - Quality Assurance with Intelligent Agents

This repository contains QuAIA™ as one multi-module Maven project: the orchestrator, which receives Jira webhooks and the requests of its dashboard and runs the review, design and execution workflows; the A2A agents it routes the work to (requirements review, test case design, incident creation, UI and API test execution); and the services they share (RAG sync, prompt guard, embedding). Every agent and service is built on the shared `agent_core` library with LangChain4j, Avaje Inject, Javalin and the A2A Java SDK, uses one configuration scheme and one structured log layout, and talks to the others over A2A or HTTP.

## Demo

Watch a demo of the UI and API test execution agents running as a part of QuAIA™ in action:

[QuAIA™ Framework Demo](https://youtu.be/LUf6ydlKfIU)

## Project Structure

The project is organized into the following modules:

```
<repository>\
├── pom.xml                      (Parent POM)
├── cloudbuild-images.yaml       (Cloud Build configuration that builds and publishes their images)
├── deploy\                      (Deployment manifest of the QuAIA workloads, the entry point deploy.py and the Google Cloud provider)
├── calm\                        (Architecture model)
├── agent_core\                  (Shared Library)
│   ├── pom.xml
│   └── src\main\java\...
├── knowledge_graph_core\        (Shared knowledge graph library)
│   ├── pom.xml
│   └── src\main\java\...
├── ui_test_execution_agent\     (Executable UI Agent)
│   ├── pom.xml
│   ├── deployment\              (Docker & deployment scripts)
│   └── src\main\java\...
├── api_test_execution_agent\    (Executable API Agent)
│   ├── pom.xml
│   ├── deployment\              (Docker & deployment scripts)
│   └── src\main\java\...
├── incident_creation_agent\     (Executable Incident Creation Agent)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile)
│   └── src\main\java\...
├── requirements_review_agent\   (Executable Requirements Review Agent)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile)
│   └── src\main\java\...
├── test_case_design_agent\      (Executable Test Case Design Agent)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile)
│   └── src\main\java\...
├── orchestrator\                (Executable Orchestrator with its dashboard)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile)
│   ├── ui\                      (Dashboard UI, React + TypeScript)
│   └── src\main\java\...
├── rag_sync\                    (RAG sync job and local sync service)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile)
│   └── src\main\java\...
├── prompt_guard_service\        (Prompt guard service)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile with the model)
│   └── src\main\java\...
├── embedding_service\           (Embedding service)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile with the model)
│   └── src\main\java\...
├── document_conversion_service\ (Document conversion service)
│   ├── pom.xml
│   ├── deployment\              (Dockerfile with LibreOffice)
│   └── src\main\java\...
```

### Module Overview

* **`agent_core`**: A shared library module containing the core framework logic, data transfer objects (DTOs), base agent classes, budget
  management, and generic utilities. This module provides:
    * **`AbstractServer`**: Base class for agent servers providing common HTTP server initialization and A2A endpoint configuration,
      routing streaming methods to a Server-Sent Events (SSE) response and all other methods to a single JSON-RPC response. Request bodies
      are parsed with the A2A SDK's JSON-RPC parser, which takes the A2A 1.0 method names (`SendMessage`, `SendStreamingMessage`, `GetTask`,
      `CancelTask`, `SubscribeToTask`); A2A 0.3 is not supported, so its method names (`message/send` and the others) are answered with method not found and its field `params.configuration.pushNotificationConfig` with invalid params, and failures are answered with the
      corresponding spec-compliant JSON-RPC error (method not found, invalid params, invalid request, parse error, or internal error). The SDK denies every task operation unless a task authorization provider allows it; the agents register one that allows all operations, because access to the endpoint is already guarded by the bearer token (`AGENT_AUTH_TOKEN`). `GetTask` and `CancelTask` return the task itself as the JSON-RPC `result`, as the A2A specification defines, while `SendMessage` and the streamed events wrap it in a `task` field. Push notifications are not supported and are ignored in requests.
    * **`AbstractAgentExecutor`**: Base class for agent executors handling the test case execution lifecycle. It streams incremental
      progress (step/precondition results, log lines) to the caller via a `StreamingEventEmitter` and emits a final consolidated
      `TestCaseRun` artifact on completion, preceded by the task's `agentUsage` artifact. It also supports the A2A `tasks/cancel` method: a cancel request interrupts the
      running execution thread and transitions the task to the `canceled` state, suppressing any terminal completion/failure event from
      the aborted run. Cancelling when no task is running yields a `TaskNotFoundError`, and cancelling an already-terminal task yields a
      `TaskNotCancelableError`, as required by the A2A specification.
    * **`StreamingEventEmitter`**: Abstraction that bridges live execution progress (step results, precondition results, log lines) to the
      A2A streaming channel without coupling execution code to the transport layer.
    * **`GenericAiAgent`**: Core interface for all AI agents with retry logic and budget management. An agent that cannot produce its result at all ends its run with the interruption tool (`interruptExecution`, the `GenericAiAgent.ExecutionInterruption` record) and a reason; `GenericAiAgent` then throws the unchecked `GenericAiAgent.AgentInterruptedException`, which `executeAndGetResult` and `executeWithRetry` let pass without a retry, so that the caller handles it or lets it propagate to the task, which then ends with `ERROR` and the reason. An interruption that the model sends in the same answer right after its result tool is ignored with a warning, because the result is already returned and checked; any other tool's answer between them keeps the interruption, and so does a result of another type than the agent's own (the type argument of its `GenericAiAgent`), such as the duplicate check of the incident creation agent.
    * **`AgentServiceDefaults`**: The setup every agent's AI service gets through `withAgentDefaults(...)`: the tool error handler with its tool-arguments handler, the interruption tool for agents whose final-result tool is passed as an object (the `InheritanceAwareToolProvider` offers it itself), and an output guardrail that asks the model again, up to three times, when it answers with plain text instead of a tool call; the result of the answer after such a reprompt is extracted like any other.
    * **`BudgetManager`**: Accounts the usage of every model call (requests, input tokens with the cached ones, cache reads and writes, output tokens, requested tool calls) to its task, sub-agent operation and model, and enforces the token budget and the optional request and tool-call limits per task. An agent that runs several tasks at once binds the work of each task with `callInTask`, so concurrent tasks keep separate accounts, and work a task hands to other threads runs in its **`TaskContext`** (its log fields, budget account and activity sink); **`TaskTokenUsage`** releases a finished task's usage, records it as token metrics and reports it as the `agentUsage` artifact with the estimated cost, which every agent sends.
    * **`TestContextDataTools`**: Shared tools for loading and managing test data (JSON, CSV).
    * **`TestExecutionContext`**: Shared request-scoped execution state for step history, precondition history, and shared data; test case data is passed explicitly by the agents instead of being stored in the context.
    * **`DefaultToolErrorHandler`**: Centralized tool error handling with configurable retry policies. A failed tool call goes back to the model, which decides whether to call the tool again; it is never re-executed automatically, and its retries are counted per tool within one agent invocation and start afresh when the tool succeeds, so the failures of one tool do not use up the budget of another and only failures in a row end the run. A tool whose failure must end the run at once (because a later step depends on its result, or its effect may already have happened) throws it through `AbstractTools#rethrowAsRunEndingToolException` with the category `NON_RETRYABLE_ERROR`, which the handler does not give back to the model. Its `toolArgumentsErrorHandler()` is registered on every agent and counts against the same retries: tool-call arguments the framework cannot parse (e.g. an object parameter sent as an unbalanced JSON string, which a vLLM tool parser can pass through as-is) are returned to the model with the parse error so it can call the tool again, until the retry policy is exhausted, also in supervised mode.
    * **`InheritanceAwareToolProvider`**: Enhanced tool provider that supports tool inheritance and discovery, and offers the interruption tool next to the agent's own tools unless it is built without it, as `AgentTaskExecutor` builds a main agent whose `MainAgentRun` says so (the test case design's lead, which only routes between its steps); such an agent gets a call of a tool it does not have back as a tool error instead of failing. It registers every tool with the `returnBehavior` of its own `@Tool` annotation, so the final-result tool (`IMMEDIATE_IF_LAST`) ends the agent loop whenever it is the last call of a model response, also when the model batches it after an action (e.g. `[leftMouseClick, endExecutionAndGetFinalResult]`), without another model turn.
    * **`LogCapture`**: Captures the structured log lines of the agent's own loggers (`org.quaia`) while a task runs, streams them to the caller and keeps them for the test result.
    * **`TestExecutionResult.SystemInfo`**: DTO for capturing device/OS/browser information.
    * **`AgentTaskExecutor`**: The executor of the agents that answer a task with one structured result (the QuAIA agents): it runs one agent per A2A task and answers with the `agentExecutionResult` artifact, the `agentUsage` artifact and the task's JSON log lines, streamed as the `logs` artifact while the agent runs; a failure answers with the error and fails the task. It builds on **`BoundedTaskExecutor`** (at most `AGENT_MAX_CONCURRENT_TASKS` tasks at a time, one by default, a further task waiting for a free slot; cancel by interrupt with a grace period; the execution agents always run one), **`BoundedTaskExecutor.TaskRun`** and **`TaskEvents`** (the events of one task, sent in order from any thread), which every executor shares. Its subclasses build the main agent from `mainAgentSetup`, which adds the activity tool and its prompt instruction and grants the task the doubled tool-call limit for the activity reports in the same call.
    * **`ExpiringTaskStore`**: The A2A task store of every agent: the SDK's in-memory store, which keeps a task until it is deleted, extended to delete a finished task one minute after it ended, so that a long-running agent's heap does not fill with finished tasks. A finished task can therefore be read back (`GetTask`, `SubscribeToTask`) for one minute only.
    * **`ActivityTools`**: The `reportActivity` tool, with which an agent sends working status messages to the caller of its task.
    * **`BoundedChatModel`** and **`GuardedChatModel`**: Every model `ModelFactory` creates keeps its task's request and tool-call limits and stays inside its context window (dropping the oldest tool results and turns before a request would fill 90% of it), and, when `PROMPT_INJECTION_CHECK_ENABLED` is on, has the prompt guard screen the newest untrusted inputs of every request.
    * **`StructuredLogEncoder`** (`logback-structured.xml`): The JSON log lines of every agent and service, with the task's `agentName`, `taskId` and `agentId`.
    * **Clients** (`org.quaia.core.clients`): the clients of the external systems the QuAIA agents share, all on **`HttpCalls`** (one HTTP client, a retry policy per service, `Retry-After`, path-segment checks of untrusted keys): **`AtlassianMcpTools`** (the allow-listed tools of the Atlassian MCP server, one session per task authenticated with the Jira account's basic auth, a broken session retried only for read-only or idempotent tools), **`TestManagementClient`** (`ZephyrClient` or `XrayClient`, chosen by `TEST_MANAGEMENT_SYSTEM`), **`VectorSearch`** (dense search in Qdrant over its REST API, guarded against collections whose vectors do not fit the embedding model), **`TextEmbedder`** (the one embedding interface, implemented by the embedding service client `EmbeddingServiceModel` and by `EmbeddingService` of `knowledge_graph_core`) and **`DelegationClient`** (sends a task with a capability, an input and a task name to the orchestrator's delegation endpoint with the internal service key and a time limit, and returns the delegated agent's artifacts without interpreting them; each agent reads them with its own records).

* **`ui_test_execution_agent`**: The executable application module that implements the specific logic for UI testing. It includes:
    * **`UiTestAgent`**: Main entry point for UI test execution.
    * **`UiTestAgentConfig`**: UI-specific configuration (element locator, operator panel and prompts, video recording, vision agents).
    * **`VisualStateHolder`**: The screen state of the running test case, kept next to the shared `TestExecutionContext` of `agent_core` so that the whole request scope - the UI flow and the context tools alike - works on one context.
    * UI-specific agents for visual grounding, element interaction, and verification.
    * Computer vision capabilities using OpenCV.
    * Tools for mouse/keyboard control.
    * Knowledge graph integration with Neo4j for persistent element and procedure storage.
    * Operator prompts: every operator interaction goes through the `OperatorPrompts` interface, implemented by the operator panel's `WebOperatorPanel` as prompts in the browser; the procedure editor is one multi-view prompt (`ProcedureEditorPrompt` on the server) whose actions run on `UiElementResolutionService`, `SuggestionService`, `SimilarChildrenService`, `ProcedureEditorPrompt.ProcedureEditorRules` and `ProcedureSelectionRules`. The agent has no Swing UI.
    * **Orphan cleanup**: `KnowledgeIngestionService` collects all UI element IDs reachable from a procedure before updating it. After removing `TARGETS`/`CONTAINS` relationships, `ProcedureRepository.deleteUiElementsIfOrphaned` deletes any UI element no longer referenced by any atomic procedure. `deleteDescendants` is orphan-aware: it removes `CONTAINS` edges and only deletes a child procedure node when it has no remaining parents, recursively.
    * Deployed as a **GCE VM** with VNC access.

* **`api_test_execution_agent`**: The executable application module that implements the specific logic for API testing. It includes:
    * **`ApiTestAgent`**: Main entry point for API test execution.
    * **`ApiTestAgentConfig`**: API-specific configuration (HTTP client, proxy, timeouts, authentication).
    * **`ApiPreconditionActionAgent`**: Executes and verifies API preconditions (auth setup, data creation).
    * **`ApiTestStepActionAgent`**: Executes and verifies individual API test steps.
    * **`ApiRequestTools`**: HTTP request execution with multiple authentication types (Basic, Bearer, API Key).
    * **`ApiAssertionTools`**: Response validation (JSON Schema, OpenAPI spec, status codes, JSON paths).
    * **`ApiContext`**: Session management (cookies, variables, configuration).
    * Deployed as a **Cloud Run** service.

* **`knowledge_graph_core`**: The knowledge graph model, the procedure, phrase and query-support repositories and the embedding service shared by the agents that read the graph.


* **`incident_creation_agent`**: QuAIA's incident creation agent: for a failed test execution it searches for already reported bugs and creates a bug in Jira through the Atlassian MCP server when it finds no duplicate, links it to the test case and attaches the execution's files. It runs on `AgentTaskExecutor` and the clients of `agent_core`, and is deployed as an internal **Cloud Run** service; see [its README](incident_creation_agent/README.md).

* **`requirements_review_agent`**: QuAIA's requirements review agent: it reviews a Jira user story with its attachments and, when document retrieval is on, the reference documentation of Confluence and SharePoint, in parallel focused reviews that it merges, and posts the review to the story as a comment. It runs on `AgentTaskExecutor` and the clients of `agent_core`, and is deployed as an internal **Cloud Run** service; see [its README](requirements_review_agent/README.md).

* **`test_case_design_agent`**: QuAIA's test case design agent: after the orchestrator updated the index of the project's existing test cases, it reads the user story, checks the project in the test management system, generates the test cases of the story, reviews and fixes them in a loop, and then saves, classifies and comments them in Zephyr or Xray after a duplicate check against the project's saved test cases. It runs its generation, review and classification agents in process, on `AgentTaskExecutor` and the clients of `agent_core`, and is deployed as an internal **Cloud Run** service. A design that fails after reading the story comments the failure on it once; see [its README](test_case_design_agent/README.md).

* **`rag_sync`**: QuAIA's RAG sync, no agent: it indexes the issues of a Jira project, the test cases of a project, a Confluence space and a SharePoint drive into the Qdrant collections the agents search, with the text of their attachments and documents (PDF, office files through the document conversion service, images read by OCR). It runs as the command-line runner of the **Cloud Run** sync job, which the orchestrator starts per scope, and as a local sync service for the stack; both share the scope lock, the fingerprints and the stored outcome of `agent_core`'s `clients.vector.sync`; see [its README](rag_sync/README.md).

* **`orchestrator`**: QuAIA's orchestrator, no agent: it receives the Jira webhooks and the requests of its dashboard, discovers the A2A agents on the configured hosts and ports, routes each task to an agent with its routing model, runs the review, design and execution workflows (incidents, the Zephyr or Xray upload and the Allure report of the results included), starts the RAG syncs, takes the requests one agent delegates to another on its own A2A endpoint, and serves the dashboard UI with its API, login and live event streams. It is deployed as a **Cloud Run** service; see [its README](orchestrator/README.md).

* **`prompt_guard_service`**: QuAIA's prompt guard service, no agent: it tells whether a text is a prompt injection with the multilingual Horizon-Labs prompt-injection-guard-small classifier, run in process on ONNX Runtime with the model's own tokenizer, cutting a long text into overlapping windows of the model's size. The QuAIA agents call it through `agent_core`'s `PromptGuard` before they pass a text from outside to a model. It serves `/check` and `/health`, ships its model in its image and is deployed as an internal **Cloud Run** service; see [its README](prompt_guard_service/README.md).

* **`embedding_service`**: QuAIA's embedding service, no agent: it embeds document and query texts with Google's EmbeddingGemma 2, run in process on ONNX Runtime with the model's own tokenizer, every text whole after the retrieval prompt of its side. The QuAIA agents and the RAG sync reach it through `agent_core`'s `EmbeddingServiceModel`. It serves `/embed-document-text`, `/embed-query-text`, `/health` and `/ready`, ships its model in its image and is deployed as an internal **Cloud Run** service; see [its README](embedding_service/README.md).
* **`document_conversion_service`**: QuAIA's document conversion service, no agent: it converts office documents and presentations to PDF with a headless LibreOffice, spreadsheets to Markdown (one table per worksheet with row numbers and column letters) and PDFs to one PNG per page for the models that cannot read a PDF. The requirements review and test case design agents (for the story's Jira attachments) and the RAG sync reach it through `agent_core`'s `DocumentConversionClient`. It serves `/convert/pdf`, `/convert/markdown`, `/convert/page-images`, `/health` and `/ready` behind the internal service key and is deployed as an internal **Cloud Run** service; see [its README](document_conversion_service/README.md).


### Core Architecture

The project uses **[Avaje Inject](https://avaje.io/inject/)** for dependency injection across all modules.
The core module provides the shared abstractions every agent and service builds on:

```
┌──────────────────────────────────────────────────────────────────────────────┐
│                               agent_core                                     │
├──────────────────────────────────────────────────────────────────────────────┤
│  AbstractServer ◄──────────── every agent's A2A server                       │
│  AbstractAgentExecutor ◄───── UiAgentExecutor, ApiAgentExecutor              │
│  AgentTaskExecutor ◄───────── the executors of the QuAIA agents              │
│  JavalinAppFactory ◄───────── the HTTP servers of the services               │
│  AgentConfig ◄─────────────── every module's configuration                   │
│  AgentCardProducer ────────── the one agent card builder                     │
│  GenericAiAgent ◄──────────── All specialized agents                         │
│  OperationExecutionResult ─── Unified execution results                      │
│  TestExecutionContext ──────► Shared execution context                       │
│  DefaultToolErrorHandler ──── Centralized error handling                     │
│  clients ──────────────────── Jira, MCP, Zephyr/Xray, Qdrant, embedding, ... │
└──────────────────────────────────────────────────────────────────────────────┘
```

### Module Dependency Diagram

```
                    test-execution-agent-parent (Parent POM)
                                     │
        ┌────────────────────────────┤
        ▼                            ▼
   agent_core ◄──────────── knowledge_graph_core
 (Shared Library)            (Knowledge graph)
        ▲                            ▲
        │                            │
        ├── ui_test_execution_agent ─┘        (GCE VM, VNC)
        ├── api_test_execution_agent          (Cloud Run)
        ├── requirements_review_agent         (Cloud Run)
        ├── test_case_design_agent            (Cloud Run)
        ├── incident_creation_agent           (Cloud Run)
        ├── orchestrator                      (Cloud Run)
        ├── rag_sync                          (Cloud Run job and local service)
        ├── prompt_guard_service              (Cloud Run)
        ├── embedding_service                 (Cloud Run)
        └── document_conversion_service       (Cloud Run)
```

Every agent and service depends on `agent_core` (its tests also on `agent_core`'s test-jar with the shared test doubles); the UI agent also on `knowledge_graph_core`.

## Key Features

### Shared Across Agents

- **A2A Protocol Support**: Both agents implement the Agent-to-Agent (A2A) protocol for inter-agent communication, including the
  streaming `message/stream` (and `tasks/resubscribe`) methods served over Server-Sent Events (SSE). The agent cards advertise
  `capabilities.streaming = true`.
- **Task Cancellation**: The A2A `tasks/cancel` method interrupts the currently running test execution and transitions the task to the
  `canceled` state, suppressing the terminal completion/failure event of the aborted run. A cancel request for a task that is not running
  returns `TaskNotFoundError`, and one for an already-terminal task returns `TaskNotCancelableError`, per the A2A specification.
- **Live Streaming of Progress and Logs**: Streaming clients receive incremental events as execution advances — before each test step or
  precondition runs, a `working` status update carrying an `AbstractAgentExecutor.ExecutionActivity` payload announces what is *about to execute* (so a live
  dashboard can show the current activity); each precondition and test step result is then streamed as an artifact the moment it is
  recorded; and captured log lines are streamed live as appended chunks of the `logs.txt` file of a single growing `logs` artifact. UI step
  screenshots are streamed as part of the corresponding step events. Regardless of streaming, the run always concludes by emitting a single
  consolidated `TestCaseRun` (full result JSON + logs file + end-of-test general screenshot); per-step screenshots are not
  re-bundled there since they already arrived with their step events, so non-streaming `message/send` callers still receive one
  ready-to-consume result object without having to reassemble the individual events.
- **Endpoint Authentication**: When `agent.auth.token` / `AGENT_AUTH_TOKEN` is set, every request to the main A2A endpoint must
  carry a matching `Authorization: Bearer <token>` header (compared in constant time); otherwise it is rejected with `401`. The
  `GET /.well-known/agent-card.json` discovery endpoint stays public. If no token is configured the endpoint is unauthenticated and a
  startup `WARN` is logged — set a token for any non-local deployment.
- **Secret Masking**: At the start of every run, each test data value whose key matches `sensitive.data.key.pattern` (passwords, PINs, tokens, API keys, credentials by default) is replaced in the test context by a `{{secret:<key>}}` placeholder. Prompts, dialogs, logs (the application's own log output included) and the result artifacts carry only the placeholder or the redacted value; the real value is resolved back solely by the tool that consumes it — the keyboard tools of the UI agent and the outgoing HTTP request (URL, headers and body) of the API agent. Logged stack traces are redacted too (the `%redactedEx` conversion word of the text appenders and the throwable converter of the JSON appender), and a tool error message returned to the model has its registered secrets replaced before the model sees it.
- **Test Case Input**: A task carries the test case as one A2A data part, a `TestCase` in camelCase (`name`, `preconditions`, `testData`, `testSteps`); a task without that data part, with several, with a field `TestCase` does not have, or with a test case without a name or steps fails at once with the reason. Free text is not parsed.
- **Budget Management**: Token budget controls for all executions, with time and tool-call budgets activated for unattended executions to prevent runaway automation without limiting supervised operator workflows. The run-wide time and token budgets are checked before every tool call, and an exceeded budget (`BudgetManager.BudgetExceededException`) reaches the run unwrapped by the tool error handlers, so a long sub-agent loop stops at its next tool call. The tool-call budget stays per step, as it is reset after each step. An agent may also limit the model requests and the tool calls of a whole task (`agent.request.limit.per.task`, `agent.tool.calls.limit.per.task`; none by default): every model is wrapped so that a request beyond the limit is not sent, and a tool call beyond its limit is not run.
- **Run-level retry of transient provider failures**: an agent operation that fails on a transient error of the model provider (a transport error, or HTTP 404, 429, 500, 502, 503 or 504, also when every failure of several that failed together is one) runs again, at most three runs 5 s and then 10 s apart, with a warning per retry; every other failure ends it at once. It comes on top of the transport retries of the model clients (`MAX_RETRIES`).
- **Context window bound**: a request that would fill more than 90% of its model's context window first has the results of all but the newest 6 tool calls replaced by `[tool result cleared]` (the calls stay, so the model still sees what it already did) and, if that is not enough, loses its oldest model turns, while the instructions, the first user message and the newest turn stay. The window comes from the provider's model catalogue (Anthropic API, Gemini API, read once per model on the first request) or from `QWEN_CONTEXT_WINDOW`; a model without a known window is bounded by a fallback window of 200,000 tokens.
- **Files for the model**: the image, PDF, text, video and audio files of an A2A request reach the agent's model as content; a file of another media type is logged and left out, and every file stays available to the agent's tools. Video and audio go only to the Gemini providers; for every other provider the same model wrapper leaves them out of the request with a warning, because those providers reject the whole request.
- **Office attachments and PDFs for every model**: the requirements review and test case design agents hand the model a story's office attachments converted by the document conversion service (`DOCUMENT_CONVERSION_SERVICE_URL`): a document or presentation (`.doc`, `.docx`, `.odt`, `.rtf`, `.ppt`, `.pptx`, `.odp`) as a PDF, a workbook (`.xls`, `.xlsx`, `.ods`) as Markdown with one table per worksheet, recognized by the file extension. Every attachment lies in the user message between a start and an end marker with its position and file name (`=== Attachment 1 of 2: "requirements.docx" - start ===`). A model whose provider cannot read a PDF (the self-hosted Qwen and Holo models on vLLM) gets every PDF of a user message as one image per page instead, each after a `Page N of M` label, rendered by the same service and cached for the next turns; pages beyond the service's page limit are left out and the last label says so. An attachment the service cannot convert, or every office attachment and every such PDF while the service's URL is unset, is left out with an `ERROR` log and the run goes on.
- **Token Accounting per Sub-Agent Operation**: Every model call is attributed to the operation that made it, named by its action (e.g. `execute_test_step`, `ground_element`; a main agent that delegates the core of its task carries ` (lead)`, e.g. `design_test_cases (lead)`), including the prompt tokens the provider served from its cache. The counts reach the caller three ways: a debug log line per call, the `agentUsage` artifact of the finished task (`usage.json` with the totals, the cost estimated with `MODEL_PRICING` and one entry per operation and model, named by the distinct models of its operations; the same for every agent, emitted on the successful *and* the failing path of the test execution agents and on the successful one of the QuAIA agents), and OpenTelemetry metrics recorded once per finished task — see [Telemetry](#telemetry-opentelemetry). Releasing a finished task's usage is atomic with respect to model calls still being recorded, so no call is lost between the report and the cleanup.
- **Structured Logging**: Execution logs captured and streamed live during execution as JSON lines (see *Configuration*), which the
  operator panel shows rendered as text. Only the application's own logger
  (`org.quaia`) is streamed to clients, so framework/third-party lines never enter the client stream. The optional
  `model.logging.enabled` toggle defaults to `false` because
  enabling it streams sensitive data (prompts and model responses).
- **System Info Capture**: Device, OS, browser, and environment information in results.
- **Diagnosable Failures**: A run that breaks unexpectedly still reports what it had captured. Both agents' outer failure paths
  return the captured logs (and, for the UI agent, the recording path) instead of an empty result, and the A2A executor flushes the
  buffered log lines before it completes *or* fails the task — after the terminal event the task accepts no further artifact, so logs
  flushed later would never reach the caller.

### UI Test Agent Specific

- **Visual Grounding**: AI-powered element location using screenshots and descriptions. The shape in which the model is asked to report a location is configurable via `element.locator.grounding.output.format`: `BOUNDING_BOX` (default) asks for two opposite corners and suits general-purpose vision models such as Gemini and Claude, while `CENTER_AND_SIZE` centres the result on a single element's click position, which is what dedicated GUI grounding models such as Holo3.1 natively predict. Only the click position of such models should be relied on - any size reported alongside is not a measurement of the element.
- **Grounding request transport**: a self-hosted grounding model (`element.bounding.box.agent.model.provider=hcompany` or `qwen`, with `CENTER_AND_SIZE`) is asked the way its vendor documents it - no system message, the image ahead of the instruction, and the answer constrained by a JSON schema - instead of through the agent framework's final-result tool. Every other model keeps the tool-calling path. This is not cosmetic: asked through a tool call, the same model reports the visually salient element rather than the one the test data names, selecting the highlighted dropdown entry or the wrong calendar day while the test data sits verbatim in the prompt. Both families are asked for a click position and nothing else, exactly as their vendors document localization, but they need different schemas - Holo3.1 answers the plain `{x, y}` of H Company's `VisualLocalizerOutput`, while Qwen3.8 reads those same keys as a box's top-left corner and must be asked for `point_2d` instead - so each has its own `UiElementGrounder.GroundingProtocol`. Neither model is asked how large the element is, so the rectangle handed back to the locator is a fixed 50x50 placeholder centred on the predicted point.
- **HDR Color Correction**: Optional sRGB gamma correction for screenshots captured on HDR-enabled monitors (enabled via `hdr.color.correction.enabled=true`).
- **Operator Panel**: A password-protected browser UI on its own port (`panel.port`, default `8443`, TLS in the cloud) with the run's timeline, status and log tail, the live view of the agent's screen relayed to Xvnc's Unix socket, the knowledge graph health report on its *Health* tab, and on its *Knowledge* tab a read-only exploration of the graph (a searchable procedure map, an element gallery, a 3D overview that lights up the running procedures, weekly trends, failure timelines and why each procedure was chosen, from the run history the agent records); one session and one tab at a time, the newest taking over (see [its README](ui_test_execution_agent/README.md)).
- **Screen Recording**: Captures video of test execution for debugging.
- **Knowledge Graph**: Neo4j-backed persistent storage for UI elements and reusable procedures with vector search.
- **Supervised/Unattended Modes**: Interactive or fully automated execution. In supervised mode, after a failure or halt the
  next-action prompt of the operator panel offers an explicit "Rerun the test step" (or "Rerun the precondition") and — once an
  atomic procedure has executed — "Rerun the last action"; after a halt it first offers to go on: "Proceed with this step" before
  the step runs, "Go on with the next step" after it succeeded. The reruns and "Proceed with this step" always refetch the procedure
  from the knowledge DB before running it, and a procedure created from that prompt is rerun instead of the original one. Edits and creations made from that
  prompt are persisted immediately and reopen it; only an explicit rerun or terminate leaves the loop.
- **Operator Panel Prompts**: Every operator question is a prompt in the browser panel, never a window on the agent's display. The server
  holds the deadline, the default and the validity of each answer: a countdown applies its default at its end, pauses while the
  operator's pointer is on the prompt and can be held up to `panel.prompt.max.wait.minutes`, a prompt without a countdown applies its default there or fails the run, and a cancelled task closes
  its prompt. A supervised agent therefore refuses to start without `panel.password` or without the built panel frontend.
- **Supervised Tool-Call Round Trips**: The unattended tool-call budget (`agent.tool.calls.budget.unattended`) caps the
  tool-calling round trips of one sub-agent run (LangChain4j's `maxToolCallingRoundTrips`) — but only in fully unattended runs. In supervised mode the framework default
  of 100 applies instead, since an operator can always intervene and a halted-and-resumed step can legitimately need more
  round trips.
- **Ancestor Chain for Decomposed Steps**: When a composite procedure is decomposed, every atomic step it produces carries the whole chain of composites it came from. The chain goes into the action and verification prompts innermost first (the direct parent, then the parent of that level, and so on), each level stating only the data, expected results and notes it declares, and the outermost level additionally the data of the whole test step (or test case precondition) — context the agent must not execute or verify on its own. The confirmation prompt shows it as a breadcrumb, so "Click 'Save'" is no longer judged without knowing which flow it serves. A decomposed atomic step gets only its own stored data as the data relevant to it, so a step like "Click on the search field" never mistakes the test step's data for its own; an atomic procedure matched to the test step or precondition directly gets that item's data. Every prompt section without content (the data, the test execution context data, a detail of a level) is left out instead of being rendered as `none`.
- **Interactive Element Resolution Budget**: An element resolution started from the procedure editor is bounded by
  `element.resolution.max.duration.millis` (default 5 minutes) instead of the much shorter automated-action timeout. When the
  budget expires, the worker is interrupted and the operator is told that the location *timed out after N ms*, distinctly from a
  resolution that actually failed. Cancellation is best effort: the agent only stops at its next interruptible point.
- **Self-Closing Failure-Context Prompt**: The failure-context prompt counts down
  (`failure.context.dialog.countdown.seconds`, default 30) and closes itself without capturing anything if nobody reacts, so an
  unattended-in-practice run is not blocked by it. The countdown is held as soon as the operator starts filling the form in.
- **Forgiving Phrase-Property Repair**: The startup backfill of missing phrase nodes still aborts the start when it fails, but the
  backward repair of stale `prerequisites`/`effects` node properties only logs a `WARN` per procedure and a `WARN` summary and lets
  the agent start: the phrase nodes remain authoritative, and the repair is retried on the next start.
- **Parallel Procedure Prefetch**: Overlaps the current atomic procedure's execution with prefetching of the next atomic procedure context in unattended mode. The prefetched prerequisite check of the next procedure runs against the state predicted for when the current one has succeeded: its effects are added, and every composite procedure it is the last child of is closed the way the live execution closes it (its children's effects are dropped and its own effects are promoted).
- **Non-Blocking State Recording**: Asynchronous persistence of non-critical state data in unattended mode.
- **Configurable Verification Granularity**: Option to verify expected results per test-step instead of per-atomic-procedure.
- **Type-Faithful Procedure Editor**: An existing procedure is always rendered with the field set of its own type, not of the item it
  was opened from — a precondition shows *Relevant Data*, a test-step procedure shows *Test Data* and *Expected Results*. Saving keeps
  the loaded procedure's type and its stored Test Data even when that field was not rendered, so a hidden field is never wiped. The
  procedure searches label every row as precondition or test step, show the current item's type by default (the type filter
  reveals the rest), and picking a procedure of the other type for execution asks for confirmation first.

### API Test Agent Specific

- **Multiple Auth Types**: Basic, Bearer Token, and API Key authentication.
- **Outbound Request Guards (SSRF / file-exfiltration)**: Tool-layer enforcement independent of the model. Requests to SSRF-sensitive
  ranges (loopback, link-local, site-local, multicast, wildcard, `0.0.0.0/8`, carrier-grade NAT `100.64.0.0/10`, IPv6 unique-local `fc00::/7`) and the cloud metadata address `169.254.169.254` are blocked; an
  optional `api.outbound.host.allowlist` (CSV) restricts requests to trusted hosts (an allow-listed host bypasses the range check).
  `uploadFile` is confined to `api.upload.base.dir` (canonicalized) and is refused entirely when that directory is unset.
- **TLS Validation On By Default**: `api.relaxed.https.validation` defaults to `false`; relax it only per trusted target, since
  relaxing it exposes credentialed requests to man-in-the-middle interception.
- **Schema Validation**: JSON Schema and OpenAPI specification validation.
- **Variable Substitution**: Dynamic `${variableName}` replacement in requests.
- **Cookie Management**: Automatic session handling across requests.

## Building the Project

To build the entire project and run its unit tests (the integration, functional, smoke, A/B and load tests are excluded), run the following command from the root directory (on Linux add `-P linux`, which selects the UI agent's native OpenCV/JavaCV libraries instead of the default `windows` profile):

```bash
mvn clean test
```

### Building Individual Agents and Services

To build the executable jar of one agent or service (skipping tests for speed), name its module, e.g. the UI agent:

```bash
mvn clean package -pl ui_test_execution_agent -am -DskipTests
```

The modules are `ui_test_execution_agent`, `api_test_execution_agent`, `requirements_review_agent`, `test_case_design_agent`, `incident_creation_agent`, `orchestrator`, `rag_sync`, `prompt_guard_service`, `embedding_service` and `document_conversion_service`; the jar is started with `java -jar <module>/target/<artifact>-<version>.jar` and its settings are read from the environment (*Configuration*). The prompt guard and embedding services download their model at `package`. In IntelliJ IDEA, each service has a run configuration in the git-ignored `.run/` folder, and the compound `All Services` starts the dashboard and every agent and service at once.

### Building the Dashboard UI

The orchestrator's dashboard is a React + TypeScript app in `orchestrator/ui` (Node.js 24 with npm 11.10+), built into the orchestrator's image by its Dockerfile. Locally: `npm --prefix orchestrator/ui ci`, then `npm --prefix orchestrator/ui run lint` (zero warnings), `run build` (type-check and bundle) and `run test` (Vitest); `run dev` serves it with a proxy of `/api` to the orchestrator at `ORCHESTRATOR_PORT`.

### Building the Operator Panel Frontend

The UI agent's operator panel is a React + TypeScript app in `ui_test_execution_agent/src/main/frontend`, built by Vite into `target/classes/panel` and packaged into the agent's jar. The Maven build of the UI module runs it through `frontend-maven-plugin`, so no local Node installation is needed: the plugin downloads the Node version pinned in the parent POM (`node.version`) into `src/main/frontend/node` (git-ignored) and then runs `npm ci`, `npm audit signatures` (verifies the registry signatures of the installed packages and fails on a verification error), `npm run build` (`tsc --noEmit`, ESLint with the React Compiler rules, the accessibility rules of `eslint-plugin-jsx-a11y-x` (a fork of `eslint-plugin-jsx-a11y` that supports ESLint 10) and a ban on `dangerouslySetInnerHTML`, then the Vite build, which fails unless the built `index.html` links `public/layers.css`, the cascade-layer order, before the stylesheets of the split chunks) and, in the `test` phase, `npm test` (Vitest; the component tests render into jsdom with Testing Library and fail on any axe-core violation, and a token test keeps the colour contrast of both themes at WCAG 2.2 AA).

- The build is skipped when `target/classes/panel/index.html` is newer than every frontend source and build file (`build-helper-maven-plugin`'s `uptodate-property`), so a backend-only change does not rebuild the bundle; `mvn clean` or any change under `src/main/frontend` rebuilds it. `npm test` still runs on every build.
- `-Dskip.installnodenpm -Dskip.npm` skips the frontend entirely, for a backend-only build; `-DskipTests` skips `npm test`.
- `src/main/frontend/.npmrc` sets `ignore-scripts=true` (no dependency lifecycle scripts run) and `min-release-age=3` (an `npm install` or `npm update` that writes the lockfile skips versions published less than three days ago). The Maven build installs the committed `package-lock.json` as pinned.
- The Cloud Build Maven step that builds the UI module (`cloudbuild-images.yaml`) runs on `amazoncorretto:27.0.1-al2023` (pinned by digest to Corretto 27.0.1.1.4) with `libatomic` installed, because the Node binaries the plugin downloads need glibc and `libatomic` and do not run on Alpine.
- The bundled third-party licences are written to `panel/licenses.md` next to the bundle.
- noVNC (`@novnc/novnc`) is a runtime dependency loaded through a dynamic `import()`, so it lands in its own chunk and the panel downloads it only when it shows a live view.
- The fonts (Atkinson Hyperlegible Next and Mono, from `@fontsource-variable`) and the icons (`lucide-react`, tree-shaken to the icons used) are bundled, so the panel loads nothing from another origin and its CSP stays `default-src 'self'`. The styles are one stylesheet per component, next to it, in CSS cascade layers; the colour tokens of both themes are in `src/styles/tokens.css`.

### Test Layers

| Layer | Tag | Where | View of the system | Derived from |
|-------|-----|-------|--------------------|--------------|
| Unit | none | each module's `src/test` | white box, external systems mocked | the code |
| Integration | `integration` | each module's `integration` test package | grey box: an agent or service in the test JVM from its real bean scope, the external systems as WireMock doubles, the model scripted (`FakeChatModel`) | the code, where the risk of a change lies in internal wiring |

The default build runs only the unit tests. Every agent shares the same result-status contract: `FAILED` is reserved for failed step verifications, while any execution error (tool exception, budget exhaustion, aborted step, a model response without a tool call) and any precondition failure (the test never got a fair run) yields `ERROR`.

### Targeted Test Runs

Every layer together takes many minutes, so while a change is implemented or fixed only the tests it affects run; everything runs only through the Build workflow or an explicit request.

- **Unit and integration tests**: `mvn test -P targeted-tests` (`-P linux,targeted-tests` on Linux; add `"-Dtest.excluded.groups=retrieval,corpus,functional,smoke,ab,load"` for the integration tests too). The profile loads the [gitflow-incremental-builder](https://github.com/gitflow-incremental-builder/gitflow-incremental-builder) extension, which compares the working tree with `HEAD` (changed and untracked files), tests the changed modules and every module that depends on them, and only compiles the modules they depend on. A change outside every module (the root `pom.xml`, `deploy/`) tests everything; changes under `.agents/`, `.claude/`, `.github/`, `.run/`, `plans/`, `calm/`, `docs/`, `scripts/`, `orchestrator/ui/` (its npm checks cover it) and root-level `*.md` files test nothing. Committed changes are not seen: name the modules instead, `mvn test -P targeted-tests -pl <modules> -am -amd`. The settings are in the profile of the root `pom.xml`, and the plain build is unchanged.
- **Tests that read other modules' files** run in addition, by hand, because the extension skips the tests of the modules it is told to add (`forceBuildModules`):

  | Change | Also run |
  |--------|----------|
  | a `*Config` class of a service, or `deploy/manifest.yaml` | `mvn test -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ManifestSettingsTest` (each service module checks its settings list `deploy/settings/<workload>.txt` and its secrets; add `-Dmanifest.settings.write=true` to rewrite the lists after a setting was added or removed) |

- **Timeouts**: every test and lifecycle method fails after JUnit's default timeout, the `test.timeout` property of the root `pom.xml` (30 s, the slowest unit or integration test taking about 15 s); `-Dtest.timeout=<n> s|m` changes it for a run. The on-request retrieval, embedding calibration and corpus checks carry their own `@Timeout` (30 to 120 minutes).

### Integration Tests

The integration tests start one agent or service in the test JVM and mock only its external boundaries (the LLM, target HTTP APIs, the screen and OS, Neo4j and the external systems, through the WireMock doubles on `WireMockDouble` and the scripted `FakeChatModel` of `agent_core`'s test-jar). They cover what a black-box test cannot control: the tool sequence the model's answers drive, the bean scope with its real configuration, retries and budgets, concurrency and the A2A transport inside one process. They are tagged `@Tag("integration")`, excluded from the default build and run in the `integration` job of the Build workflow (*Continuous Integration*), within 15 minutes:

```bash
mvn -B test -P linux -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true
```

- **Shared A2A surface** (`agent_core`): `CoreA2aIntegrationTest` starts the real `AbstractServer` over HTTP with a recording test-execution body and drives `message/send`, `message/stream`, failure propagation, the `tasks/get`, `tasks/cancel` and `tasks/resubscribe` lifecycle and the completion of a task whose domain result is `FAILED` through `A2aTestClient`; `PdfPageImagesIntegrationTest` checks that a Qwen-routed model sends the page images of an attached PDF instead of the PDF.
- **API agent** (`api_test_execution_agent`): `ApiAgentIntegrationTest` drives the real `ApiTestAgent` flow against a local WireMock target with the model scripted tool call by tool call; `ApiAgentA2aIntegrationTest` sends one `message/stream` request through the real executor and agent ([its README](api_test_execution_agent/README.md#integration-tests)).
- **UI agent** (`ui_test_execution_agent`): `UiAgentIntegrationTest` drives the real knowledge-based execution flow with the LLM agents, `KnowledgeService` (Neo4j) and the screen mocked, so it runs headless; `PanelIntegrationTest` drives the real operator panel server ([its README](ui_test_execution_agent/README.md#integration-tests)).
- **Incident creation agent**: `IncidentAgentA2aIntegrationTest` ([its README](incident_creation_agent/README.md#integration-tests)).
- **Requirements review agent**: `RequirementsReviewIntegrationTest` ([its README](requirements_review_agent/README.md#integration-tests)).
- **Test case design agent**: `TestCaseDesignIntegrationTest`, `TestCaseDesignA2aIntegrationTest` and `TestCaseDesignConcurrencyIntegrationTest` ([its README](test_case_design_agent/README.md#integration-tests)).
- **RAG sync**: `JiraSyncIntegrationTest`, `TestCaseSyncIntegrationTest`, `ConfluenceSyncIntegrationTest`, `SharePointSyncIntegrationTest` and `RagSyncCliGoldenTest` ([its README](rag_sync/README.md#integration-tests)).
- **Orchestrator**: `WebhookIntegrationTest`, `DashboardIntegrationTest`, `ExecutionAgentModeIntegrationTest`, `DataDrivenExecutionIntegrationTest` and `RoutingIntegrationTest`, with the agents as `A2aAgentDouble`s ([its README](orchestrator/README.md#integration-tests)).
- **Prompt guard and embedding services**: `PromptGuardIntegrationTest` and `EmbeddingIntegrationTest`, on fixture models ([prompt guard](prompt_guard_service/README.md#tests), [embedding](embedding_service/README.md#tests)).

### Continuous Integration

The GitHub workflows in `.github/workflows/` pin every action to a commit SHA with its version as a comment. The **Build** workflow (`build.yml`) runs by hand in a private repository, and in a public one also on every pull request, with every job but the retrieval check, which runs only by hand. A manual run shows one checkbox per group of jobs: **Compile, unit tests and the static checks** (stages 1 and 2) and **Run the integration tests** (both ticked by default), and **Run the retrieval check** (unticked). It runs in stages: a job starts only once the jobs it needs succeeded or were left unticked. The unit and the integration tests need no other job, since each builds the modules itself (a job gets no output of another), so they start right away and a compile error fails them too; failed unit tests skip the jobs that need them. A newer run of a branch cancels its running build. Build publishes no image.

| Stage | Job | Needs | What it checks |
|---|---|---|---|
| 1 | `compile` | - | `mvn -B package -P linux -DskipTests`: every module compiles and packages |
| 1 | `license` | - | `mvn -B license:check` |
| 1 | `dashboard-ui` | - | `npm ci`, `lint`, `build` and `test` of `orchestrator/ui` and `npm audit --omit=dev --audit-level=high` |
| 1 | `architecture` | - | The CALM validation (*Architecture model (CALM)*) |
| 1 | `security` | - | Semgrep Community Edition with the `p/java` ruleset; a finding fails the job |
| 1 | `unit-tests` | - | `mvn -B -T 1C verify -P linux`, the unit tests of every module, built in parallel (from the Maven cache, not from the `compile` job's output) |
| 2 | `dependency-check` | `compile` | OWASP `dependency-check-maven` over the Maven dependencies and the npm lock files of the dashboard and the UI agent's panel, failing at a CVSS score of 7. It reads the NVD API key from the repository secret `NVD_API_KEY` and caches the vulnerability database; the false positives are suppressed in `dependency-check-suppressions.xml`, each with its reason; the report is uploaded as an artifact; a run without the key (a pull request from a fork) ends with a notice instead of scanning |
| 1 | `integration` | - | Only when **Run the integration tests** is ticked: the integration tests (*Integration Tests*) |
| 3 | `retrieval` | `unit-tests` | Only when **Run the retrieval check** is ticked: builds the RAG sync and embedding images and runs the retrieval check (`RetrievalCheckTest` of `agent_core`, tagged `retrieval`), which syncs the test corpus into a real Qdrant with those images (two runs) and checks that the runs agree, find the expected documents and keep the stored reference results, then uploads `agent_core/target/retrieval-check/` |

`cla.yml` checks the contributor licence agreement of pull requests.

## Configuration

### Core Configuration

The following configuration properties are shared across agents (defined in `AgentConfig`, which reads the settings of each shared concern into a record of `org.quaia.core.config`: model providers, prompt guard, Qdrant, embedding service, Jira, Confluence, Atlassian MCP, test management, SharePoint, document retrieval, RAG sync, budgets and telemetry; a setting only one agent reads is in that agent's configuration). Every setting has its default in a properties file, never in code: the shared ones in `agent_core`'s `agent-core.properties` (and, for the agents that use the knowledge graph, `knowledge_graph_core`'s `knowledge-graph-core.properties`), the module's own ones in its `config.properties`, which also overrides any shared default. A setting resolves to its environment variable, else the module's file, else the shared file, a blank value falling through to the next source (the settings that keep a blank value say so); a setting that no file defines stops the start with an error naming its property and variable. A flag is on for `true`, `1` or `t` in any case and off for every other value; a list is comma-separated, its items trimmed and blank ones dropped; a number set blank stops the start like an unparsable one; an enum value is matched in any case, and one that names no constant stops the start naming the variable and the allowed values.

| Property                | Environment Variable    | Default                   | Description                                         |
|-------------------------|-------------------------|---------------------------|-----------------------------------------------------|
| `port`                  | `PORT`                  | `8005`                    | Server port; a blank or non-positive value stops the start |
| `host`                  | `AGENT_HOST`            | (required)                | Server host                                         |
| `agent.version`         | `AGENT_VERSION`         | (required)                | Version advertised in the A2A agent card (`MAJOR.MINOR.PATCH`) |
| `agent.auth.token`      | `AGENT_AUTH_TOKEN`      | (empty ⇒ auth disabled)   | Shared secret required as `Bearer` token on the main endpoint |
| `agent.tls.cert`, `agent.tls.key` | `AGENT_TLS_CERT`, `AGENT_TLS_KEY` | (empty ⇒ plain HTTP) | PEM certificate and PKCS#8 private key the main endpoint serves TLS 1.3 with, both or neither; the agent refuses to start with only one, an unreadable or mismatched pair, an expired certificate or an RSA key under 3072 bits |
| `external.url`          | `EXTERNAL_URL`          | `{AGENT_BASE_URL}:{EXTERNAL_PORT}` | External URL for A2A card; when unset, the agent's base URL joined with its external port |
| `external.port`         | `EXTERNAL_PORT`         | `{port}`                  | Port the agent is reachable on from outside, used in the default of `EXTERNAL_URL` |
| `vector.db.url`         | `VECTOR_DB_URL`         | `bolt://localhost:7687`   | Bolt URL of the knowledge graph (`knowledge-graph-core.properties`, like every Neo4j and knowledge embedding setting); read only by the agents that read the knowledge graph |
| `vector.db.key`         | `VECTOR_DB_KEY`         |                           | Password of the knowledge graph; read only by the agents that read the knowledge graph |
| `gemini.thinking.level` | `GEMINI_THINKING_LEVEL` | `MINIMAL`                 | Gemini thinking configuration level                 |
| `model.max.retries`     | `MAX_RETRIES`           | `10`                      | Maximum model API retries; also the retries of a failing tool in the tool retry policy (`getToolRetryPolicy()`, no delay and no time limit) |
| `model.request.timeout.seconds` | `MODEL_REQUEST_TIMEOUT_SECONDS` | `300` | Longest a model call may take to connect and to answer before it fails and is retried; applies to the Gemini API, the Anthropic API and every OpenAI-compatible route (`openai:`, `groq:`, `qwen:`, `hcompany:`), while Vertex AI models keep their client's own deadline |
| `qwen.thinking.presence.penalty` | `QWEN_THINKING_PRESENCE_PENALTY` | `0.5`    | Presence penalty of a `qwen:` model asked through per-agent model settings with thinking on |
| `qwen.non.thinking.presence.penalty` | `QWEN_NON_THINKING_PRESENCE_PENALTY` | `0.0` | Presence penalty of a `qwen:` model asked through per-agent model settings with thinking off |
| `google.api.token`      | `GOOGLE_API_KEY`        | (empty)                   | API key of the Gemini API; only a Gemini model on the Gemini API needs it, which then fails to build without it |
| `google.project`        | `GOOGLE_PROJECT`        | (empty)                   | Google Cloud project; only a model on Vertex AI needs it, which then fails to build without it |
| `google.location`       | `GOOGLE_LOCATION`       | (empty)                   | Google Cloud region; only a model on Vertex AI needs it, which then fails to build without it |
| `groq.api.key`          | `GROQ_API_KEY`          | (empty)                   | API key of Groq; only a Groq model needs it, which then fails to build without it |
| `groq.endpoint`         | `GROQ_ENDPOINT`         | (empty)                   | Endpoint of Groq; only a Groq model needs it, which then fails to build without it |
| `prompt.injection.check.enabled` | `PROMPT_INJECTION_CHECK_ENABLED` | `false` | Screens every model request with the prompt-guard service before it is sent (`true`, `1` or `t` turn it on): the tool results after the last model answer, or the user text; a flagged text or a failed check ends the whole task with the guard's reason, also when a sub-agent's model saw it (except a focused review of the requirements review agent, which fails only its focus area unless every focus area fails; an operator-panel action is answered with `400` and the reason instead, and in the UI agent's supervised mode the operator sees the reason as the step's error and decides whether to go on) |
| `prompt.injection.min.score` | `PROMPT_INJECTION_MIN_SCORE` | `0.8`          | Score from which the prompt-guard service flags a text |
| `prompt.guard.service.url` | `PROMPT_GUARD_SERVICE_URL` | (empty)              | Base URL of the prompt-guard service (`POST {url}/check`); required when the check is on, otherwise every model request fails |
| `internal.service.api.key` | `INTERNAL_SERVICE_API_KEY` | (empty)              | Secret sent as `X-API-Key` to the prompt-guard service and the embedding service when set, and to the orchestrator's delegation endpoint with every delegated request, which fails without it; the local RAG sync service requires it as `X-API-Key` on every sync route and answers 503 while it is unset |
| `test.data.folder`      | `TEST_DATA_FOLDER`      | `test-data`               | The only folder the test context data tools may read files from; relative paths resolve against the agent's working directory |
| `sensitive.data.key.pattern` | `SENSITIVE_DATA_KEY_PATTERN` | `(?i).*(password\|passwd\|pwd\|pin\|token\|secret\|api[_-]?key\|credential).*` | Regex matched against test data keys; matching values are masked (see *Secret Masking*) |
| `agent.token.budget` | `AGENT_TOKEN_BUDGET` | `1000000` | Tokens one task may use, its sub-agents' included; a token beyond it fails the task |
| `agent.max.concurrent.tasks` | `AGENT_MAX_CONCURRENT_TASKS` | `1` | Tasks a requirements review, test case design or incident creation agent runs at the same time, at least 1 (a lower value fails the start); a further task waits for a free slot. Each task keeps its own budget account and streams only its own log lines and the instance's lines that belong to no task. The execution agents always run one task, and the orchestrator still sends one task per instance |
| `agent.execution.time.budget.seconds` | `AGENT_EXECUTION_TIME_BUDGET_SECONDS` | `3000` | Seconds one task may run from its start; a model request or a tool call after it fails the task. The UI agent has no time limit while an operator can intervene (supervised mode) |
| `agent.request.limit.per.task` | `AGENT_REQUEST_LIMIT_PER_TASK` | (unset ⇒ no limit) | Model requests one task may make, its sub-agents' included; a request beyond it fails the task |
| `agent.tool.calls.limit.per.task` | `AGENT_TOOL_CALLS_LIMIT_PER_TASK` | (unset ⇒ no limit) | Tool calls the models of one task may ask for, the calls of the result tools that end a run left out; a call beyond it fails the task. A QuAIA agent (`AgentTaskExecutor`) reports its activity with a tool call that may come with every other one, so its tasks may make twice this number |
| `model.pricing` | `MODEL_PRICING` | the table of `agent-core.properties` (`gemini-4-carbon`, `gemini-4-argon`, `gemini-4-neon`, `gemini-4-hydrogen`, `gemini-3.8-flash`, `claude-fable-5-2`, `claude-opus-5-5`, `claude-sonnet-5-5`, `claude-haiku-5-5`), for every agent and service | Indicative USD prices per 1,000,000 tokens by bare model id, as JSON: `{"claude-haiku-5-5": {"input": 0.10, "output": 0.50, "cacheRead": 0.01, "cacheWrite": 0.125}}`; the cache rates default to the input rate, a model is looked up as named and then without its provider prefix, and an unpriced model has no cost |
| `metrics.meter.name` | `METRICS_METER_NAME` | `quaia.gen_ai` | Name of the meter the metrics of every agent and service are recorded with |
| `otel.service.name` | `OTEL_SERVICE_NAME` | the module's name (e.g. `incident-creation-agent`), in its `config.properties` | Service name the metrics are exported under |
| `prompt.overrides.dir` | `PROMPT_OVERRIDES_DIR` | (unset ⇒ bundled prompts only) | Directory whose `<agent path>/<version>/<file name>` files replace the bundled prompts of every agent, included ones too; a missing directory, an override resolving outside it or one whose `{{name}}` placeholders differ from the bundled prompt's fails the prompt's loading |
| `TZ`                    | `TZ`                    | `Europe/Vienna`           | Container timezone                                  |

The QuAIA agents (the incident creation, requirements review and test case design agents), the orchestrator and the RAG sync read the following shared settings under the variable names of the QuAIA services; the other agents ignore them:

| Property | Environment Variable | Default | Description |
|----------|----------------------|---------|-------------|
| `agent.base.url` | `AGENT_BASE_URL` | `http://localhost` | Scheme and host the agent card advertises, joined with `EXTERNAL_PORT` unless `EXTERNAL_URL` is set |
| `model.name` | `MODEL_NAME` | `anthropic:claude-haiku-5-5` | Model of the agent and its sub-agents, with its provider prefix (`anthropic:`, `google-gla:`, `google-vertex:`, `openai:`, `groq:`, `qwen:`, `hcompany:`); behind `anthropic:` only Claude 5 models; the agent card names it |
| `qwen.context.window` | `QWEN_CONTEXT_WINDOW` | (unset) | Context window of the self-hosted Qwen endpoint; a positive integer, anything else stops the agent at start-up |
| `qdrant.url` | `QDRANT_URL` | `http://localhost:6333` | Qdrant REST endpoint, port included |
| `qdrant.api.key` | `QDRANT_API_KEY` | (empty) | Qdrant API key |
| `qdrant.timeout.seconds` | `QDRANT_TIMEOUT_SECONDS` | `30` | Timeout of a Qdrant request |
| `qdrant.tickets.collection.name` | `QDRANT_TICKETS_COLLECTION_NAME` | `jira_issues` | Collection of the Jira issues |
| `qdrant.metadata.collection.name` | `QDRANT_METADATA_COLLECTION_NAME` | `rag_metadata` | Collection of the RAG metadata, the embedding model identity included |
| `qdrant.confluence.collection.name` | `QDRANT_CONFLUENCE_COLLECTION_NAME` | `confluence_documents` | Collection of the Confluence pages and attachments |
| `qdrant.sharepoint.collection.name` | `QDRANT_SHAREPOINT_COLLECTION_NAME` | `sharepoint_documents` | Collection of the SharePoint files |
| `qdrant.test.cases.collection.name` | `QDRANT_TEST_CASES_COLLECTION_NAME` | `test_cases` | Collection of the saved test cases, which the test case design searches for duplicates |
| `qdrant.upsert.batch.size` | `QDRANT_UPSERT_BATCH_SIZE` | `64` | Most points one upsert request to Qdrant carries |
| `test.case.index.statuses` | `TEST_CASE_INDEX_STATUSES` | (empty ⇒ every status) | Comma-separated statuses of the test cases the RAG sync indexes; read only by the RAG sync (`RagSyncConfig`) |
| `test.case.duplicate.min.score` | `TEST_CASE_DUPLICATE_MIN_SCORE` | `0.85` | Lowest similarity at which a saved test case is a duplicate candidate of a designed one; read only by the test case design agent, defaulted in its `config.properties` |
| `test.case.duplicate.max.candidates` | `TEST_CASE_DUPLICATE_MAX_CANDIDATES` | `5` | Most duplicate candidates of one designed test case; read only by the test case design agent, defaulted in its `config.properties` |
| `orchestrator.url` | `ORCHESTRATOR_URL` | `http://localhost:8000` | Base URL of the orchestrator; its `/a2a` endpoint takes the requests an agent delegates to another agent, and the orchestrator's own delegation card advertises it, so it is set on the orchestrator too wherever the agents reach it at another address |
| `rag.sync.job.task.timeout.seconds` | `RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS` | `3600` | Longest run of the RAG sync job |
| `rag.sync.lock.ttl.seconds` | `RAG_SYNC_LOCK_TTL_SECONDS` | job timeout + `300` | Lifetime of a sync scope's lock, so that a crashed run frees its scope |
| `rag.sync.start.allowance.seconds` | `RAG_SYNC_START_ALLOWANCE_SECONDS` | `300` | How long a started but unconfirmed sync run keeps its scope's lock before another request may take it |
| `confluence.retrieval.enabled` | `CONFLUENCE_RETRIEVAL_ENABLED` | `false` | Whether a review retrieves reference documentation from the Confluence collection (`true`, `1` or `t`) |
| `sharepoint.retrieval.enabled` | `SHAREPOINT_RETRIEVAL_ENABLED` | `false` | Whether a review retrieves reference documentation from the SharePoint collection (`true`, `1` or `t`) |
| `rag.max.results` | `RAG_MAX_RESULTS` | `5` | Most results one vector search returns; for reference documentation, the most documents of one retrieval across its sources |
| `rag.min.similarity.score` | `RAG_MIN_SIMILARITY_SCORE` | `0.64` | Lowest similarity a reference documentation hit may have |
| `rag.max.retrieved.pages.per.document` | `RAG_MAX_RETRIEVED_PAGES_PER_DOCUMENT` | `5` | Most parts of one reference document a retrieval returns: pages of a file, or passages of a Confluence page |
| `confluence.url`, `confluence.username`, `confluence.api.token` | `CONFLUENCE_URL`, `CONFLUENCE_USERNAME`, `CONFLUENCE_API_TOKEN` | (empty) | Confluence REST API and its credentials, which the RAG sync reads the spaces with |
| `rag.confluence.list.page.size` | `RAG_CONFLUENCE_LIST_PAGE_SIZE` | `50` | Page size of the Confluence listing calls |
| `rag.confluence.max.retries` | `RAG_CONFLUENCE_MAX_RETRIES` | `5` | How often a Confluence call that failed with a retryable status is repeated |
| `rag.confluence.timeout.seconds` | `RAG_CONFLUENCE_TIMEOUT_SECONDS` | `30` | Timeout of a Confluence request, in (fractional) seconds |
| `sharepoint.tenant.id`, `sharepoint.client.id`, `sharepoint.client.secret` | `SHAREPOINT_TENANT_ID`, `SHAREPOINT_CLIENT_ID`, `SHAREPOINT_CLIENT_SECRET` | (empty) | The Entra ID app whose app-only token (client credentials) the RAG sync reads the drives with through Microsoft Graph |
| `sharepoint.authority.url` | `SHAREPOINT_AUTHORITY_URL` | `https://login.microsoftonline.com` | Authority that issues the Graph tokens; a blank value is kept and fails the first Graph call |
| `sharepoint.graph.base.url` | `SHAREPOINT_GRAPH_BASE_URL` | `https://graph.microsoft.com/v1.0` | Base URL of the Graph calls; a delta link on another origin is never requested with the token; a blank value is kept and fails the first Graph call |
| `jira.bug.issue.type` | `JIRA_BUG_ISSUE_TYPE` | `Bug` | Jira issue type of an incident; read only by the incident creation agent, defaulted in its `config.properties` |
| `embedding.service.url` | `EMBEDDING_SERVICE_URL` | (empty) | Base URL of the embedding service |
| `embedding.service.timeout.seconds` | `EMBEDDING_SERVICE_TIMEOUT_SECONDS` | `120` | Timeout of an embedding request, in (fractional) seconds |
| `embedding.service.max.retries` | `EMBEDDING_SERVICE_MAX_RETRIES` | `6` | Attempts of an embedding request |
| `embedding.service.retry.backoff.cap.seconds` | `EMBEDDING_SERVICE_RETRY_BACKOFF_CAP_SECONDS` | `32` | Longest wait between two embedding attempts |
| `embedding.max.batch.size` | `EMBEDDING_MAX_BATCH_SIZE` | `32` | Most texts per embedding request |
| `document.conversion.service.url` | `DOCUMENT_CONVERSION_SERVICE_URL` | (empty) | Base URL of the document conversion service; unset, the agents leave the office attachments out, a model without PDF input gets no PDF, and the RAG sync skips the workbooks and the office formats without a text-only reader (every `ERROR`-logged) |
| `document.conversion.service.timeout.seconds` | `DOCUMENT_CONVERSION_SERVICE_TIMEOUT_SECONDS` | `300` | Timeout of a conversion request, in (fractional) seconds; longer than the service's own worst case (`CONVERSION_TIMEOUT_SECONDS` for a free slot and again for the conversion), so that its answer, also a failed conversion's `422`, arrives |
| `document.conversion.service.max.retries` | `DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES` | `3` | Repetitions of a conversion request the service answered with 429 or 503 |
| `document.conversion.max.sheets` | `DOCUMENT_CONVERSION_MAX_SHEETS` | `50` | Most worksheets of an attached workbook the agents have converted; the Markdown ends with the workbook's sheet count |
| `atlassian.mcp.server.url` | `ATLASSIAN_MCP_SERVER_URL` | `http://localhost:9000/mcp` | Atlassian MCP server (streamable HTTP); every request carries the basic auth of `JIRA_USERNAME` and `JIRA_API_TOKEN`, and none when either is unset, which the server refuses unless it runs with `ALLOW_GLOBAL_CRED_FALLBACK` |
| `mcp.server.timeout.seconds` | `MCP_SERVER_TIMEOUT_SECONDS` | `120` | Timeout of an MCP request, the session's initialization included; it outlasts the deployed MCP server's cold start of about 70 s, since the server scales to zero |
| `mcp.session.lifecycle.timeout.seconds` | `MCP_SESSION_LIFECYCLE_TIMEOUT_SECONDS` | `150` | Timeout of opening and closing an MCP session; longer than `mcp.server.timeout.seconds`, which bounds the initialization inside it |
| `test.management.system` | `TEST_MANAGEMENT_SYSTEM` | `zephyr` | `zephyr` or `xray` in any case; anything else stops the agent at start-up |
| `zephyr.base.url`, `zephyr.api.token` | `ZEPHYR_BASE_URL`, `ZEPHYR_API_TOKEN` | (empty) | Zephyr Scale API and its token |
| `xray.base.url`, `xray.client.id`, `xray.client.secret` | `XRAY_BASE_URL`, `XRAY_CLIENT_ID`, `XRAY_CLIENT_SECRET` | (empty) | Xray API and its client credentials |
| `xray.preconditions.field.id` | `XRAY_PRECONDITIONS_FIELD_ID` | `Pre-conditions` | Jira field (its ID or name) of an Xray test that holds its preconditions, read when the test cases of a project are listed and written when a test case is saved, as rich text when the field is a text area; an empty value is kept and then no preconditions are written |
| `jira.url`, `jira.username`, `jira.api.token` | `JIRA_URL`, `JIRA_USERNAME`, `JIRA_API_TOKEN` | (empty) | Jira REST API and its credentials, which also authenticate the requests to the Atlassian MCP server; the Jira REST credentials are sent only to the origin (scheme, host and port) of `JIRA_URL`, so an attachment whose content URL is elsewhere is skipped and a redirect away from it is followed without them |
| `jira.attachment.skip.postfix` | `JIRA_ATTACHMENT_SKIP_POSTFIX` | `_SKIP` | An issue attachment whose file name without its extension ends with it, in any case, is not given to the model; set it empty to give every attachment |
| `jira.attachment.max.bytes` | `JIRA_ATTACHMENT_MAX_BYTES` | `104857600` | Size limit of an issue attachment given to the model, checked against the listed size before the download and against the downloaded content |
| `jira.attachment.download.timeout.seconds` | `JIRA_ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS` | `60` | Longest wait for the answer to an attachment download and for each part of its content; a large download that keeps arriving is never cut off |
| `jira.additional.field.ids` | `JIRA_ADDITIONAL_FIELD_IDS` | (empty) | Comma-separated IDs of the Jira custom fields an agent fetches with the issue and treats as part of its content (e.g. `customfield_10101,customfield_10202`); entries are trimmed, blank and repeated ones dropped, and an entry that is not `customfield_` followed by digits stops the agent at start-up. The instruction that names them is the prompt `common/additional_fields/v1.0.0/additional_fields_instruction.md`, which `PROMPT_OVERRIDES_DIR` can override; with no IDs the agent gets no instruction. The requirements review also reads their values over the Jira REST API (`expand=names`), each after its display name, for every focused review |

The logging of every agent and service is configured by `logback-structured.xml` of `agent_core`, which writes one JSON object per line with `timestamp` (UTC, microseconds, `+00:00`), `level` and `severity` (`DEBUG`, `INFO`, `WARNING`, `ERROR`), `message`, `logger`, `module`, `line`, `agentName`, `taskId`, `agentId` (null when unset), `exception` when there is one and any other MDC entry under `custom`, and reads these variables:

| Environment Variable | Default | Description |
|----------------------|---------|-------------|
| `LOG_LEVEL` | `INFO` | Level of the agent's own loggers (`org.quaia`): `DEBUG`, `INFO`, `WARNING` (or `WARN`), `ERROR`, `CRITICAL` in any case; an unknown name is reported by logback and gives `INFO`. Third-party libraries log at `WARN` |
| `LOG_TO_FILE` | on | Also writes to `<LOG_DIR>/<service>.log`, rotated at 10 MB with 5 backups (`true`, `1` or `t` in any case turn it on, any other value off) |
| `LOG_DIR` | `logs` | Directory of the log file |
| `GOOGLE_CLOUD_LOGGING_ENABLED` | off | Logs to stdout only, which Cloud Logging reads by its `severity` (`true`, `1` or `t` turn it on) |

There is no single global model provider/name; each specialized sub-agent has its own `<agent>.model.name` / `<agent>.model.provider`
properties (e.g. `precondition.agent.model.name`), documented per module below.

### Agent-Specific Configuration

Each agent has its own configuration file template with agent-specific settings:

| Agent                    | Configuration Template                               | Purpose                                                                                 |
|--------------------------|------------------------------------------------------|-----------------------------------------------------------------------------------------|
| UI Test Execution Agent  | `ui_test_execution_agent/config.properties.example`  | UI-specific settings (operator panel, element locator, video recording, vision agents) |
| API Test Execution Agent | `api_test_execution_agent/config.properties.example` | API-specific settings (HTTP client, proxy, timeouts, schema validation, authentication) |
| Incident Creation Agent | `incident_creation_agent/src/main/resources/config.properties` | Model and thinking level, duplicate threshold, priorities, terminal statuses, prompt versions ([its README](incident_creation_agent/README.md#configuration)) |
| Requirements Review Agent | `requirements_review_agent/src/main/resources/config.properties` | Model and thinking level, focus area count, prompt versions ([its README](requirements_review_agent/README.md#configuration)) |
| Test Case Design Agent | `test_case_design_agent/src/main/resources/config.properties` | Model and thinking levels, iteration limit, fix severity, token budget, prompt versions ([its README](test_case_design_agent/README.md#configuration)) |

### Local Dependencies

The local runs need Docker and two third-party services, started on `127.0.0.1` only:

* **Atlassian MCP server** (`ATLASSIAN_MCP_SERVER_URL=http://localhost:9000/mcp`): `scripts/start_mcp_server.bat` runs `ghcr.io/sooperset/mcp-atlassian` detached as the container `atlassian-mcp-server` (replacing a running one; `docker logs -f atlassian-mcp-server` shows its output, `docker stop atlassian-mcp-server` stops and removes it) with the deployed image tag (`ATLASSIAN_MCP_IMAGE_TAG` overrides it) on the streamable HTTP transport, which serves `/mcp` only, so an MCP client configured for `/sse` does not connect. It reads the git-ignored `scripts/.env.mcp` with `JIRA_URL`, `JIRA_USERNAME` and `JIRA_API_TOKEN`, optionally `CONFLUENCE_URL`, `CONFLUENCE_USERNAME` and `CONFLUENCE_API_TOKEN`, `TOOLSETS`, and `ALLOW_GLOBAL_CRED_FALLBACK=true` for clients that send no credentials of their own.
* **Qdrant** (`QDRANT_URL=http://localhost:6333`, no API key): `scripts/start_qdrant.bat` starts or creates the `qdrant` container with the deployed image tag (`QDRANT_IMAGE_TAG` overrides it) and its data in the `qdrant_data` volume, and waits until it is ready.

The deployed data stores answer only inside the VPC `agent-network`, never from the internet; a local run uses them only through Google Cloud's Identity-Aware Proxy (IAP), authorised through IAM:

* **Neo4j** (firewall rule `allow-neo4j`: the VPC and IAP's range `35.235.240.0/20` only): open a tunnel with `gcloud compute start-iap-tunnel neo4j-knowledge-vm-reliable 7687 --local-host-port=localhost:7687 --zone=us-east1-c` (it needs `roles/iap.tunnelResourceAccessor`) and set `VECTOR_DB_URL=bolt://localhost:7687`; the same command with port `7474` opens the HTTP Browser.
* **Qdrant** (Cloud Run ingress `internal`): no tunnel reaches a Cloud Run service, so a local run uses the local Qdrant above; to inspect the deployed collections, open an SSH session to a VM of the VPC (`gcloud compute ssh ui-test-execution-agent-vm --zone=us-east1-c --tunnel-through-iap`) and call the service's URL from there with its `api-key` header.

### Atlassian MCP Sessions

The incident creation and requirements review agents call the Jira tools of the Atlassian MCP server through `AtlassianMcpTools` of `agent_core`; what the code of an agent reads or writes itself goes through the REST clients of `agent_core` (*MCP tools* in `AGENTS.md`):

* **One session per task**: the task opens its own session to `ATLASSIAN_MCP_SERVER_URL` on its first tool use, authenticated with the basic auth of `JIRA_USERNAME` and `JIRA_API_TOKEN`, and closes it at its end, so a session that went stale between tasks never breaks the next one. Opening and closing a session may take `MCP_SESSION_LIFECYCLE_TIMEOUT_SECONDS`; when no session can be opened, the run ends, because neither the model nor a retry can repair it.
* **Allowlist**: each agent passes the names of the tools it uses, and the tool discovery is filtered down to them, so no agent gets a Jira or Confluence tool it was not built for (the tables in the agents' READMEs list them). No code reads or changes the arguments or results of a particular tool; what a tool must do is in the agent's prompt. An agent with an empty allowlist opens no session.
* **Broken sessions**: a failure that a fresh session can plausibly repair (a broken transport, or a timeout the server reports) makes the tool discovery or the tool call run once more on a fresh session, but only when repeating it cannot duplicate a change on the server: the server annotates the tool as read-only or idempotent. Any other tool (e.g. `jira_create_issue`, or a tool the server does not annotate) is never repeated; the model is told instead that the server may already have applied it. A failure that a fresh session cannot repair is not repeated: one the model can react to (malformed arguments, the server's error for a bad argument or an unknown issue key) goes back to the model, and any other ends the run.
* **Model retries**: the model may call a failed Jira or Confluence tool once more, not with the whole retry budget of the agent's own tools.

### Migrating a Vector Collection

Every service checks an existing Qdrant collection once, at its first use, against the embedding model: it must have one named dense vector `dense` of the model's dimension with cosine distance and no sparse vector, and the model recorded for it in the metadata collection (`QDRANT_METADATA_COLLECTION_NAME`) must be the one the embedding service uses now (a collection without a recorded model is claimed for the current one). A mismatch, e.g. a collection of an older release or one written by another embedding model, fails every search and write of that collection with an error that names the collection and every problem. To migrate:

1. Delete the collection named in the error: `curl -X DELETE "$QDRANT_URL/collections/<name>"`. The next sync creates it again with the active model's vector and records that model.
2. For a SharePoint drive, also delete its sync records, because its sync resumes from the stored delta link and skips unchanged files: `curl -X POST "$QDRANT_URL/collections/<metadata collection>/points/delete" -H "Content-Type: application/json" -d '{"filter": {"must": [{"key": "kind", "match": {"any": ["sync-state", "sync-fingerprint"]}}, {"key": "scope", "match": {"value": "sharepoint:<drive id>"}}]}}'`.
3. Resync each source through the orchestrator (with its `X-API-Key`): `/update-jira-db` per project (`projectKey`) for the Jira issues, `/update-test-case-db` per project for the test cases (always a full resync), `/update-confluence-db` per space (`spaceKey`) for the Confluence documents and `/update-sharepoint-db` per drive (`driveId`) for the SharePoint files. A Jira or Confluence sync that finds none of its scope's points in the collection resets the scope's sync state itself and ingests everything again.

### Telemetry (OpenTelemetry)

Every agent records the GenAI client metrics of the OpenTelemetry semantic conventions, so a collector can aggregate them together with those of any other service:

| Instrument                        | Type      | Unit       | Recorded per                                                                                         |
|-----------------------------------|-----------|------------|------------------------------------------------------------------------------------------------------|
| `gen_ai.client.token.usage`       | histogram | `{token}`  | finished task, operation, model and `gen_ai.token.type` (`input`, `output`, `cache_read`, `cache_creation`) |
| `gen_ai.client.operation.duration`| histogram | `s`        | model call                                                                                           |

The token usage is recorded once a task is over, also a failed one, with the attributes `gen_ai.operation.name` (`invoke_agent`), `gen_ai.agent.name` (the agent card's name), `quaia.operation` (the action of the main agent or sub-agent, e.g. `create_incident`, `review_requirements (lead)` or `execute_test_step`), `gen_ai.provider.name` (`gcp.gen_ai`, `gcp.vertex_ai`, `openai`, `anthropic`, `groq`, and the self-hosted `hcompany` / `qwen`) and `gen_ai.request.model`. `input` counts every input token, the cached ones included, and `cache_read` and `cache_creation` are the parts of it read from and written to the provider's cache; every type gets a data point, zero included. A failure of the metrics is logged and never changes the task's outcome. The call duration carries `gen_ai.operation.name` (the sub-agent operation), `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model` and, for a provider addressed through a configured URL, `server.address`. The task id is deliberately *not* an attribute: it is unbounded and would explode the metric cardinality; a single run is correlated through the logs and the usage artifact instead. The meter is named by `metrics.meter.name` (`quaia.gen_ai` for the QuAIA agents).

Configuration is the standard OpenTelemetry one, through environment variables only:

| Environment Variable           | Default                     | Description                                                            |
|--------------------------------|-----------------------------|------------------------------------------------------------------------|
| `OTEL_METRICS_EXPORTER`        | `otlp` with an endpoint, else `none` | `otlp` exports, `none` keeps the instruments in memory        |
| `OTEL_EXPORTER_OTLP_ENDPOINT`  | (empty)                     | The complete URL the metrics are posted to, e.g. `http://collector:4318/v1/metrics`, used as given as the QuAIA services use it (`OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` overrides it); setting it turns the metrics export on |
| `OTEL_EXPORTER_OTLP_PROTOCOL`  | `http/protobuf`             | OTLP transport                                                         |
| `OTEL_SERVICE_NAME`            | `otel.service.name` (the module's name, e.g. `ui-test-execution-agent`) | Service name the metrics are attributed to |
| `OTEL_METRIC_EXPORT_INTERVAL`  | `60000`                     | Export interval in milliseconds                                        |

Traces and logs are never exported, and the metrics only once an endpoint is set, so an agent that is not told where to send its telemetry costs nothing and emits nothing. **This repository provisions no collector**; the deployment scripts only pass the variables through (`vm_startup_script.sh` and `deploy_vm.sh` for the UI agent's VM, the Cloud Run `--set-env-vars` for the API agent, and `build_and_run_docker.bat` from the calling shell locally).

### Setup

1. Copy the appropriate `config.properties.example` to `src/main/resources/config.properties`:
   ```bash
   # For UI Agent
   cp ui_test_execution_agent/config.properties.example ui_test_execution_agent/src/main/resources/config.properties
   
   # For API Agent
   cp api_test_execution_agent/config.properties.example api_test_execution_agent/src/main/resources/config.properties
   ```

2. Update the configuration values with your API keys, endpoints, and desired settings.

3. Properties can be overridden using environment variables in deployment environments.

### Self-Hosted Models Served by Cloud Run

Two providers serve models the project hosts itself, each with its own endpoint:

| Provider   | Endpoint property   | Serves                                                                                       |
|------------|---------------------|-----------------------------------------------------------------------------------------------|
| `hcompany` | `hcompany.endpoint` | Holo3.1, supported for grounding and for any sub-agent — see `ui_test_execution_agent/deployment/holo` |
| `qwen`     | `qwen.endpoint`     | A Qwen model on any OpenAI-compatible server such as vLLM, supported for any sub-agent     |

Either provider can serve any sub-agent, chosen per agent through its `*.model.provider`. The shipped configuration runs all of them on `anthropic` with `claude-haiku-5-5`; moving one to Holo3.1 means setting its `*.model.provider` to `hcompany` and its `*.model.name` to `Hcompany/Holo-3.1-35B-A3B-NVFP4` (for the grounding agent also `element.locator.grounding.output.format=CENTER_AND_SIZE`), moving one to Qwen setting them to `qwen` and the name of the served model, and the providers can be mixed freely.

`config.properties` ships only placeholders for both endpoints: set the service URLs through the `HCOMPANY_ENDPOINT` and `QWEN_ENDPOINT` environment variables. In a deployment every model provider's endpoint (`ANTHROPIC_ENDPOINT`, `GROQ_ENDPOINT`, `HCOMPANY_ENDPOINT`, `OPENAI_ENDPOINT`, `QWEN_ENDPOINT`) is an optional secret like its key, never a setting: store it in the secret store and enable it in the environment's `secrets` (*Cloud Deployment*).

When either endpoint points at a `*.run.app` host, the agent ignores the matching API key property and authenticates with a Google
identity token minted from the application default credentials and refreshed once it expires, because Cloud Run authorizes through IAM. Grant `roles/run.invoker`
on the service to a dedicated service account and make the credentials resolve to it once:

```bash
gcloud auth application-default login --impersonate-service-account=<invoker service account>
```

Alternatively, point `GOOGLE_APPLICATION_CREDENTIALS` at that service account's key file. Any other endpoint keeps using its
configured API key unchanged.

A plain `http://` endpoint of any OpenAI-compatible provider (`openai`, `groq`, `hcompany`, `qwen`), such as a vLLM server on a VM or behind a tunnel, is called over HTTP/1.1: the JDK HTTP client would otherwise try an `h2c` upgrade, and uvicorn-based servers like vLLM then drop the request body and answer `400` with `body: Field required`. `https://` endpoints keep negotiating HTTP/2 through TLS. The manual comparison suites build their clients the same way (`OpenAiCompatibleHttpClients` in `agent_core`).

How the two providers are asked depends on the job rather than on the provider:

| Request                     | Thinking                              | Temperature                  | Tool choice |
|-----------------------------|---------------------------------------|------------------------------|-------------|
| Grounding, either provider  | off                                   | `model.temperature`          | none |
| Sub-agent on `qwen`         | `qwen.agent.thinking.enabled`         | `model.temperature`          | `required` |
| Sub-agent on `hcompany`     | `hcompany.agent.thinking.enabled`     | `hcompany.agent.temperature` | none |

* **Grounding keeps thinking off, always.** The answer is schema-constrained, and with thinking on the chat template opens a
  think block the constrained answer never leaves: the whole valid answer arrives as reasoning and the content is empty.
* **A Holo sub-agent needs thinking on.** It is the only thing that makes its tool-calling loop finish. Measured over two
  baselines at three samples each, the loop reached the final-result tool 6/6 with
  thinking on and 0/6 with it off - the model instead announcing in prose that the work was done, which ends the loop with no
  typed result. A forced tool choice did not recover it, nor did a prompt forbidding prose.
* **A Holo sub-agent runs off the global temperature.** The same loop measured 3263 ms at 0.8 against 6694 ms at 0.0: greedy
  decoding makes this model reason longer and more repetitively for no gain in accuracy, and its own `generation_config.json`
  samples at 1.0. Grounding is unaffected and keeps `model.temperature`, which is what its benchmark was measured at.
* **The H Company service ignores the tool choice.** Asked with `tool_choice=required` that deployment answers with prose in the content, an empty tool call array and a finish reason of `tool_calls`, and naming the tool outright behaves the same way.

Element IDs shown to a model are short aliases (`E1`, `E2`, ...) rather than UUIDs, because an ID travels to the model as text and comes back as a tool argument - a 36-character UUID has to be reproduced character by character, and self-hosted models get one wrong often enough to break the database lookup and the step with it. DB search and creation tools return these aliases, and the alias registry resolves them back to persistent UUIDs both during screen location and when processing the agent's final result.

## Cloud Deployment

Every QuAIA workload is deployed from one provider-neutral configuration, `deploy/manifest.yaml`, through one entry point, `deploy/deploy.py`. The entry point resolves the configuration, stops on any invalid input before anything is deployed, asks the provider the environment names for the deployed markers, and hands that provider only the workloads whose marker changed. The Google Cloud provider (`deploy/providers/gcp/`) is the only one today; another provider is a folder with a `provider.yaml` beside it. Images are built separately: `cloudbuild-images.yaml` publishes the image of every workload built from this repository as `gcr.io/<project>/<workload>:<commit>` with the commit's full SHA as the tag; old tags are not deleted.

### Configuration

`deploy/manifest.yaml` declares:

- `providers`: the folder of every provider's definition. A `provider.yaml` names the target's identity settings (on Google Cloud `GOOGLE_CLOUD_PROJECT` and `GOOGLE_CLOUD_REGION`, which every workload gets), the `inspect` command that reports the deployed markers, the `deploy` command that applies a plan (the rendered workloads, each with its `optional_secrets`, the secret references it may run without, the hand-over's `actions` and, in the first hand-over, the run's `later` actions, the orchestrator's deployment, so that a provider can check them before anything is deployed) and, optionally, the `unchanged` command that gets the plan of a run that deploys nothing (the Google Cloud provider uses it to grant the sync job's role on every run without deploying anything). A `deploy` or `unchanged` command that fails writes `result.json` next to the plan, with the failed workloads under `failed` or, when it refused the plan before deploying anything, its reason under `error`, which the run reports as its error.
- `secrets` and `optional_secrets`: every secret name a workload may reference, and those deployed only to the environments that list them under their own `secrets`. Only names travel through the deployment; the provider's secret store resolves them at runtime in their latest version (Secret Manager on Google Cloud).
- `shared_defaults` and `services`: per workload its `version`, `kind` (`service`, `job` or `vm`), `selection` (`always`: considered on every run; `optional`: requested one by one or with `all-optional`; `single`: requested one by one only), `image` (`commit` for an image built from the run's commit; otherwise `deployment.image` names a third-party image), `agent` (the orchestrator discovers it), `update: image-only` (Qdrant), `required` (settings that must have a value), `env` (the values the deployment sets), `secrets` and `deployment`: memory, CPU, instance limits, concurrency, timeout, ports, ingress (`internal` or `public`), egress (`private`, `all` or `none`), volumes, `service_account` (the identity a service runs as; on Google Cloud the name of a service account of the project, otherwise the project's default compute identity), and for a VM its machine type, disk size, provisioning model and maximum run time.
- `environments.<name>`: its `platform` (a provider), `project`, `region`, `zone` (of its VMs; each of these three may name an environment variable of the run as `${NAME}`, e.g. `project: ${PROJECT_ID}`, and a run without that variable stops with an error naming it), `overrides` of declared settings, the optional `secrets` it enables, and a `deployment` block that overrides declared deployment properties (e.g. `provisioning_model: spot`).

Settings resolve in this order, later layers winning: the shared defaults and the workload's own `env`, the target's identity settings, the environment's `overrides`, the values given for the run as `QUAIA_DEPLOY_OVERRIDE_<KEY>` (every workload that declares the key) or `QUAIA_DEPLOY_OVERRIDE_<WORKLOAD>__<KEY>` (one workload, e.g. `QUAIA_DEPLOY_OVERRIDE_REQUIREMENTS_REVIEW_AGENT__AGENT_BASE_URL`), and last the CI system's variables (*Overrides from the CI system*). An override may only set a key some workload declares, and a value for one workload must name a workload of the configuration; an empty value in any of these layers keeps the value of the layer below it, and a key without a value is not set at all. Values may use the placeholders `{project}`, `{region}` and `{version}`.

**Overrides from the CI system.** The CI system can change any setting a Java service reads by the setting's own environment variable name, without a change to the repository. The settings list `deploy/settings/<workload>.txt` names every setting the service's configuration reads, one per line and without secrets (the entry point reads the lists from the folder `settings/` next to the configuration file it is given, `deploy/settings/` for `deploy/manifest.yaml`): it is generated from the configuration classes, never written by hand (`mvn test -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ManifestSettingsTest -Dmanifest.settings.write=true` rewrites every list), and each module's `ManifestSettingsTest` fails when its list is not current or when its configuration reads a secret that the manifest does not declare under `secrets`. A setting on the list keeps its code default unless the manifest's `env`, a value given for the run or a CI variable sets it. `deploy` and `preview` take `--variables <file>`, a JSON object of the CI system's variables by name. A variable whose name is a setting of some workload (on its `env` or its settings list, or a shared default) reaches every workload that reads that name (a shared name such as `MODEL_NAME` all of them; each agent and sub-agent also has its own names, e.g. `REQUIREMENTS_REVIEW_MODEL_NAME` or `PRECONDITION_AGENT_MODEL_NAME`), and a non-empty one wins over every other layer, the environment's `overrides` and the `QUAIA_DEPLOY_OVERRIDE_*` values included; an empty one keeps the value below it. The other variables are not passed on, and the log names them (`Not passed on, no workload reads them: <names>`; `preview` prints that line on its error output, so that its output stays the JSON object). A secret is never a setting: a name the manifest declares under `secrets` is not passed on and cannot be overridden, even when a settings list names it, and the name under which a workload references a secret (e.g. the orchestrator's `AGENT_TLS_PINNED_CERT`) is left off its settings list; it reaches a workload only as a reference to the secret store, where every secret is kept (*Prerequisites*), and the CI system gives no secrets. The Deploy workflow passes the repository's and the `production` environment's variables this way (`toJSON(vars)`); another CI system writes the variables it wants to pass on into such a file, or sets `QUAIA_DEPLOY_OVERRIDE_<KEY>` variables. A changed value changes the marker of the workloads that read it, so a Deploy run with only one of them ticked redeploys only that one.

The deployment marker of a workload is `<version, label-safe>-<first 16 hex characters of the SHA-256 of its resolved settings, secret references, deployment properties and commit>`, stored as the label `quaia_deploy_marker` on the Cloud Run service or job or on the VM. A workload is deployed when its marker differs from the deployed one, when it does not exist yet, when its marker can't be read or when its latest deployment failed (a Cloud Run service that is not `Ready`, a VM without the label); otherwise the run logs `Skipping service <name>: its deployed marker <marker> is unchanged.` (for every kind of workload, a job or VM included) and the running revision or VM keeps serving. A new commit therefore redeploys every chosen workload built from the repository, and a new image tag redeploys the Atlassian MCP server or the knowledge database.

### Running a Deployment

```bash
pip install pyyaml==6.0.4
PROJECT_ID=<project> python deploy/deploy.py deploy --environment production --commit <full commit SHA> \
  --workloads default,embedding-service [--qdrant-version v1.19.1] [--atlassian-mcp-version 0.24.7]
PROJECT_ID=<project> python deploy/deploy.py preview ui-test-execution-agent --environment production
```

- `--workloads` takes workload names and the tokens `default` (every workload with `selection: always`: the orchestrator, the requirements review, test case design and incident creation agents, the sync job, the UI and API agents and the document conversion service) and `all-optional` (the Atlassian MCP server, the embedding and prompt guard services and Qdrant); without it the run deploys `default`. The knowledge database is deployed only when it is named. Every workload a run does not consider is logged as `Skipped <name>: not requested.`
- Without `--commit` the run deploys the latest commit of `origin/main`, or of the local `main` when the checkout has no remote one.
- `preview` prints, as JSON, what a deployment would apply to one workload: its kind, settings, secret references, deployment properties, target and marker. It needs no cloud access. Without `--commit` it hashes no commit, so for a workload built from the repository its marker equals a deployment's only when both are given the same `--commit`.
- The run stops before the provider deploys anything, naming the offending item, on an unknown workload, environment or provider, an override of an undeclared setting, a reference to an undeclared secret, an enabled secret that is not optional, a workload without a version, a target project or region without a value, a chosen workload whose required setting is empty (e.g. the UI agent's `PANEL_SOURCE_RANGES`), an empty choice, a commit that is not a full SHA, an Atlassian MCP server version that is not a release version, and a Qdrant move that is not a patch or the next minor version (*Qdrant Upgrades*); errors are printed as `error: <message>`.
- The orchestrator comes last: it is deployed in a second hand-over, only when every other deployment of the run succeeded, and when the run deployed an agent but not the orchestrator, the orchestrator is restarted so that its discovery fetches the new cards. When a deployment fails, the deployments already started finish, nothing after them is deployed and the run ends with `error: Failed deployments: <workloads>`; the next run deploys a failed workload again.

On Google Cloud, `deployed_state.py` reads the markers with the caller's credentials (`roles/run.developer` and `roles/compute.viewer` suffice), and `submit.py` submits `deploy/providers/gcp/cloudbuild.yaml` with the plan (it uploads only the repository's tracked files, as the working tree holds them, and `deploy/rendered/plan.json`, so no file that git ignores or doesn't track, such as a local `.env`, leaves the machine), waits for it and reads the failed workloads from the output of its `apply` step, or the reason its `preflight` step refused the plan. The build checks that the published images of the plan's commit exist and that every secret a deployed workload references has an accessible, non-empty latest version the first build also for the orchestrator's deployment that follows it, and otherwise stops before anything changes with an error that names each missing image and secret, then copies the Atlassian MCP server's image into the project's registry, then runs every action at once (`apply.py`): Cloud Run services and the sync job with `gcloud run deploy` (internal ingress for everything but the orchestrator, Direct VPC egress through `agent-network`), the VMs with their deploy scripts (`ui_test_execution_agent/deployment/cloud/deploy_vm.sh`, `ui_test_execution_agent/deployment/neo4j/deploy_neo4j_vm.sh`), Qdrant with an image change after a copy of its storage. Every run that includes the sync job grants the orchestrator's identity `roles/run.jobsExecutorWithOverrides` on it: a run that deploys nothing submits the build with an empty plan for this grant alone.

### Prerequisites

1. The project's services: Cloud Build, Cloud Run, Compute Engine, Container Registry and Secret Manager. The VM scripts enable the missing ones.
2. The secrets named in `deploy/manifest.yaml`, in Secret Manager, the only place secrets come from: the CI system sets none. A run stops before anything changes when a secret that a workload it deploys references is missing, not accessible to the build or empty. `NEO4J_USERNAME` and `VECTOR_DB_KEY` are created by the first deployment of the knowledge database, and every deployment of it stores its address as the latest version of `VECTOR_DB_URL`, so on a first deployment `neo4j-vm` is deployed before the agents that reference these three. The UI agent needs `PANEL_PASSWORD` (at least 16 characters), `PANEL_TLS_CERT` and `PANEL_TLS_KEY` (its operator panel's PEM pair) and `AGENT_TLS_CERT` and `AGENT_TLS_KEY`, the PEM pair its test task port serves TLS 1.3 with and which the orchestrator pins (`AGENT_TLS_PINNED_CERT` names the same secret). Create that pair once, before the first deployment, because the orchestrator's deployment and the VM's boot both need it: reserve the VM's internal address `ui-agent-internal-ip` (with the `agent-network` VPC when it doesn't exist yet; the deployment reuses both) and issue the certificate for it:

   ```bash
   gcloud compute networks describe agent-network >/dev/null 2>&1 \
     || gcloud compute networks create agent-network --subnet-mode=auto --mtu=1460 --bgp-routing-mode=regional
   gcloud compute addresses create ui-agent-internal-ip --region=us-east1 --subnet=agent-network
   ip=$(gcloud compute addresses describe ui-agent-internal-ip --region=us-east1 --format='value(address)')
   openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 397 -subj "/CN=ui-test-execution-agent" \
     -addext "subjectAltName=IP:$ip" -keyout agent-tls.key -out agent-tls.crt
   gcloud secrets create AGENT_TLS_CERT --data-file=agent-tls.crt && gcloud secrets create AGENT_TLS_KEY --data-file=agent-tls.key
   rm agent-tls.key agent-tls.crt
   ```

   A new certificate takes effect when the UI agent's VM restarts and the orchestrator's next instance starts; restart both after a rotation (until both have restarted, the orchestrator refuses the agent). The agent refuses to start with only one of the two, an unreadable pair, a key of another certificate, an expired certificate or an RSA key under 3072 bits.
3. The `agent-network` VPC with its auto-mode subnets, created with the address above or else by the UI agent's first deployment.
4. The orchestrator's service account `quaia-orchestrator`, which holds only what the orchestrator uses: each secret it references, the bucket of its test reports, the prompt-overrides bucket when one is used and, granted by every run that includes the sync job, `roles/run.jobsExecutorWithOverrides` on that job alone (the project's default compute identity, which the other workloads run as, is a project editor). Cloud Build's account, which deploys it, and the deployer, whose rollback restores it, need `roles/iam.serviceAccountUser` on it:

   ```bash
   gcloud iam service-accounts create quaia-orchestrator --display-name="QuAIA orchestrator"
   sa=quaia-orchestrator@<project>.iam.gserviceaccount.com
   for s in <every secret the orchestrator references: python deploy/deploy.py preview orchestrator --environment production>; do
     gcloud secrets add-iam-policy-binding "$s" --member="serviceAccount:$sa" --role=roles/secretmanager.secretAccessor
   done
   gcloud storage buckets add-iam-policy-binding gs://<ALLURE_REPORTS_BUCKET> --member="serviceAccount:$sa" --role=roles/storage.objectUser
   # with prompt overrides (PROMPT_OVERRIDES_BUCKET has a value), the orchestrator also mounts that bucket and must read it:
   gcloud storage buckets add-iam-policy-binding gs://<PROMPT_OVERRIDES_BUCKET> --member="serviceAccount:$sa" --role=roles/storage.objectViewer
   for deployer in "<Cloud Build's account>" "<GCP_DEPLOYER_SERVICE_ACCOUNT>"; do
     gcloud iam service-accounts add-iam-policy-binding "$sa" --member="serviceAccount:$deployer" --role=roles/iam.serviceAccountUser
   done
   ```
5. A Cloud Router with Cloud NAT in the environment's region: the orchestrator, the sync job and the requirements review, test case design and incident creation agents (`egress: all`) send all their traffic through `agent-network` and reach the internet only through it:

   ```bash
   gcloud compute routers create agent-network-router --network=agent-network --region=us-east1
   gcloud compute routers nats create agent-network-nat --router=agent-network-router --region=us-east1 \
     --auto-allocate-nat-external-ips --nat-all-subnet-ip-ranges
   ```

### Moving to another region or zone

A changed `region` or `zone` of an environment moves no data and no running resource: the next run deploys the stateless workloads into the new location and leaves the old ones running. Before that first run:

1. **Knowledge database**: its disk is zonal. Snapshot `neo4j-data-disk-reliable` in the old zone and create the disk with the same name in the new zone from the snapshot (`gcloud compute disks snapshot ...`, then `gcloud compute disks create neo4j-data-disk-reliable --zone=<new zone> --source-snapshot=<snapshot>`); the deployment of the database stops while its credentials exist and the new zone has no data disk, so it never starts an empty database in their place.
2. **Qdrant**: the deployment never creates it (*Qdrant Upgrades*). Deploy `qdrant-vector-db` once in the new region, on a copy of its storage in a bucket of that region.
3. **UI agent**: its addresses are regional. Reserve `ui-agent-internal-ip` in the new region and issue the TLS pair for it as a new version of `AGENT_TLS_CERT` and `AGENT_TLS_KEY` (prerequisite 2).
4. **Network**: create the router and Cloud NAT of prerequisite 5 in the new region.
5. After the first run in the new location, update the repository variables whose URLs or addresses changed (the services' URLs, `UI_AGENT_INTERNAL_HOST`, `AGENT_DISCOVERY_HOSTS`, `BUCKET_NAME`) and the Jira webhooks (the outgoing-webhook action of each Jira Automation rule that calls an orchestrator route), then delete the old services, VMs, disks, addresses, routers and buckets.

Leave `deployments/` out of the copy of the bucket: its releases hold the old location's specs, addresses and URLs, which a rollback in the new location must not restore, so the release history starts again with the first release that passes the check there. Production runs in `us-east1`, its VMs in `us-east1-c` (moved from `us-central1` on 2026-12-11; checked on 2026-12-09, both regions have the same Cloud Run price tier, the same prices of the VMs' machine types `e2-standard-2` and `e2-medium` and the same project quotas).

### Qdrant Upgrades

The deployment never creates, deletes or recreates the `qdrant-vector-db` service and changes nothing but its container image: its volumes, environment, secrets, scaling and internal ingress stay as deployed. When Qdrant is chosen, the entry point reads the running image and refuses a version lower than the running one (an older Qdrant cannot read newer storage), a new major version and a skipped minor version, naming both versions: the [upgrade guide](https://qdrant.tech/documentation/upgrades/index.md) requires the latest patch of every minor version in between. The running version changes nothing, and a missing Qdrant is not created. Before a new version, its storage folder is copied server-side to `gs://<BUCKET_NAME>/qdrant-backups/<build id>/`; the copy is crash-consistent, which Qdrant recovers from by its write-ahead log. To roll back, stop Qdrant, copy the backup back over `gs://<BUCKET_NAME>/<QDRANT_STORAGE_FOLDER>` and set the previous image.

### Deployment Details

| Workload | Runs on | Port | Access |
|---|---|---|---|
| UI test execution agent | Compute Engine VM in the environment's zone (standard, `e2-standard-2`) | 443, 8443 | Test task port over TLS 1.3 from the VPC only (`10.128.0.0/9`), its certificate pinned by the orchestrator; operator panel (HTTPS) from `PANEL_SOURCE_RANGES`; SSH only through Identity-Aware Proxy (`35.235.240.0/20`) |
| Knowledge database (Neo4j) | Compute Engine VM in the environment's zone (standard, `e2-medium`) | 7687, 7474 | Bolt and HTTP Browser from the VPC only (firewall `allow-neo4j`) and through an Identity-Aware Proxy tunnel |
| API test execution agent | Cloud Run | 8005 | Internal ingress, bearer token |
| Other agents, services, sync job | Cloud Run | per manifest | Internal ingress; the orchestrator's dashboard and webhooks public behind their own authentication |

## Test Execution Results

During execution, a `working` status update announces each test step / precondition right before it runs (an `AbstractAgentExecutor.ExecutionActivity` payload
with `activityType` and `description`, for live "currently executing" dashboards); each precondition and test step result is then streamed
as an artifact as soon as it is recorded; and log lines are streamed as appended chunks of the `logs.txt` file of a single growing `logs` artifact
(UI step artifacts additionally include the step screenshot). The task then **completes with a single consolidated
`TestCaseRun`** — emitted both as the `agentExecutionResult` artifact (full result JSON + `logs.txt` + end-of-test general screenshot) and as the
completion message. Per-step screenshots are not re-bundled into the final artifact since they were already streamed with their step events,
so a non-streaming `message/send` caller receives one ready-to-consume result object, while a streaming `message/stream` caller additionally
sees the live per-step progress.

The consolidated result is the JSON of `TestCaseRun` (`agent_core` `core.dto`) in camelCase, the one record of an executed test case that the orchestrator, the incident creation agent and the test management uploads also read; each streamed `testStepResult` carries one of its `StepRun` entries and each `preconditionResult` one `PreconditionRun` (`precondition`, `success`, `errorMessage`, `executionStartTimestamp`, `executionEndTimestamp`), in the same form:

| Field                 | Description                           |
|-----------------------|---------------------------------------|
| `testCaseName`        | Name of the executed test case        |
| `testExecutionStatus` | `PASSED`, `FAILED` (a verification failed) or `ERROR` (an execution error occurred, a failed precondition included) |
| `stepResults`         | One entry per test step: `stepDescription`, `testData`, `expectedResults`, `actualResults` and `errorMessage` (`""` when absent), `executionStatus` (`SUCCESS`, `FAILURE` or `ERROR`), `executionStartTimestamp` and `executionEndTimestamp` (ISO-8601 UTC, `null` when absent) |
| `generalErrorMessage` | Overall error message, the failed precondition's message for a failed precondition, `""` when there is none |
| `startTimestamp`, `endTimestamp` | When the execution started and ended, ISO-8601 UTC, `null` when absent |
| `systemDescription`  | `Device: …, OS: …, Browser: …, Environment: …` with only the parts the agent knows, `null` without any |
| `testCaseKey`, `artifacts`, `incidentCreationResult`, `testCase`, `agentInfo`, `dataRow` | Empty or `null`: the orchestrator fills them |

The logs and the UI agent's screenshots come as file parts of the same artifact.

## Knowledge Persistence (Neo4j)

The UI Test Execution Agent supports an optional **knowledge persistence layer** backed by Neo4j 2026.01 or newer that enables the agent to learn and
remember procedures (reusable test action sequences) across sessions.

### Features

- **Procedure Graph**: Stores hierarchical procedures (composite and atomic) as a Neo4j graph with CONTAINS (parent-child) and TARGETS (step-to-UI-element) relationships. To ensure data integrity, each procedure is restricted to target at most/exactly one `UiElement` by automatically deleting any previous target relationship before linking a new one.
- **PDDL-Lite Planning**: Prerequisite/effect state tracking checks each procedure's prerequisites against the current execution state,
  so that among similar procedures the one whose prerequisites are met is chosen. Unmet prerequisites are not resolved by running
  other procedures (see *Unsatisfied Prerequisites*).
- **Queue-Based Execution**: The preconditions and test steps are processed in test case order from an execution queue.
- **Start From A Later Step**: When the operator starts the run from a later test step in the start-step prompt, the preconditions and the earlier test steps are treated as already executed: the effects of the procedure that matches each of them with high confidence are seeded into the execution state before the first selected step, so its prerequisites are satisfied. A skipped item without a high-confidence match is logged and seeds nothing.
- **Unsatisfied Prerequisites**: When a mandatory atomic step's prerequisites are not satisfied, UNATTENDED mode fails the item and stops. In SUPERVISED mode, the "Prerequisites Not Satisfied" warning is followed by the standard next-action prompt: browse or create procedures, rerun the whole test step, rerun the atomic procedure (reloaded from the DB and checked against its prerequisites again, so an edit of its prerequisites takes effect), or terminate.
- **Human-in-the-Loop Collecting knowledge**: In SUPERVISED mode, the agent opens the procedure editor prompt of the operator panel for operators to collect new
  procedures when an unknown action is encountered. AI suggests all info which a new procedure must contain.
- **Unified Vector Store**: UI element storage migrated from Chroma/Qdrant to Neo4j, accessed through the Neo4j Java driver, providing both
  graph relationships and vector search in a single database.
- **Atomic Phrase-Node Writes**: Ingest, supervised update, and delete each update both the `Procedure` node properties
  (`prerequisites`/`effects`) and the linked `PhraseEmbedding` nodes in a single Neo4j transaction, eliminating partial-write
  inconsistencies.
- **Phrase-Aware Reads**: `ProcedureRepository.findByIdWithPhrases` rebuilds the returned `Procedure`'s prerequisites/effects lists from
  the ordered `PhraseEmbedding` nodes whenever they exist, so callers always see the authoritative phrase order rather than
  potentially-stale node properties.
- **Truthful Element Staleness**: `ProcedureRepository.updateElementStability` advances a UI element's `lastLocatedAt` only when the
  element was actually located. A failed location attempt updates the stability score but leaves the timestamp at the moment the
  element was last really seen, so staleness stays meaningful.
- **Bidirectional Startup Sync**: `PhraseNodeMigrationService` runs two passes at startup — a forward pass that creates missing phrase nodes from node-property lists (legacy backfill), and a backward pass that repairs stale node-property lists from the authoritative phrase nodes (`ProcedureRepository.findWithPhrasePropertyMismatches` + `updatePhraseProperties`). Any forward migration or backward repair failure during this startup sequence triggers an `IllegalStateException` that immediately aborts startup with clear diagnostic logs.

### Neo4j Setup

#### Local Development

1. Start a Neo4j Community Edition container locally:
   ```bash
   docker run -d --name neo4j-knowledge \
     -p 7687:7687 -p 7474:7474 \
     -e NEO4J_AUTH="neo4j/your-secure-password" \
     -e NEO4J_db_query_default__language=CYPHER_25 \
     -v neo4j-data:/data \
     neo4j:2026.10.2-community
   ```

2. Configure the agent by setting the following in `config.properties` or via environment variables:
   ```properties
   vector.db.url=bolt://localhost:7687
   neo4j.username=neo4j
   vector.db.key=your-secure-password
   neo4j.database=neo4j
   ```

#### Cloud Deployment (Dedicated GCE VM)

The knowledge database (`neo4j-vm` in `deploy/manifest.yaml`) runs on its own Compute Engine VM in the environment's zone, with a persistent data disk, and shares the `agent-network` VPC with the UI agent's VM. It is deployed only when it is named (`python deploy/deploy.py deploy --environment production --workloads neo4j-vm`); its image tag, machine type, disk sizes, provisioning model, heap and page cache are in the manifest, and a new image tag replaces the VM. The firewall rule `allow-neo4j` admits Bolt (7687) and the HTTP Browser (7474) only from the VPC (`10.128.0.0/9`) and from Identity-Aware Proxy TCP forwarding (`35.235.240.0/20`), and only for the VM's network tag `neo4j-knowledge`; every deployment resets it to these.

```
agent-network VPC
├── neo4j-knowledge-vm-reliable (e2-medium, standard provisioning)
│   ├── Persistent Disk: neo4j-data-disk-reliable (10 GB)
│   ├── Docker: neo4j:2026.10.2-community (Cypher 25 default)
│   └── Ports: 7687 (Bolt), 7474 (HTTP)
│
└── ui-test-execution-agent-vm (standard provisioning)
    └── VECTOR_DB_URL=bolt://<neo4j-internal-ip>:7687
```

The deploy script (`ui_test_execution_agent/deployment/neo4j/deploy_neo4j_vm.sh`, run by the Google Cloud provider):

1. Creates `NEO4J_USERNAME` (`neo4j`) and `VECTOR_DB_KEY` (a generated 24-character password) only on the first deployment; when the data disk already holds a database and one of them is missing, it stops before it replaces the VM and asks the operator to restore the credentials the database holds. A secret without an accessible version stops it too.
2. Creates the data disk only when it is missing and never deletes it; before it replaces the VM it snapshots the detached disk and keeps the newest 5 snapshots.
3. Replaces the VM on the reserved internal address `neo4j-knowledge-internal-ip`, labels it with its marker, and stores `bolt://<internal IP>:7687` as the latest version of `VECTOR_DB_URL`, which the agents that read the knowledge graph read at their next start.
4. Prints the internal Bolt address and the Identity-Aware Proxy tunnel command for both ports.

The startup script reads the image tag, the heap and page cache and the data disk's name from the VM's metadata, locates the data disk by its device name and aborts if it is not attached, rather than starting Neo4j against an empty boot-disk directory. An existing data disk is never reformatted; only a genuinely empty disk is formatted on first boot. It reads the credentials from Secret Manager at every boot with the gcloud CLI image from Google's own registry, and after the start logs in with them: a failed login stops the database and the boot, with the failed credential check in the log.

Neo4j runs with Cypher 25 as the default query language (`NEO4J_db_query_default__language=CYPHER_25`), and every query of the agent carries a `CYPHER 25` prefix anyway.

For local development against the cloud Neo4j instance, use the Identity-Aware Proxy tunnel of *Local Dependencies*; the credentials are in Secret Manager:

```bash
gcloud secrets versions access latest --secret=NEO4J_USERNAME
gcloud secrets versions access latest --secret=VECTOR_DB_KEY
```

### Knowledge Configuration Properties

| Property                          | Environment Variable              | Default                 | Description                                                       |
|-----------------------------------|-----------------------------------|-------------------------|-------------------------------------------------------------------|
| `neo4j.username`                  | `NEO4J_USERNAME`                  | `neo4j`                 | Neo4j username (from Secret Manager in cloud)                     |
| `neo4j.database`                  | `NEO4J_DATABASE`                  | `neo4j`                 | Neo4j database name                                               |
| `knowledge.embedding.model`       | `KNOWLEDGE_EMBEDDING_MODEL`       | `granite-embedding-97m-multilingual-r2` | Embedding model for semantic search; the only valid value |
| `knowledge.max.depth`             | `KNOWLEDGE_MAX_DEPTH`             | `3`                     | Maximum procedure decomposition depth                         |
| `knowledge.embedding.batch.size`  | `KNOWLEDGE_EMBEDDING_BATCH_SIZE`  | `10`                    | Batch size for embedding generation                               |
| `knowledge.embedding.model.path`  | `KNOWLEDGE_EMBEDDING_MODEL_PATH`  | `local_models/granite-embedding-97m-multilingual-r2` | Folder of the `granite-embedding-97m-multilingual-r2` files, downloaded into it once when missing; the images hold them at `/app/local_models/granite-embedding-97m-multilingual-r2` |
| `knowledge.match.confidence.high` | `KNOWLEDGE_MATCH_CONFIDENCE_HIGH` | `0.986`                 | Auto-execute floor (raw cosine 0.972): a match at or above it is executed directly             |
| `knowledge.match.confidence.low`  | `KNOWLEDGE_MATCH_CONFIDENCE_LOW`  | `0.915`                 | Candidate floor (raw cosine 0.83): below it a procedure is not a candidate at all |
| `satisfies.similarity.threshold`  | `SATISFIES_SIMILARITY_THRESHOLD`  | `0.957`                 | Candidate floor for creating a `SATISFIES` edge (raw cosine 0.914) |
| `element.retrieval.min.target.score` | `ELEMENT_RETRIEVAL_MIN_TARGET_SCORE` | `0.95`           | Candidate floor for the targeted UI element                       |
| `element.retrieval.min.general.score` | `ELEMENT_RETRIEVAL_MIN_GENERAL_SCORE` | `0.91`         | Candidate floor for general UI element retrieval                  |
| `neo4j.max.connection.pool.size`  | `NEO4J_MAX_CONNECTION_POOL_SIZE`  | `20`                    | Maximum Neo4j driver connection pool size                         |
| `neo4j.connection.acquisition.timeout.seconds` | `NEO4J_CONNECTION_ACQUISITION_TIMEOUT_SECONDS` | `30` | Timeout for acquiring a connection from the pool |
| `neo4j.connection.timeout.seconds` | `NEO4J_CONNECTION_TIMEOUT_SECONDS` | `10`                   | Neo4j connection timeout in seconds                                |
| `neo4j.max.transaction.retry.time.seconds` | `NEO4J_MAX_TRANSACTION_RETRY_TIME_SECONDS` | `120`      | Maximum time the driver retries a managed transaction              |
| `element.appearance.history.size` | `ELEMENT_APPEARANCE_HISTORY_SIZE` | `3`                     | Expired appearances (earlier screenshots and descriptions) kept per UI element |
| `failure.hints.stale.days`        | `FAILURE_HINTS_STALE_DAYS`        | `90`                    | Days without recurrence after which a failure hint expires        |
| `failure.hints.max.count`         | `FAILURE_HINTS_MAX_COUNT`         | `5`                     | Most failure hints of a procedure passed to the prompts and the hints tool |
| `anomaly.recording.enabled`       | `ANOMALY_RECORDING_ENABLED`       | `true`                  | Records failed element locations, failed steps and timing outliers as `ExecutionAnomaly` nodes |
| `anomaly.history.size`            | `ANOMALY_HISTORY_SIZE`            | `20`                    | Execution anomalies kept per procedure or UI element              |
| `anomaly.timing.outlier.factor`   | `ANOMALY_TIMING_OUTLIER_FACTOR`   | `3.0`                   | A step taking longer than this factor times its average is recorded as a timing outlier |
| `health.recent.window.days`       | `HEALTH_RECENT_WINDOW_DAYS`       | `30`                    | Window of the recent-activity categories of the knowledge graph health report |

Knowledge persistence is automatically enabled when `vector.db.key` (or `VECTOR_DB_KEY`) is set to a non-blank value. Both
`NEO4J_USERNAME` and `VECTOR_DB_KEY` are stored as secrets in Secret Manager for cloud deployments.

**Similarity scale and the matching bands:** every threshold above is on Neo4j's normalised scale, where a vector index
returns `score = (1 + cosine) / 2`; the raw cosine of a configured value is therefore `2 · score − 1`. The defaults are set only
in `config.properties` and calibrated for `granite-embedding-97m-multilingual-r2` by the `retrieval`-tagged `EmbeddingThresholdCalibrationTest` of the UI agent, over labelled pairs of recorded procedure wording in English and German. A semantic score alone cannot
tell a paraphrase from a swapped value — "Select Germany in the country dropdown" against "Select France in the country dropdown" scores 0.954 and
"The user is logged in" against "The user is logged out" scores 0.977, both above any threshold that still accepts genuine paraphrases. The auto-execute
floor is therefore set high enough that only a near-verbatim match runs on its own, and matches are resolved in three bands:

- **below `knowledge.match.confidence.low`** — not a candidate; the procedure is treated as unknown.
- **between the two thresholds** — too close to a value or element swap to execute unattended: the candidate goes to the operator
  in supervised mode and fails the run in unattended mode.
- **at or above `knowledge.match.confidence.high`** — a near-verbatim match, executed directly.

The same limit applies to negated effects, which are matched against the current state at `satisfies.similarity.threshold`: a negated effect also removes a current effect describing the opposite state. This is harmless when the procedure adds that opposite state as its own effect, as a closing or logging-out step usually does; otherwise the removed state is missing for the prerequisite checks that follow.

**Languages:** `granite-embedding-97m-multilingual-r2` is multilingual, and a German step matches its English or German procedure as a candidate ("Das Abholdatum festlegen." against "Set the 'Pick-up Date'." scores 0.921). Known limits of the calibration: an effect and a prerequisite worded in different languages, or loosely paraphrased, can stay below `satisfies.similarity.threshold` ("Der Kalender ist geöffnet" against "The calendar grid is opened" scores 0.943), and another UI element of the same kind can reach `element.retrieval.min.target.score` ("'Pick-up Time' hour dropdown" against "'Pick-up Time' minute dropdown" scores 0.982), which the visual check of the located element then decides.

**Switching the embedding model:** the graph records the model that produced its vectors in the `embeddingModel` property of its `SchemaVersion` node. When it differs from the agent's model, the UI agent re-embeds every procedure description, phrase and UI element name at its start, deletes the `SATISFIES` edges and recomputes them for every procedure with effects, and records the model last, so an interrupted pass repeats on the next start (`GraphReembeddingService`).

**Resilient DB connection:** The Neo4j driver does not verify connectivity on startup. Schema migration runs in a background virtual thread
at startup (the server waits for it to finish but is not blocked from starting if the DB is unreachable). If migration fails due to
connection issues, the error is logged and the server starts normally. Migration is automatically retried on the first incoming DB
operation. If migration still fails during request processing, the entire request fails with a `Neo4jRepositorySupport.DatabaseConnectionException`. The driver
is configured with `withMaxTransactionRetryTime(120s)` so managed-transaction retries (~10 × 10s connection-timeout cycles) are handled
transparently by the driver without any custom retry loop.

### UiElementCache

The UI Test Execution Agent uses a session-scoped `UiElementCache` singleton to avoid redundant Neo4j fetches for the same `UiElement`
across tools, prompt actions, and orchestrators.

#### Cache Operations

| Operation | Triggered By |
|-----------|--------------|
| **put** (populate) | `UiElementDbTools.searchElementInDb()`, `UiElementDbTools.createElementInDb()` |
| **update** | `UiElementRefinementHelper.updateElementInfo()`, `UiElementRefinementHelper.replaceElementScreenshot()`, `UiElementResolutionService` inline screenshot update |
| **remove** | `UiElementRefinementHelper.deleteElement()` |
| **get** | `UiElementRefinementHelper.findElementById()` |

#### Element Details in Agent Messages

When the execution orchestrator resolves a target UI element for an atomic step, it retrieves the full `UiElement` from the cache and
passes its screenshot and description to the action/precondition agents alongside the current screen screenshot. The user message includes:

```
## Target UI element details
- Name: {element.name}
- Description: {element.description}
- Location details: {element.locationDetails}
- Enclosing component (the component containing this UI element, e.g. a page, dialog, form, panel or pop-up): {element.parentElementSummary}
- Depends on data: {yes|no}
```

Every piece of data in a user message sits in its own Markdown section; see *User message format* in the [UI agent README](ui_test_execution_agent/README.md).

This allows the agent to see both the current screen and the reference screenshot of the target element for more accurate interaction. Only for an element which depends on data, the agent reads its description and location details to find out which specific data identifies it, extracts that data from everything it was given (the data of the action or precondition, the data of the whole test step or test case precondition, the procedure hierarchy and the test execution context data) and passes it to the location tool; it fails the action when that data is missing, and passes no data for any other element.

### Collecting knowledge Workflow

1. During test execution, the agent encounters an unknown action (no matching procedure in the knowledge graph).
2. The AI suggestion agent analyzes the action and proposes preconditions, effects, negated effects (states the action ends), expected results, and child steps. Expected results use an array in the tool contract; legacy model responses containing a single string are accepted and normalized to the same list.
3. The procedure editor prompt of the operator panel presents the suggestions for the operator to review, modify, or accept. Child steps are listed with screenshot thumbnails — including persisted child steps loaded from the knowledge DB, which show their target UI element's screenshot (atomic steps only); "Edit" (or "Define" for a suggested step not saved yet) opens that child in the same prompt, at any depth, and "Back to the parent" or the breadcrumb returns to the parent it was opened from. A child is saved into the knowledge DB when the operator saves it in its own view. The editor tracks unsaved changes and asks before discarding them.
4. For atomic steps, the operator can: (a) run the agent-driven element search ("Locate on screen"), or (b) open the element lookup ("Choose a known element") to search for an existing element by the element description extracted from the procedure and link it, or create the described element directly (the agent skips the DB search and creates the element, then captures its screenshot). When the creation fails (e.g. the element is not found on the screen or several matching elements are), the lookup stays open with the reason, so the operator can refine the description and create again, choose an existing element, or go back.
5. "Pick from earlier effects" in the Prerequisites list opens an effect picker with exactly the effects the prerequisite check will see when the edited procedure runs, newest first and filterable: the effects currently in the execution state (only effects produced before the current test step when a new procedure is created, because it replaces that step on a rerun), then the own effects of the preceding sibling steps at every nesting level. A finished composite contributes only its own effects, never those of its child steps, because the runtime drops them when the composite's scope closes. Picking one inserts the phrase verbatim so it matches the effect exactly, and "Type a prerequisite instead" adds an empty entry; "Add" always types one directly.
6. The completed procedure tree is persisted to Neo4j with all relationships and embeddings.
7. On subsequent executions, the agent recognizes the action and executes the learned procedure automatically.

## Development Skills

The project includes AI assistant skills in `.agents/skills/` to help with common development tasks. All Java rules live in a single document, [JAVA_GUIDELINES.md](JAVA_GUIDELINES.md) (Java 27, no preview features); the general working rules are in [AGENTS.md](AGENTS.md). The skills do not restate these rules: they reference the relevant guideline sections and add only project-specific conventions.

| Skill                       | Description                                                                                                                                                                              |
|-----------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **creating-new-agent**      | Creates a new A2A agent module (a test execution agent modelled on the API agent, or a QuAIA agent on `AgentTaskExecutor` modelled on the incident creation agent), a service that is no agent, or a LangChain4j sub-agent: configuration, result records, agents, tools, wiring, executor, card, deployment, unit tests, the acceptance tests the project requires, integration tests where worthwhile and CALM |
| **adding-orchestrator-workflow** | Adds a workflow route to the orchestrator that receives a webhook or API call, delegates the work to agents over A2A and answers with the result: the architecture-first check, the route and its workflow class, the agent selection, the dashboard, the version, the unit tests, the acceptance tests the project requires and integration tests where worthwhile |
| **writing-unit-tests**      | Writes JUnit 6, AssertJ and Mockito unit tests following the project's reference tests and pitfalls, for the execution agents and for the QuAIA agents and services (scripted models, WireMock doubles, `TaskContext`) |
| **writing-integration-tests** | Writes grey-box integration tests in a module's `integration` package: an agent or service from its real bean scope, the WireMock doubles and the scripted `FakeChatModel`, for risks in internal wiring and for a bug that no black-box test can show |
| **running-unit-tests**      | Runs the unit tests with Maven, diagnoses failures and fixes their root cause                                                                                                            |
| **commit-and-push**         | Commits all changed and untracked files with user-chosen timestamps and pushes them to the remote repository                                                                             |

## Architecture model (CALM)

The architecture is modeled as [FINOS CALM](https://calm.finos.org/) (Common Architecture Language Model) documents under `calm/`. The model covers the whole system: the orchestrator, every agent and service (`service` nodes), Neo4j and Qdrant (`database`), the external systems (Jira, Confluence, SharePoint, the test management system, the Atlassian MCP server, the LLM provider, the system under test, the OpenTelemetry collector), the hosting runtimes (Cloud Run, the GCE VM) and the human operator who uses the UI agent's operator panel (`actor`), with their integration edges and the security controls on them: the orchestrator's API key, dashboard login and login rate limit, the bearer token of the A2A agents, the internal service key, the Qdrant key, the origin scope of the Jira and Graph credentials, the IAM invocation of the sync job and the prompt-injection guard of the QuAIA agents. The endpoints each agent and service serves are modeled as node interfaces. Validation runs fully offline against the meta-schemas bundled with `calm-cli` and the control requirement schemas of the repository.

```
calm/
├── architecture/
│   └── execution-agents.arch.json    (the architecture instance: nodes, relationships, controls, descriptions)
├── patterns/
│   └── execution-agents.pattern.json (governance pattern requiring every node/relationship listed above)
├── controls/requirements/            (the requirement schemas of the controls)
└── url-mapping.json                  (resolves the schemas' URLs to the local files)
```

### Validating locally

```shell
npx -y @finos/calm-cli@1.60.1 validate -p calm/patterns/execution-agents.pattern.json -a calm/architecture/execution-agents.arch.json -u calm/url-mapping.json --strict -f pretty
```

This is the exact command run by the blocking `Architecture (CALM)` job of the Build workflow (`.github/workflows/build.yml`) on every pull request into `main` and every push to `main`.

### Changing the model

* Add or change a node/relationship in `calm/architecture/execution-agents.arch.json`, then add the matching required entry (fixed
  `unique-id`/`node-type`/`relationship-type`, free-form `name`/`description`) to `calm/patterns/execution-agents.pattern.json` and bump
  the `minItems`/`maxItems` counts — the pattern requires every node and relationship listed in the architecture, so the two files must
  stay in lockstep.
* Run the validation command above before committing; it must exit `0` with `No issues found.`.

### Design decisions

* **Controls as formal CALM controls**: each security mechanism (authentication, credential scope, prompt-injection protection, job invocation, rate limiting) is a control on the node or relationship it guards, with a requirement schema of its own in `calm/controls/requirements/` under a repository-owned URL namespace that `calm/url-mapping.json` resolves offline; its configuration states how the code enforces it (e.g. the bearer token that `AbstractServer` checks with the shared `InboundCredentialCheck`, `Authorization: Bearer <AGENT_AUTH_TOKEN>` on the main A2A endpoint, 401 on mismatch, open with a logged warning when the token is unset for local runs).
* **Endpoints as free-form interfaces**: each interface is a CALM `interface-type` (a `unique-id` plus free properties `description`, `protocol`, `port` with the local default, `port-env`, `authentication` and `exposure`); the pattern requires the interfaces of each agent by `unique-id`. The deployed port, when it differs from the default (443 for the UI agent's A2A port on the GCE VM), is stated in the interface description. The orchestrator and operator edges stay `interacts` relationships, which cannot name an interface, so the interface they use is stated in their descriptions.
* **The OpenTelemetry collector is a node although this repository does not provision it**: the agents integrate with it over OTLP,
  and CALM models the integration edges of the system regardless of who operates the other end - exactly as for the orchestrator and
  the LLM provider. The edge exists in the model even when no endpoint is configured at runtime and nothing is exported.
* **Document conversion as an internal HTTP service**: converting office files is deterministic, always needed and works on raw bytes, so the agents and the RAG sync call `document-conversion-service` in code instead of through an MCP tool that a model would have to choose. LibreOffice parses untrusted files there, isolated from every credential but the internal service key: each conversion runs in a fresh profile that runs no macros, updates no links, blocks linked content and sends every HTTP(S) request to a dead proxy. Spreadsheets become Markdown, because a PDF clips a cell's text to its column; PDFs become page images only for the models whose provider takes no file content, chosen per provider route by `ModelFactory`.
* **No duplicate Cloud Build validation stage**: The deployment's Cloud Build does not run this validation. It would run the identical command,
  restructure the existing stage dependency graph (every deploy step starts right after `preflight`), and needlessly block
  deployments of `neo4j-vm` alone. CI (the `Architecture (CALM)` job of `.github/workflows/build.yml`) is the only gate; bypassing it via a manual `gcloud builds submit` is an accepted
  risk for a single-maintainer repo.

## Documentation

* Every module has its own README with its configuration, behaviour and tests: [UI agent](ui_test_execution_agent/README.md), [API agent](api_test_execution_agent/README.md), [requirements review agent](requirements_review_agent/README.md), [test case design agent](test_case_design_agent/README.md), [incident creation agent](incident_creation_agent/README.md), [orchestrator](orchestrator/README.md) with its [dashboard UI](orchestrator/ui/README.md), [RAG sync](rag_sync/README.md), [prompt guard service](prompt_guard_service/README.md), [embedding service](embedding_service/README.md) and [document conversion service](document_conversion_service/README.md).
* The orchestration flow of the workflows, the agent discovery and the recovery: [Flow Diagram](flow_diagram.html) ([German version](flow_diagram_DE.html)).
* For development guidelines, see **[CONTRIBUTING.md](CONTRIBUTING.md)**; every contribution needs the signed [CLA](CLA.md).

## License

This project is licensed under the **GNU Affero General Public License v3.0 only (AGPL-3.0-only)**.
See the [LICENSE](LICENSE) file for the full license text.

### Commercial license

As part of QuAIA™, this project is also available under a commercial license for organizations that want to use, modify or embed
it without the obligations of the AGPL-3.0, for example without publishing the source code of their changes. For commercial
licensing, support or a demo, contact partarstu@gmail.com or use the form on [quaia.dev](https://quaia.dev).

Contributions are accepted under the [Contributor License Agreement](CONTRIBUTING.md#contributor-license-agreement).

The third-party components it uses, bundles or installs, and their licenses, are listed in the [NOTICE](NOTICE) file.

Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
