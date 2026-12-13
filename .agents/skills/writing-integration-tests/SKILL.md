---
name: writing-integration-tests
description: Writes grey-box integration tests in a module's integration package - an agent or service started in the test JVM from its real bean scope, the external systems as the WireMock doubles of agent_core's test-jar and the model as the scripted FakeChatModel - for risks in internal wiring that unit tests cannot see and that would otherwise only show in end-to-end tests or at deployment. Use when a plan decides integration tests are worthwhile, or when a change touches the tool sequence of an agent, its bean scope, budgets and retries across components, concurrency of tasks or an A2A executor with its agent.
---

# Writing Integration Tests

Integration tests belong to the implementation side, like unit tests: they are written with the code and change with it. One is written first: the test that reproduces a bug no black-box test can show, which must fail before the fix and pass after it. *Test suites* in `AGENTS.md` places them among the layers.

## When they are worthwhile

The plan names them, each with its module and the risk it covers. Typical cases: the tool sequence the model's answers drive; the bean scope with its real configuration; retries and budgets across components; concurrency of an agent's tasks; an A2A executor working with its agent; what QuAIA sends to the model (prompts, offered tools, model settings); calls between QuAIA's own services and stores; fault, latency or interruption injection. They are not worthwhile when a black-box test catches the same failure at a similar cost, or when the logic sits in one class (a unit test).

## How

1. Put the test in the module's `src/test/java/.../integration/` package as `<Subject>IntegrationTest`, tagged `@Tag("integration")`; the default build excludes the tag.
2. Start the agent or service from its real bean scope in the test JVM, reusing the existing stacks of the module (`OrchestratorStack`, `DesignAgentStack`, `RagSyncStack`) instead of wiring a new one.
3. Replace the external systems with the WireMock doubles on `WireMockDouble` of `agent_core`'s test-jar (package `org.quaia.core.integration`), the model with `FakeChatModel`, and the screen with `MockedStatic`; a new external boundary gets a double there.
4. Drive it through its real entry point (the A2A client `A2aTestClient`, a route, the executor).
5. Assert on the doubles' recorded requests, the returned result and, where that is the point, internal facts such as the tool sequence, the model requests or the budget counters, with expected values taken from the requirement or the plan, never computed by the code under test. What a test asserts about behaviour comes from the requirement or the plan, is no stricter than its source and contradicts neither.
6. Every new or changed LLM call (a new agent, sub-agent, tool or result record, or a changed tool sequence) gets its scripted answer in the test's `FakeChatModel`.
7. See the test fail once on the risk it guards: break that wiring by an edit (drop the call, reorder the steps, change the scripted answer; never with `git checkout`, `stash` or `reset`, which would also discard uncommitted work), run it, check that it fails on its assertion, and edit the code back. A test that has never failed has not shown that it detects anything.

## Verify

`mvn -B test -pl <module> -am "-Dtest.excluded.groups=" -Dgroups=integration -Djacoco.skip=true` (on Linux under `xvfb-run -a` with `-P linux`); the whole integration run stays within 15 minutes.
