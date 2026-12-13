## Project

QuAIA™ (Quality Assurance with Intelligent Agents): its orchestrator, A2A agents and services and the UI and API test execution agents, in one multi-module Maven project built on LangChain4j, Avaje Inject, Javalin and the A2A Java SDK.

* Modules:
    - `agent_core`: the shared server, the A2A executors (`AbstractAgentExecutor` for test case execution, `AgentTaskExecutor` for one structured result per task), agent and tool base types, configuration, budget management, structured logging, prompt loading, the agent card builder and the clients of every external system (`clients`); its test-jar holds the test doubles every module reuses.
    - `knowledge_graph_core`: the knowledge graph model, the procedure, phrase and query-support repositories and the embedding service shared by the agents that read the graph; it runs no Avaje processor, and each agent wires its components with `@Component.Import` and supplies a `KnowledgeGraphConfig` and a `Neo4jRepositorySupport.GraphSchemaGuard`.
    - Execution agents: `ui_test_execution_agent`, `api_test_execution_agent`, which execute a test case and answer with its `TestCaseRun`.
    - QuAIA agents: `requirements_review_agent`, `test_case_design_agent` (runs the test case generation, review and classification agents in process) and `incident_creation_agent`.
    - Services that are no agent: `orchestrator` (Jira webhooks, workflows, agent discovery and routing, delegation between agents, the dashboard's backend; the dashboard UI is in `orchestrator/ui`), `rag_sync` (the sync job's runner and the local sync service), `prompt_guard_service`, `embedding_service`, `document_conversion_service` (office documents to PDF, workbooks to Markdown, PDFs to page images, with LibreOffice and PDFBox).
* In a module, agents are in `src/main/java/org/quaia/agents/`, tools in `tools/`, A2A executors and agent cards in `a2a/`, Avaje Inject factories in the `*BeanFactory` classes, configuration in the `*Config` classes and `config.properties`, prompts in `src/main/resources/prompt_templates/system/agents/<agent path>/v<MAJOR.MINOR.PATCH>/`, the UI agent's knowledge graph in `knowledge_graph/` (its schema migrations stay there). The orchestrator keeps discovery, registry, routing and dispatch in `agents/`, its workflows in `workflows/`, the dashboard's backend in `dashboard/`, the delegation endpoint in `a2a/` and the test reports in `reporting/`. The architecture model is in `calm/`.
* The language guidelines are [JAVA_GUIDELINES.md](JAVA_GUIDELINES.md): follow them in every Java change and check them in every review. Project skills are in `.agents/skills/`.
* Local development is on Windows 11 in IntelliJ IDEA, with a run configuration per service and the compound `All Services` in the git-ignored `.run/`; CI (`.github/workflows/`) runs on ubuntu-latest.

## Commands

Run from the repository root. The `windows` Maven profile, which selects the UI agent's native OpenCV/JavaCV libraries, is active by default; on Linux add `-P linux` to every Maven command.

* Build and unit tests of all modules (the integration tests and the on-request suites are excluded): `mvn clean test` (the reactor resolves the modules from their `target/`; `install` only packages and copies them to `~/.m2`, which no test needs)
* Unit tests of the modules that the uncommitted changes affect and of their dependents, the default while implementing or fixing (*Targeted Test Runs* in `README.md`, which also lists the tests that read other modules' files): `mvn test -P targeted-tests`; of named modules and their dependents: `mvn test -P targeted-tests -pl <modules> -am -amd`.
* Unit tests: `mvn test`; one module: `mvn test -pl <module> -am`; one class: `mvn test -pl <module> -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=<TestClass>` (one method: `-Dtest=<TestClass>#<method>`).
* License headers: `mvn license:check`; `mvn license:format` adds the missing ones.
* Executable jar of a service: `mvn clean package -pl <module> -am -DskipTests`, started with `java -jar <module>/target/<artifact>-<version>.jar`; its agent card (`/.well-known/agent-card.json`) or health route answers once it is up.
* Dashboard UI (`orchestrator/ui`, Node.js 24 with npm 11.10+): install with `npm --prefix orchestrator/ui ci`, then `npm --prefix orchestrator/ui run lint` (zero warnings), `run build` (type-check and bundle) and `run test` (Vitest); `run dev` needs `ORCHESTRATOR_PORT` for its `/api` proxy.
* CALM validation; a clean run prints `No issues found.` and exits `0`:
  ```bash
  npx -y @finos/calm-cli@1.60.1 validate -p calm/patterns/execution-agents.pattern.json -a calm/architecture/execution-agents.arch.json -u calm/url-mapping.json --strict -f pretty
  ```
* CALM rendering; the diagram is in `docs/index.md` of the output:
  ```bash
  npx -y @finos/calm-cli@1.60.1 docify -a calm/architecture/execution-agents.arch.json -o <directory outside the repository>
  ```
* Integration tests: see *Integration tests*.

## Project conventions

* Result records reuse a type from `org.quaia.core.dto` when one fits; otherwise they implement `FinalResult`, carry `@Description` on the record and on every component, and provide the static `@Tool` method that the LLM calls to return the result.
* Agent interfaces extend `GenericAiAgent`, bind their `@UserMessage` placeholders with `@V`, return `Result<String>` and implement `getAgentTaskDescription()`. Callers run them through `executeWithRetry(...)` or `executeAndGetResult(...)`, which handle budget checks, retries and result extraction, and never reimplement those.
* A QuAIA agent that answers one task at a time with one structured result (requirements review, test case design, incident creation): its executor extends `AgentTaskExecutor` and builds the main agent from `mainAgentSetup` (the activity tool, its prompt instruction and the task's tool-call limit), its configuration extends `AgentConfig` with its `AgentConfig.AgentVariables` (its version, prompt version and model settings), and its card is built by `AgentCardProducer#agentCard` from its `CardDeclaration`. An agent that runs several tasks at once extends `ConcurrentTaskExecutor` instead. Work a task hands to other threads runs in its `TaskContext`, and every agent sends the task's usage to the caller as the `agentUsage` artifact (`TaskTokenUsage`).
* One logic: a concern that more than one agent or service has lives once in `agent_core` (the clients of the external systems on `HttpCalls`, the prompt guard, the card builder, the failure answers of `JavalinAppFactory`, the log layout of `logback-structured.xml`), and every agent and service uses it and only configures or extends it.
* Agent and code apart: code changes what an agent's model produced (adds to, removes from, reorders, rewords or merges its findings, test cases, bugs, labels or verdicts) only where the user has explicitly decided it: ask the user before writing such a step, before keeping one you find, and whenever it is unclear whether a step is one. Every approved step is listed with the output it changes and its reason in its module's `code_steps.md`, logs a warning whenever it removes or rewrites something the model wrote (never a silent filter), and is covered by tests. Every other rule the output must follow belongs in the agent's prompt, and an answer that breaks one goes back to the model or ends the task with an error. Carrying the output is no such step: rendering the model's fields into the delivered format, adding framing that is visibly the system's own (a title, the reviewed focus areas, a no-findings line, a note on a failed part) and splitting a delivery that exceeds a size limit.
* Tool classes extend `AbstractTools`, with one focused operation per `@Tool` method, a precise description and `@P` on every parameter. A recoverable failure throws `ToolExecutionException` with an `ToolExecutionException.ErrorCategory`; `DefaultToolErrorHandler` turns it into a retry or an error, so tools have no retry loops of their own.
* MCP tools: an agent picks the tools of an MCP server by name (its allowlist) and nothing else. No code of an agent or service reads, sets or changes the arguments or results of a particular MCP tool: their calls pass only through the shared code of `agent_core` that treats every tool alike (`AtlassianMcpTools` with its sessions, timeouts and the protocol's result format; the budgets, error handling and retries of every agent tool), and whether a call is repeated after a broken session depends on the tool's annotations, never on its name. What an agent needs for its own work it fetches or changes itself through its tools (MCP tools or its own), as its prompt tells it; prefer giving an agent a tool over fetching for it. Beyond the agent's own tools, code fetches data with the clients of `agent_core` only where the code itself uses it: for the input it builds for a sub-agent it starts (e.g. from a tool), for a write of its own that needs an exact value, or because a requirement forbids leaving it to the model (e.g. data the model must not see). It hands that data over in code; data a sub-agent needs never reaches it copied by a model.
* Prompts hold no names from the code: no prompt text, whether a prompt file or text that code adds to a prompt, names a tool (local or MCP), a method, a parameter, a field of a result, an enum value, a variable, a constant or a file. The tool specifications and the JSON schema of the result already give the model those names and what goes where, so a prompt leaves them out, and only where the prompt really needs one does it refer to it by its purpose (e.g. "the tool that creates a Jira issue", "a comment about the missing information", "a major finding").
* An execution agent's sub-agents are request-scoped and injected through `Provider`s. A QuAIA agent's executor is a singleton that builds its sub-agents once, so they hold no per-request state: each task's state comes from its `TaskRequest` and its `TaskContext`. No agent state leaks between requests.
* The shared status contract: `FAILED` only for failed verifications, `ERROR` for execution errors and precondition failures.
* Every orchestrator workflow route is in the API-key list of `OrchestratorServer`, and a workflow failure is recorded for the dashboard and answered through `ErrorRecorder#fail`.
* Untrusted input (test case text, HTTP responses, screen content, LLM output and the arguments an LLM chooses for a tool) is clearly delimited in prompts and validated before it is used as a URL, path, query or command: URLs are allow-listed, file paths confined (`JAVA_GUIDELINES.md` § 11). Untrusted text that reaches the model of a QuAIA agent is screened by the prompt guard (`PROMPT_INJECTION_CHECK_ENABLED`).
* New settings are loaded in the module's `*Config` class (a shared one in its record of `org.quaia.core.config`) with a property key and an environment variable, defaulted in its `config.properties` (a shared one in `agent-core.properties`) documented in the module's `README.md` (a shared one in the root `README.md`) and appear on the workload's generated settings list `deploy/settings/<workload>.txt`, which the CI system's overrides go by: rewrite the lists with `mvn test -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ManifestSettingsTest -Dmanifest.settings.write=true` (the module's `ManifestSettingsTest` fails on a stale list and on a secret that `deploy/manifest.yaml` does not declare under `secrets`). Property keys use lowercase dot-separated names (e.g. `api.request.timeout.millis`), environment variables SCREAMING_SNAKE_CASE (e.g. `API_REQUEST_TIMEOUT_MILLIS`).

## Unit tests

The test rules are in `JAVA_GUIDELINES.md` § 13. The project's specifics, and the failures that show they were broken:

* Every test and lifecycle method fails after JUnit's default timeout, the `test.timeout` property of the root POM (30 s), with `TimeoutException: ... timed out after ...`: find why it is slow or hangs instead of raising the limit. Only a test that is long by design (an on-request suite such as the retrieval or corpus checks) gets its own `@Timeout`.

* Tests tagged `integration`, `retrieval` or `corpus` are excluded from the default run (`test.excluded.groups` of the root POM and of the modules that add their own); they are the integration tests (*Test suites*), the retrieval check and the prompt guard's corpus check, not unit tests.
* Strict stubbing of `MockitoExtension` fails a test with `UnnecessaryStubbingException` or `PotentialStubbingProblem`: remove the unused stub, fix its argument, or make that one stub `lenient()`. A `NullPointerException` on a `@Mock` field means the mocks are not initialised.
* A `MockedStatic` that is not closed fails later tests in the same thread with "static mocking is already registered in the current thread".
* `BudgetManager`, static mocks, system properties and singletons are shared state: mock them, or reset them in `@BeforeEach`/`@AfterEach`. A test that passes alone but fails in the module run has leaked one of them. Code that counts usage or runs in a `TaskContext` gets one real `BudgetManager` per test.
* A test builds a configuration from an environment map (`TestAgentConfigs#environment` of `agent_core`'s test-jar), never from real environment variables or a reader override.
* The JDK warning "Final field ... has been mutated reflectively" means a test sets a final field by reflection (`JAVA_GUIDELINES.md` § 2); pass the test double through the constructor instead.
* The boundaries to mock are the LangChain4j agent interfaces (returning `Result` or `OperationExecutionResult` objects) or the chat model (the scripted `FakeChatModel` of `agent_core`'s test-jar), Neo4j repositories, the embedding model, HTTP targets (a local WireMock server, never a real endpoint: the doubles of `agent_core`'s test-jar on `WireMockDouble` stand for the Atlassian MCP server, Jira, Zephyr, Xray, Confluence, Microsoft Graph, Qdrant, the embedding, prompt guard and document conversion services and other A2A agents), and the screen, mouse, keyboard and operator prompts (`UiCommonUtils`, `Robot`, `OperatorPrompts`). Unit tests run headless and never wait for user input; a slow test, a real network call or a `HeadlessException` means a boundary is not mocked.

## Versioning

**Version freeze (temporary, until the user lifts it by removing this paragraph):** no change bumps any version. Every `agent.version`, every `<agent>.prompt.version` default, and every `version` in `deploy/manifest.yaml` stay at `1.0.0` (`v1.0.0` for prompts): a changed prompt is edited in place in its `v1.0.0` directory, no new version directory is created, and a new agent, service or prompt starts at `1.0.0` or `v1.0.0`. The bump rules below are suspended while the freeze lasts, and so is every step of a skill that adds, requires or reports a bump.

Every agent and service module carries its version in the `agent.version` property of its `config.properties` (`MAJOR.MINOR.PATCH`), which the requirements review, test case design and incident creation agents and the orchestrator read under their `<NAME>_VERSION` variable (the version variable of their `AgentConfig.AgentVariables`, e.g. `INCIDENT_CREATION_AGENT_VERSION` or `ORCHESTRATOR_VERSION`) and every other agent and service under `AGENT_VERSION`; an agent's card advertises it. Every sub-agent prompt is versioned by its directory, `prompt_templates/system/agents/<agent path>/v<MAJOR.MINOR.PATCH>/`, and selected by the `<agent>.prompt.version` default in the module's `config.properties`. A change that alters the logic of an agent or service (its prompts, tools, workflow, routing, output content or integration behaviour) bumps the affected version in the same change: a changed prompt gets a new version directory with the new text (the old one stays) and the new default in `config.properties`; any other logic change bumps `agent.version`, together with the `version` of its service in the deployment manifest where the service has one, which a deployment reports instead of the default. An agent run in process by another one bumps that one too.

* **PATCH** for a fix or an internal change that keeps the observable behaviour and the contract.
* **MINOR** for a backwards-compatible change of behaviour or a new capability (a new tool, a changed prompt, a new workflow step or route, changed output content).
* **MAJOR** for an incompatible change (a changed result record, skill, request contract, A2A endpoint or route).

A change that touches none of their logic (documentation, tests, tooling, a shared helper refactored without a behaviour change) bumps nothing. A new agent or service starts at `1.0.0`, a new prompt at `v1.0.0`.

## Architecture first (CALM)

The architecture is modelled with the FINOS CALM standard under `calm/` and checked by the `Architecture (CALM)` job of the Build workflow (`.github/workflows/build.yml`). `calm/architecture/execution-agents.arch.json` holds the agents, services, external systems, databases, runtimes and the operator (`nodes`), their integration edges (`relationships`) and their security `controls` (authentication, credential scope, prompt-injection protection, job invocation, rate limiting), whose requirement schemas are in `calm/controls/requirements/` and resolve offline through `calm/url-mapping.json`; `calm/patterns/execution-agents.pattern.json` requires every node and relationship of the architecture, so the two files stay in lockstep, including the `minItems`/`maxItems` counts. *Architecture model (CALM)* in `README.md` explains the design decisions. The CALM CLI is a Node.js 24+ tool run with `npx`, never a dependency in a `pom.xml`.

An architecture change adds, removes or renames an agent, a service, an external system, a runtime or an integration edge (e.g. a new agent module, a new outbound integration), or adds, removes or changes a security control. In-process changes (a helper, a prompt, a setting, a new route over existing edges) are not architecture changes. It is modelled and approved before anything is implemented:

1. Update both CALM files, mirroring the existing nodes, relationships and controls and adjusting the item counts.
2. Validate them (*Commands*).
3. When the change is more than a single edge, render the documentation outside the repository (*Commands*) and show the user the diagram and the pages of the changed nodes and relationships.
4. Present the change to the user - what changes in the model and why, the validation result and the diagram - and get their explicit approval.
5. Record the approval in the *Architecture* section of the plan, which lists the changed elements, with the line `CALM updated, validated and approved by the user on <date>`. A plan that names an architecture change without that line is not ready to be implemented.
6. Only then implement; the updated CALM files stay in the working tree as part of the change. A CALM update bolted on after the implementation does not count.

## Test suites

| Layer | Tag | Lives in | Side | Written from |
|-------|-----|----------|------|--------------|
| Unit | none | each module's `src/test` | implementation | the code |
| Integration | `integration` | each module's `src/test/java/.../integration/` | implementation | the code, where the plan decides it is worthwhile |

* The default build runs only the unit tests. The Build workflow (`.github/workflows/build.yml`) runs by hand in a private repository and on every pull request in a public one, with a checkbox per group of jobs when it runs by hand: its `integration` job runs the integration tests.
* **Targeted runs**: while a change is implemented or fixed, run only the tests it affects (*Targeted Test Runs* in `README.md`): the unit and integration tests of the changed modules and their dependents. Every layer runs only through the Build workflow or the user's explicit request.
* A change that adds no observable behaviour (e.g. an internal refactor) needs no new integration test; say so explicitly instead of skipping it silently.

### Integration tests

Grey box, in the test JVM: an agent or service starts from its real bean scope, the external systems are the recording WireMock doubles of `agent_core`'s test-jar, the models are scripted (`FakeChatModel`), the screen is mocked (`MockedStatic`), and the orchestrator's tests find A2A agent doubles (`A2aAgentDouble`) on consecutive ports. They are written with the code where the risk of a change lies in internal wiring that unit tests can't see and that would otherwise only show at deployment: the tool sequence the model's answers drive, the bean scope with its real configuration, retries and budgets across components, concurrency of an agent's tasks, an A2A executor with its agent (`writing-integration-tests`).

* **New external boundary**: a test double for it next to the existing ones (e.g. a WireMock double on `WireMockDouble` in `agent_core`'s test-jar).
* **New or changed LLM call** (a new agent, sub-agent, tool or result record, or a changed tool sequence): its scripted answer in the integration test's `FakeChatModel`.
* The whole run stays within 15 minutes. It makes no model calls, so an agent may run it locally as part of its own verification, for the affected modules only (on Linux it needs a display, e.g. `xvfb-run -a`):
  ```bash
  mvn -B test -P <windows|linux>,targeted-tests -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true
  ```

## Simplicity first

Everything an agent produces for this project starts from the simplest version that fully meets the request: a plan, a design, code, a test, a story, a review finding, a recommendation, a question, a report. Complexity that nothing needs costs code, tests, review rounds and the user's attention, and a problem that has not occurred is solved better once it occurs and its real shape is known.

* **One test for every addition** (a component, a setting, a handled case, a finding, a question, a paragraph of a report): what needs it? The request, a criterion of the story, a rule of this project or a case that really occurs. When you cannot name one, leave the addition out.
* **A case really occurs** when the story names it, or when a caller in this code, a user, the data, a model or an external system can produce it in normal operation: an error answer, a timeout, an empty or malformed result, two tasks at once where the component runs several. It does not really occur when internal code or the framework already rules it out (a value that is never `null`, input that a caller has validated), when it takes several unlikely events at once, or when it belongs to a requirement nobody has asked for.
* **A case that does not really occur** gets no code, no test, no question and no discussion. When it would be costly if it did happen (lost data, a wrong result that nobody notices), name it in one line, under *Found* of the report or as a `[LOW]` finding, and let the user decide.
* **Security is the exception**: an attacker picks the unlikely case on purpose. Raise every way in which untrusted input, a secret, a permission or an outbound call could be misused, however unlikely it looks, with the simplest control that closes it.
* **Simple never means less than required**: this rule removes what goes beyond the request, not what the request, the story's criteria or the rules of this project require (this file, `JAVA_GUIDELINES.md` and the skills: the tests of each layer, the security controls, the *Verification pass*, the *Definition of done*). Do what they require, in the simplest way that does it.
* **Choosing**: of two ways that meet the request, take the one with less code, fewer parts and fewer new concepts, and when the more complex one wins, say why in one line. Decide a detail that the story leaves open with the simplest behaviour that fits it, and record that as an assumption.
* **Questions and reports**: ask the user only what blocks the work or would change it materially, in as few questions as cover it: one broad question with a recommendation instead of several narrow ones. Tell the user what they must decide, what changed and what they need in order to trust it, and leave out the analysis behind it unless they ask.

## Working with the user

* Before implementing a task, present a short plan: what will be implemented and how, as numbered steps with their checks (`1. <step> → verify: <check>`), not every individual change. Wait for the user's confirmation, then carry out the plan without asking them to confirm individual changes.
* When the user or an instruction asks for a plan (an implementation plan, a TO-DO list or similar), write it straight to an .MD file in the `plans` folder and reply with only its path and a short summary; never print the plan in the conversation; make it comprehensive, visually well structured and easy to read.
* When a change touches several modules, keep its TO-DO list in an .MD file in the `plans` folder, tick items as you finish them and add what you discover. After a context compaction, re-read that file instead of relying on the conversation.
* A plan in the `plans` folder (an implementation plan, a TO-DO list or any other plan) stays in `plans` only while work on it is open. Once every one of its items is done, move what it records that is still needed (decisions and their reasons, measured results, known limits, settings) into `README.md`, the module READMEs or the other documentation it belongs to, then move the plan file into `plans/done/`, so `plans` holds only open work and the finished plans stay available for reference. A plan with an open item stays in `plans`.
* Once the plan is confirmed, work until the *Definition of done* is met. Put status notes in the same message as your next action. Never end a turn with a summary that announces the next step without taking it, an offer to continue, or a list of decisions that don't block the work.
* Stop and ask the user only when you can't continue without them, when two readings of the request would lead to materially different work, when an architecture change needs their approval (*Architecture first (CALM)*), before spawning a subagent (*Subagents*), or before anything destructive or outward-facing: deleting files you didn't create, pushing, creating or changing cloud resources, or changing anything outside this repository. Make routine judgement calls yourself.

## Git

* The main branch is the default branch of the target repository (`main` today). Commit only when the user asks. Commit messages and pull request titles follow Conventional Commits (`feat`, `fix`, `refactor`, `test`, `docs`, `chore`) and stay under 72 characters.
* **Never push** anything to the remote repository (any `git push`, including force-pushes, tags and pushes run by a skill or script) without the user's explicit consent to that specific push in the current conversation. A request to commit, an approved plan, auto mode or consent given for an earlier push is not consent; when in doubt, ask and wait.
* **Target repository**: a checkout may point to another repository than the one it was cloned from (e.g. a fork), so no skill, script or command hard-codes a remote, repository, owner or base branch. Before every push and every `gh` command, resolve the target from the current git configuration, the way `git push` itself does:
    - `<remote>`: the first set of `git config branch.<branch>.pushRemote`, `git config remote.pushDefault` and `git config branch.<branch>.remote`; when none is set, the only remote that `git remote` lists. When there are several remotes and none is set, ask the user.
    - `<owner/repo>`, its visibility and `<base>` (its default branch): `gh repo view "$(git remote get-url --push <remote>)" --json nameWithOwner,visibility,defaultBranchRef`.
    - Push with `git push -u <remote> HEAD`, fetch from `<remote>`, and pass `--repo <owner/repo>` to every `gh` command (`repos/<owner/repo>/...` in `gh api`). Without it, `gh` picks its own repository (`GH_REPO`, `gh repo set-default`), which can be another one than the push target.
    - When asking for consent to push, open a pull request or post a review, show the user `<remote>`, its URL, `<owner/repo>` and its visibility (`PUBLIC` or `PRIVATE`).

## Subagents

* Never start a subagent without the user's explicit consent to that specific spawn, unless a project skill starts it as part of its procedure. If the user doesn't consent, do the work yourself.
* When asking, propose a model and effort for each subagent and whether it forks this conversation or starts with a fresh context, and always offer "no subagents". Spawn exactly what is approved; any extra spawn or resume needs a new approval. If something can't be set per subagent, say so.
* Keep the usage low: the cheapest sufficient model and the effort the task needs, a self-contained prompt with the files and facts already known, a short capped result, a fork when it needs most of the conversation. A subagent never redoes the work of the main agent.

## Coding rules

* Before implementing, state your assumptions. If a simpler approach exists, say so, and push back when warranted.
* Keep the implementation simple and short: no features beyond the request, no abstractions for single-use code, no "flexibility" or "configurability" that wasn't requested, no error handling for impossible scenarios. If you write 200 lines and it could be 50, rewrite it.
* Minimal never means dropping input validation at trust boundaries, error handling that prevents data loss in a case that really occurs (*Simplicity first*), security controls, or anything explicitly requested. Between two equally small solutions, take the one that is correct on edge cases.
* Every line you change traces directly to the request. Don't improve, refactor or reformat code you don't otherwise change, and match the existing style even if you'd do it differently. Mention unrelated dead code instead of deleting it; the code you write or change leaves nothing redundant behind.
* Before changing code, read every file the change touches and trace the real flow end to end: a small diff in the wrong place is a second bug. Fix a bug at its root: find every caller of the function first, and prefer one fix in the shared code to a guard in each caller.
* Never duplicate existing functionality: reuse it, and if it can't be reused directly, extract it (inheritance or composition) and reuse it.
* Turn tasks into verifiable goals: "add validation" means tests for invalid inputs that then pass, "fix the bug" a test that reproduces it and then passes, "refactor" tests that pass before and after. Never skip, disable (`xfail`, `@Disabled`), delete or weaken a test or an assertion to get a green run.
* When you deliberately choose a simpler solution with a known limit, state the limit and the upgrade path in your summary and in the PR description, not as a code comment.
* Never trust user-supplied data: validate and sanitize every input from outside (requests, webhooks, tool arguments, LLM output) against injection. Secrets come only from environment variables or a secrets manager, never from the source code.
* Never hard-wrap Markdown or any other text file you create or edit: a paragraph, a list item or a table row is one line, however long. This applies to every generated file, including plans, skills, prompts and documentation.

## Comments and docstrings

The code must be self-explanatory: names, types and structure carry the meaning, and a comment is the exception, never the norm. This applies to every file (source, tests, scripts, prompts, templates); the language guidelines fix the syntax.

* A function or method doc comment is one sentence; a class, type, module or package doc comment is at most two sentences. A unit whose name and signature already say what it does gets none.
* Parameter, return and exception sections appear only where a name and its type don't already say it. Texts that the LLM reads as a tool specification (the docstring of a tool an LLM calls, `@Tool`, `@P` and `@Description` texts) always stay complete and precise.
* An inline comment states a non-obvious *why* - a constraint, a workaround, a decision. It never restates *what* the code does and never records history (no plan, work-stream, ticket or "previously" references). Before writing one, try to make the code say it with a better name, a smaller function or an explicit type.
* In the code you change, remove comments and doc comments that violate this rule; leave untouched code as it is.

## Changing agent instructions

Agents execute the skills (`.agents/skills/`, which `.claude/skills` links to) with their resources, templates and role files, the sub-agent prompts, `AGENTS.md` and `JAVA_GUIDELINES.md`. Trace a change to them like a change to a shared function, and list what you will check before the first edit:

* **Readers**: find every file that reads, reuses or names the text you change by searching for its file name, section name and key terms, and decide what the change means for each. For example, the skills cite sections of `AGENTS.md` by name. A fix goes to every place that needs it, not only to the one where the problem showed.
* **Modes and order**: walk the change through every mode, phase and round it runs in (the first and the later rounds, a resumed run) and through the order in which the files it names come to exist.
* **Literal reading**: read each new sentence the way an agent without your intent would read it and act on it. Where a reading could discard work or reach outside the repository, name the safe way (an edit, never `git checkout`, `stash` or `reset`, since the working tree may hold uncommitted work). Check every assumption against the project, e.g. when the Build workflow runs (by hand in a private repository, also on every pull request in a public one).
* **After the edits**: re-read each changed file whole for duplicated or contradicting instructions, and report as verified only what you traced; a search showing that the new text exists proves only that it exists. Then run the *Verification pass* over every claim the new text makes about other files, sections, phases and modes.

## Research

Search the web before relying on memory for anything version-sensitive: a library, API or tool you're about to use or upgrade, its flags, an error you don't recognise. Read the most relevant result pages in full with `curl` (`curl.exe` in PowerShell), because the built-in fetch tool returns a summary written by a small model that can drop details crucial to the task. Mark anything you couldn't confirm and say where you looked.

## Context budget

Every turn re-reads the whole context, so its size is the cost:

* Read a file over about 300 lines with search and ranged reads, not whole; never print several files at once; don't re-read a file after editing it.
* Redirect long test or build output to a log file and read only its summary and its failure blocks.

## Temporary files and clean-up

Temporary files - scratch scripts, drafts, PR descriptions, review JSON, copies made for a check - go outside the repository, into the scratchpad directory when there is one. Before reporting a task as done, clean up everything you created temporarily, without being asked: stop the stacks and services you started, remove their containers, networks and volumes and any temporary cloud resources (VMs, disks, firewall rules, tunnels), and delete every file that isn't part of the deliverable. Nothing stays running or lying around "in case it's needed later".

## Verification pass

Before you report work to the user as done (a change, a plan, a review, a diagnosis, a test result), check what it states instead of re-reading it in the hope of noticing something.

* **Claims**: list every statement the work makes about something outside the text you wrote: what another file, section, phase, command, field or setting says or does; that a path, class, method, key or section exists; what a command returned. A claim that a build, test or tool run of this change already confirmed needs no second check (the compiler confirms that a called method exists), and your own edits need no re-read to show that they applied (an edit that fails says so).
* **Confirm each claim at its source**: open the file or section, run the command or search, and compare. A claim you can only infer is not confirmed. When one is wrong, fix the work in every place that makes the same claim.
* **Test the check first**: before a search, count or script that you have not used in this environment decides a fix, run it on a case whose answer you know.
* **Stop rule**: the first pass covers every claim; each later pass covers only what the fixes of the previous pass changed and the claims those fixes make. Stop when a pass finds nothing to fix, after three passes at most. Change only what a check has shown to be wrong: what the third pass still leaves open is reported as unverified, never changed on a guess.
* **Report**: say how many claims the pass confirmed, and name under *Found* every claim it could not confirm.

## Definition of done

A change is done when the unit and integration tests of every touched module and its dependents pass, the affected versions are bumped (*Versioning*; none during its version freeze), the CALM model covers the change (*Architecture first (CALM)*), README.md describes the changed behaviour, a plan whose items are all done is moved into `plans/done/` once its content is in the documentation (*Working with the user*), everything temporary is cleaned up, and the *Verification pass* has run over the report. Skip what doesn't apply; if you skip something that might look applicable, say why.

Finish every implementation task with a report in three short parts:

* **Blocked on me**: decisions or approvals you need from the user, or "nothing".
* **Changed**: what and where.
* **Found**: known limits of a deliberately simple solution, unrelated dead code, anything you couldn't confirm, the claims the *Verification pass* left unverified included.

