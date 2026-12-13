---
name: creating-new-agent
description: Creates a new A2A agent module (a test execution agent, or a QuAIA agent that answers a task with one structured result), a new service that is no agent, or a new LangChain4j sub-agent in the QuAIA project - Maven module, configuration, result records, agent interfaces, tools, Avaje Inject wiring, A2A executor and agent card, server, structured logging, deployment, CALM architecture node, unit tests, the acceptance tests the project requires and integration tests where worthwhile. Use when the user asks to add a new agent, sub-agent or service with its own prompts, tools or routes.
---

# Creating a New Agent

Every agent and service module is built on `agent_core`. Pick the kind first and mirror its reference module: read the file named in each step and mirror it, instead of copying code from memory.

| Kind | Reference | Executor | Answers |
|------|-----------|----------|---------|
| Test execution agent | `api_test_execution_agent` | `AbstractAgentExecutor` | the test case's `TestCaseRun`, streamed step by step |
| QuAIA agent, one task at a time | `incident_creation_agent` (sub-agents: `requirements_review_agent`) | `AgentTaskExecutor` | one structured result (`agentExecutionResult`), the `agentUsage` and `logs` artifacts |
| Service that is no agent | `prompt_guard_service` | none: routes on `JavalinAppFactory` | JSON over HTTP |

For a new **sub-agent inside an existing module**, do steps 4, 5, 7 and 11, and the integration tests of step 12 when the plan names them. For a **service that is no agent**, do steps 1-3, 9 (its *Service* paragraph) and 10-14.

Copy this checklist and track progress:

```
- [ ] 1. CALM model (architecture first)
- [ ] 2. Maven module
- [ ] 3. Configuration
- [ ] 4. Result record
- [ ] 5. Agent interface and system prompt
- [ ] 6. Tools
- [ ] 7. Agent wiring (bean factory and request scope)
- [ ] 8. Orchestration agent or main agent run
- [ ] 9. A2A executor, agent card and server
- [ ] 10. Deployment
- [ ] 11. Unit tests
- [ ] 12. Integration tests
- [ ] 13. Documentation
- [ ] 14. Build and start locally
```

Target layout, mirroring the reference module:

```
<module>/
├── pom.xml
├── README.md
├── deployment/
│   └── Dockerfile.cloud
└── src/
    ├── main/java/org/quaia/
    │   ├── <Name>Server.java, <Name>AgentConfig.java, <Name>AgentCardFactory.java
    │   ├── <Name>BeanFactory.java, package-info.java
    │   ├── a2a/        (the executor)
    │   ├── agents/     (LangChain4j agent interfaces)
    │   └── tools/      (tool classes)
    ├── main/resources/
    │   ├── config.properties, logback.xml
    │   └── prompt_templates/system/agents/<agent path>/v1.0.0/<prompt>.md
    └── test/java/org/quaia/   (unit tests, integration/)
```

## 1. CALM model (architecture first)

A new agent or service is a new architecture node, so *Architecture first (CALM)* in `AGENTS.md` applies before anything below is written: model the node, its relationships (to the orchestrator, the LLM provider, the external systems it calls, its runtime) and the controls on them (the bearer token, the internal service key, the prompt-injection guard), validate, render and get the user's approval.


## 2. Maven module

- Add the module to `<modules>` of the parent `pom.xml`.
- Model `pom.xml` on the reference module's: parent reference, `agent-core` dependency (plus its `test-jar` for the test doubles), Avaje Inject with its generator, the shade plugin with `<main.class>` naming the module's server class. Declare the dependencies as `JAVA_GUIDELINES.md` § 15 requires.

## 3. Configuration

- The configuration extends `org.quaia.core.AgentConfig`, is a `@Singleton`, and loads every setting of its own in its constructor with `loadProperty(...)`/`loadPropertyAsInteger(...)`, giving a property key, an environment variable and a default; a setting more than one module reads is a record of `org.quaia.core.config` that `AgentConfig` reads instead. An execution agent mirrors `ApiTestAgentConfig`. A QuAIA agent passes its `AgentConfig.AgentVariables` to the super constructor, as `IncidentCreationAgentConfig` does with `AgentVariables.of("INCIDENT_CREATION")`, so its version, prompt version and model settings are read under its own variables (`INCIDENT_CREATION_AGENT_VERSION`, `INCIDENT_CREATION_AGENT_PROMPT_VERSION`). A service mirrors `PromptGuardConfig`.
- Every sub-agent gets its model name, model provider and prompt version as settings.
- Default the values in `src/main/resources/config.properties`, starting from the reference module's: a `port` no other agent or service uses, `agent.version=1.0.0` and `otel.service.name` with the module's name. Every module's `logback.xml` includes `agent_core`'s `logback-structured.xml`, the one log layout of every agent and service.

## 4. Result record

The reusable types are in `org.quaia.core.dto` (e.g. `VerificationExecutionResult`, `EmptyExecutionResult`, and the results QuAIA's orchestrator reads, such as `TestCaseDesignResult`). A new record is modelled on `VerificationExecutionResult`, including its static `@Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)` method with the `@P(FINAL_RESULT_PARAM_DESCRIPTION)` parameter, which the LLM calls to end the execution. A record that only one agent returns is nested in that agent's interface, with the records it is built from (*Files and nesting* of `JAVA_GUIDELINES.md`); a record that several agents or modules share, or that the orchestrator reads, gets a file of its own in `org.quaia.core.dto`.

## 5. Agent interface and system prompt

- Model the interface on `agents/ApiTestStepActionAgent`: one method annotated with `@UserMessage`, using `{{variable}}` placeholders bound by `@V("variable")` parameters, or, for a QuAIA agent whose message is built from sections, `@UserMessage List<Content>` from `MarkdownSections#userMessageContents` as `agents/IncidentCreationAgent` does. `getAgentTaskDescription()` is used in logs.
- Put the system prompt in `src/main/resources/prompt_templates/system/agents/<agent path>/v1.0.0/<prompt>.md`: the task as a numbered sequence, the tools described by purpose and no names from the code (*Project conventions* in `AGENTS.md`), and what to return when a tool fails or information is missing. A QuAIA agent's prompt never mentions the activity tool: `mainAgentSetup` adds it with its instruction.

## 6. Tools

- Model tool classes on `tools/ApiRequestTools` (a QuAIA agent: `tools/IncidentTools`); mark optional parameters with `@P(required = false)`.
- Wrap unexpected exceptions with `rethrowAsToolException(e, "<operation>")`.
- Reuse the shared tools and clients of `agent_core` (`TestContextDataTools`, `AtlassianMcpTools`, `TestManagementClient`, `VectorSearch`, `JiraRestClient`) instead of re-implementing them; an external system none of them reaches gets its client in `agent_core`'s `clients`, on `HttpCalls`.

## 7. Agent wiring

- An execution agent's sub-agents are created per request. Model the wiring on `ApiAgentsBeanFactory`: a package-private `@Factory` annotated with the module's request scope, one `@Bean` method per agent that builds it with `AiServices.builder(...)`, `chatModel(modelFactory.getModel(...).chatModel())`, `systemMessageProvider(_ -> prompt)` with `PromptUtils.loadSystemPrompt(...)`, `toolProvider(new InheritanceAwareToolProvider<>(List.of(tools...), ResultType.class))`, `toolExecutionErrorHandler(new DefaultToolErrorHandler(config.getActionRetryPolicy()))` and `maxToolCallingRoundTrips(config.budgets().toolCallsBudget())`. For a new module, create the request scope annotation, the request scope factory and `package-info.java` as in `ApiAgentRequestScope`, `ApiAgentRequestScopeFactory` and `api_test_execution_agent/src/main/java/org/quaia/package-info.java`. The `<Name>AgentRequestModule` is generated by the Avaje Inject annotation processor.
- A QuAIA agent builds its main agent and its sub-agents in its executor through `AgentTaskExecutor` (`runMainAgent` with a `MainAgentRun`, `subAgent(...)` per sub-agent operation), which applies the agent defaults, the budgets and the prompt guard; its bean factory (`RequirementsReviewBeanFactory`) provides only the shared clients it needs.

## 8. Orchestration agent or main agent run

- An execution agent: model `<Name>TestAgent` on `ApiTestAgent`: request-scoped, constructor injection of the configuration, `TestExecutionContext`, `LogCapture` and a `Provider<...>` per sub-agent. It takes the test case the executor extracted, runs preconditions and steps, emits progress through the context's event emitter and returns a `TestExecutionResult` that keeps the shared status contract.
- A QuAIA agent: its executor's `run(TaskRequest)` reads the task's input, runs the main agent with `runMainAgent` and returns the result record, as `IncidentTaskExecutor` does; work it hands to other threads runs in the task's `TaskContext`.

## 9. A2A executor, agent card and server

- An execution agent: `a2a/<Name>AgentExecutor` extends `AbstractAgentExecutor` and implements `executeTestCase(String, StreamingEventEmitter)` by opening a request scope in try-with-resources and delegating to the orchestration agent, as `ApiAgentExecutor` does.
- A QuAIA agent: `a2a/<Name>TaskExecutor` extends `AgentTaskExecutor<ResultType>` (or `ConcurrentTaskExecutor` for several tasks at once), as `IncidentTaskExecutor` does.
- The card: `<Name>AgentCardFactory`, an Avaje `@Factory`, builds it with `AgentCardProducer#agentCard` of `agent_core` from the agent's name and `AgentSkillDeclaration` (a skill with a stable `id`; the sub-agent lines of `AgentCardProducer#subAgentLines`), as `IncidentAgentCardFactory` does. The orchestrator's routing model selects the agent by this card.
- The server: its `main` calls `AbstractServer.run()`, as `IncidentCreationServer` does.
- **Service**: the server class is a `@Singleton` that starts its routes on `JavalinAppFactory#create`, with `serveHealth`, `guarded` routes behind the internal service key (`InboundCredentialCheck`) and request bodies read with `requestBody`, and its `main` calls `AbstractServer.launch()`, as `PromptGuardServer` does; the shared failure answers of `JavalinAppFactory` are used, never answers of its own.

## 10. Deployment

Every module gets `deployment/Dockerfile.cloud`, built from the shaded jar, as the reference module has it. A deployable module is added to the Maven build and the image steps of `cloudbuild-images.yaml`, which build and push the images, tagged with the commit they are built from, under the name of its workload, and as a workload of `deploy/manifest.yaml` with `image: commit`, its `kind`, `selection`, `agent`, `required` settings, `env`, `secrets` and `deployment` block, a `ManifestSettingsTest` like the API agent's that generates its settings list `deploy/settings/<workload>.txt` (`-Dmanifest.settings.write=true`) and checks it, mirroring the API agent's entry; the deployment entry point `deploy/deploy.py` deploys it through the provider of the environment (*Cloud Deployment* in the root README). A new workload kind or deployment property is also turned into the provider's options in `deploy/providers/gcp/apply.py`. The orchestrator finds a new agent by its host and port (`AGENT_DISCOVERY_PORTS` and `AGENT_DISCOVERY_HOSTS`).


## 11. Unit tests

Write the tests with the `writing-unit-tests` skill. Mirror the reference module's tests: configuration (`ApiTestAgentConfigTest`, `IncidentCreationAgentConfigTest`), orchestration (`ApiTestAgentTest`) or executor (`a2a/ApiAgentExecutorTest`, `a2a/IncidentTaskExecutorTest`), agent card (`a2a/ApiAgentCardFactoryTest`, `IncidentAgentCardFactoryTest`), agent interfaces (`agents/AgentsInterfacesTest`), every tool class (`tools/ApiRequestToolsTest`, `tools/IncidentToolsTest`) and the log layout (`StructuredLoggingConfigurationTest`).

## 12. Integration tests

- **Integration tests** where the plan decides they are worthwhile, with the `writing-integration-tests` skill: `integration/<Name>IntegrationTest`, tagged `@Tag("integration")`, that starts the module from its real bean scope (or, for an execution agent, drives the real orchestration agent) with the scripted `FakeChatModel` of `agent_core`'s test-jar and mocks only the external boundaries with the WireMock doubles of that test-jar, plus `src/test/resources/junit-platform.properties` disabling parallel execution as in the other modules. Model it on `IncidentAgentA2aIntegrationTest` (QuAIA agent), `ApiAgentA2aIntegrationTest` (execution agent over A2A) or `PromptGuardIntegrationTest` (service).

## 13. Documentation

- Write the module's `README.md` (overview, key classes, configuration, agents, tools, tests, deployment) and update the root `README.md` (project structure, module overview, dependency diagram, test suites, deployment) and the module list of *Project* in `AGENTS.md`.
- When this completes every item of the agent's plan, move what the plan records that is still needed into these READMEs and move the plan file into `plans/done/` (*Working with the user* in `AGENTS.md`).
- Add an IntelliJ IDEA run configuration for the server's main class to the local `.run/` folder and to the compound `All Services`.

## 14. Build and start locally

```bash
mvn clean package -pl <module> -am -DskipTests
java -jar <module>/target/<artifact>-<version>.jar
```

An agent's card must be served at `http://localhost:<port>/.well-known/agent-card.json`, a service's health at `http://localhost:<port>/health`.
