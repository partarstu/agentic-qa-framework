---
name: writing-unit-tests
description: Writes JUnit 6 unit tests with AssertJ and Mockito for the QuAIA modules - the shared core, the execution agents, the QuAIA agents (requirements review, test case design, incident creation), the orchestrator and the services (RAG sync, prompt guard, embedding) - covering agents on scripted models, tools, A2A executors, clients against WireMock, configuration, DTOs, routes and knowledge-graph services, following the project's existing test patterns. Use when adding or updating tests for new or changed code.
---

# Writing Unit Tests

Tests follow `JAVA_GUIDELINES.md` § 13 and *Unit tests* in `AGENTS.md`. This skill adds the setup and conventions for writing new tests.

## Setup facts

- The versions of JUnit Jupiter, Mockito and AssertJ are properties of the parent `pom.xml`; use only APIs of those versions.
- Surefire runs with Mockito as a `-javaagent` (parent `pom.xml`), so final classes and static methods can be mocked without extra setup.
- The tests that need real infrastructure or a GUI (`ManualTest`, `CleanDbTest`, the model comparison tests) are `@Disabled`.
- `agent_core/src/test/resources/config.properties` provides dummy configuration for core tests. `agent_core` publishes its test classes as a test-jar, which every other module reuses: `A2aTestClient`, `TestAgentConfigs` (a configuration from an environment map), `LoggedMessages` (the log lines a test caused), the scripted chat model `FakeChatModel` and the WireMock doubles on `WireMockDouble` (`AtlassianMcpDouble`, `JiraRestDouble`, `ZephyrDouble`, `XrayDouble`, `ConfluenceDouble`, `GraphDouble`, `QdrantDouble`, `EmbeddingServiceDouble`, `PromptGuardDouble`, `DocumentConversionDouble`, `A2aAgentDouble`).

## Follow the existing tests

Read the closest existing test before writing a new one, and reuse its helpers and setup instead of copying them:

| Testing                                          | Model on                                                                     |
|--------------------------------------------------|------------------------------------------------------------------------------|
| Records and DTOs                                 | `agent_core/.../core/dto/DtoTest.java`                                       |
| Configuration classes                            | `agent_core/.../core/AgentConfigTest.java`, `api_test_execution_agent/.../ApiTestAgentConfigTest.java`, `incident_creation_agent/.../IncidentCreationAgentConfigTest.java` |
| Agent retry and result extraction                | `agent_core/.../core/agents/BaseAiAgentRetryTest.java`                       |
| Tool classes                                     | `api_test_execution_agent/.../tools/ApiRequestToolsTest.java`, `incident_creation_agent/.../tools/IncidentToolsTest.java` |
| Orchestration agents                             | `api_test_execution_agent/.../ApiTestAgentTest.java`                         |
| A2A executors of the execution agents            | `agent_core/.../core/a2a/AbstractAgentExecutorTest.java`, `api_test_execution_agent/.../a2a/ApiAgentExecutorTest.java` |
| A QuAIA agent's executor on a scripted model     | `agent_core/.../core/a2a/AgentTaskExecutorTest.java`, `incident_creation_agent/.../a2a/IncidentTaskExecutorTest.java` |
| A QuAIA agent's sub-agents and prompts           | `requirements_review_agent/.../agents/RequirementsReviewAgentTest.java`      |
| Clients of external systems against WireMock     | `agent_core/.../core/clients/HttpCallsTest.java`, `.../clients/jira/JiraRestClientTest.java`, `.../clients/testmanagement/ZephyrClientTest.java`, `.../clients/mcp/AtlassianMcpToolsTest.java` |
| Work of a task on other threads, budgets         | `agent_core/.../core/utils/TaskContextTest.java`, `agent_core/.../core/manager/BudgetManagerTest.java` |
| Agent cards                                      | `api_test_execution_agent/.../a2a/ApiAgentCardFactoryTest.java`, `incident_creation_agent/.../IncidentAgentCardFactoryTest.java` |
| The structured log layout                        | `incident_creation_agent/.../StructuredLoggingConfigurationTest.java`        |
| Routes of a service                              | `prompt_guard_service/.../guard/PromptGuardServerTest.java`, `embedding_service/.../embedding/EmbeddingServerTest.java` |
| Orchestrator workflows and dashboard routes      | `orchestrator/.../orchestrator/workflows/JiraWorkflowsTest.java`, `orchestrator/.../orchestrator/dashboard/DashboardRoutesTest.java` |
| Static mocking (`MockedStatic`)                  | `agent_core/.../core/AbstractServerTest.java`                       |
| UI knowledge-based execution                     | `ui_test_execution_agent/.../knowledge_graph/StepExecutionOrchestratorTest.java` |
| Avaje Inject bean factories                      | `ui_test_execution_agent/.../UiAgentsBeanFactoryTest.java`                   |

`...` stands for `src/test/java/org/quaia`.

## Project conventions

1. **Tool classes** are tested directly, without an LLM.
2. **A QuAIA agent** is tested through its executor on `FakeChatModel`, which answers each model call with the scripted tool calls and records the requests, so a test asserts what the model was sent (the prompt, the delimited untrusted input, the tool results) and what the agent did with the answers; the agent interfaces are never mocked there.
3. **Clients of external systems** are tested against a local WireMock server (`HttpCallsTest`; a client that refuses a host it does not trust reaches WireMock on a hyphenated host through a `ProxySelector`, as `A2aAgentClientTest` does), or the double of `agent_core`'s test-jar, never against a real endpoint; every refusal is asserted with its status, body and log line.
4. **Budgets**: code that counts usage or runs in a `TaskContext` gets one real `BudgetManager` per test, the same instance wherever the code reads it.
5. **Operator prompts**: mock `OperatorPrompts` for every class that asks the operator, and test the prompts themselves on the panel: `WebOperatorPanel.ask` on a separate thread with the answer completed in the test (`WebOperatorPanelTest`), or over HTTP against `PanelTestFixture` (`PromptRoutesTest`). Pass short durations through the constructors instead of waiting for real countdowns.
6. **Configuration**: build it from an environment map with `TestAgentConfigs#environment` or mock the `*Config` class; do not set environment variables.

## What to cover

Cover what `JAVA_GUIDELINES.md` § 13 requires. The failure paths this project's code handles explicitly are usually a `ToolExecutionException` with its `ToolExecutionException.ErrorCategory`, an `OperationExecutionResult` with an error status, a `TestExecutionResult` with status `ERROR` or `FAILED`, an `AgentExecutionError` answer of a QuAIA agent, a refused request (`HttpFailure` with its status), retries through `RetryPolicy` or `HttpCalls`, a cancelled task, and logged-and-continued errors.

Expected values come from the requirement, the ticket or a hand-worked example, never from the code under test (the same formula, or its output copied into the test): such a test repeats the mistake it should catch. An assertion about behaviour that a requirement states is no stricter than the requirement and doesn't contradict it. A test that guards a bug fix or a risk the plan names is seen failing once: break the guarded line by an edit (never with `git checkout`, `stash` or `reset`, which would also discard uncommitted work), run the test, and edit the line back.

## Verify

Run the test class, then the affected modules (`mvn test -P targeted-tests`, *Commands* in `AGENTS.md`); both must pass without new warnings. If anything fails, continue with the `running-unit-tests` skill.
