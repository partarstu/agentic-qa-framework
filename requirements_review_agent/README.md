# Requirements Review Agent

## Overview

The requirements review agent reviews a Jira user story with its attachments and, when document retrieval is on, the reference documentation of the connected knowledge bases, and posts the review to the story as a comment. QuAIA's orchestrator sends it every story that a Jira webhook reports as new.

The agent runs on the shared runtime of `agent_core` (`AgentTaskExecutor`, `GenericAiAgent`, `TaskContext`, the Jira REST client and the document retrieval of the `clients` package) and adds only its own agents, tools, prompts and result record.

## How a task is served

`RequirementsReviewTaskExecutor` runs one task at a time. It hands the task's text, delimited as the review request, to `RequirementsReviewAgent`, which works through its prompt (`prompt_templates/system/agents/requirements_review/<version>/`):

1. It reads the story through the Atlassian MCP server (`jira_get_issue`), with the additional custom fields the orchestrator's instruction in the task text names.
2. It chooses one to `REQUIREMENTS_REVIEW_FOCUS_AREA_COUNT` focus areas, each a different topic of the story (the review tool sends a repeated one, ignoring case, back to the model), and, with retrieval on, one to five retrieval queries written from the story's context (its acceptance criteria, its description and its additional information), each from the words and phrases that matter most to its part, so that the documentation is found by its meaning, and never an issue key or a query built around one; and a scope only for a Confluence space or page, a SharePoint drive or folder or a document that the story explicitly references, and calls the review tool.
3. The review tool reads the story's summary, description and the values of the custom fields of `JIRA_ADDITIONAL_FIELD_IDS` (each after its display name; a field without a value is left out) over the Jira REST API. A story whose description is blank is not reviewed: the tool posts the comment `The story has no description, so it was not reviewed. Add its requirements and submit it again.` under the title, and the task succeeds.
4. Otherwise the tool downloads the attachments, appends the reference documentation that matches the queries, and runs one `FocusedReviewAgent` per focus area in parallel on that material (prompt `requirements_review_focus/<version>/`). Each returns its findings, among them a `MAJOR` finding for each attachment that the story's text refers to neither by its file name nor in any other way, each with its severity (`MAJOR` when it leads to wrong, missing or untestable behaviour, `MINOR` otherwise), the part of the story it concerns, the problem, a concrete change and, with retrieval on, the labels of the document parts it relies on. The focused reviews run in the task's context: their log lines carry the task's agent name and id, and their model calls count against the task's token budget, request limit and tool-call limit.
5. A failed focused review, a prompt-guard rejection of its input included, is logged and left out, and the comment names its focus area; when all fail, the task fails with the first failure and no comment is posted. When more than one review has findings, `ReviewMergeAgent` (prompt `requirements_review_merge/<version>/`) merges them, showing a problem that several focus areas report once with the focus areas that raised it; when the merge returns no finding, the tool posts the findings of the focused reviews unmerged and logs a warning. The log line `<n> of <m> focused review(s) of issue <key> succeeded` reports the outcome.
6. The tool applies the code steps of [`code_steps.md`](code_steps.md), each logged with a warning where it removes or rewrites what a model wrote: it keeps of each finding's citations only the labels of document parts the review was given (a citation of any other part is dropped, a repeated `Reference documentation: ` prefix stripped), keeps of the focus areas the merge names for a finding only those that were reviewed, puts the `MAJOR` findings before the `MINOR` ones (keeping the model's order of importance within each), and posts the review as one comment: the bold title `Review Feedback from Testing Team`, the line `Reviewed focus areas: <a>, <b>`, one paragraph per finding (`**Major** - <part>`, `Problem:`, `Suggested change:`, `Focus areas:` lines and one `Reference documentation: <label>` line per cited part) or the line `No findings: the reviewed focus areas are clear, complete and testable.`, and the note on the focus areas that failed. The tool's answer ends the run: the posted comment is the task's result as the tool returned it, and the model is not asked to repeat it.

The agent reports its progress as working status messages, and it ends a run it cannot complete with the interruption tool and its reason, which fails the task with that reason.

### Tools

| Tool | What it does |
|------|--------------|
| `reviewIssue` | The review of steps 3 to 6: the issue key (the tool reads the story over the Jira REST API), the focus areas and, with retrieval on, the retrieval queries and the optional scope (Confluence space key or page id, SharePoint drive id or folder path, and a document name for every source, which matches every file name or page title that contains it, ignoring case); it posts the comment over the Jira REST API v3 (`POST /rest/api/3/issue/{key}/comment`), its Markdown (paragraphs, bold) converted to the Atlassian Document Format |
| `reportActivity` | Sends a working status message to the caller |
| `jira_get_issue` | The only tool of the Atlassian MCP server the agent may call (its comment and attachment download tools are never offered: the review tool comments and downloads attachments over REST); each task opens its own MCP session, authenticated with the basic auth of `JIRA_USERNAME` and `JIRA_API_TOKEN`, and closes it at its end |

An invalid argument of the model (no or too many focus areas or queries, a blank item, a value over its length limit, a malformed issue key) goes back to the model. A failed attachment download, document retrieval, merge or comment ends the task with ERROR and the error in its result.

### Attachments and reference documentation

The attachments are listed and downloaded over the Jira REST API with the Jira credentials, which are sent only to the origin of `JIRA_URL`; a file whose name carries `JIRA_ATTACHMENT_SKIP_POSTFIX`, of a type no model reads, or larger than `JIRA_ATTACHMENT_MAX_BYTES` (before and after the download) is left out. An office document or presentation is handed to the model as the PDF and a workbook as the Markdown (one table per worksheet, at most `DOCUMENT_CONVERSION_MAX_SHEETS`) that the document conversion service (`DOCUMENT_CONVERSION_SERVICE_URL`) makes of it, recognized by its file extension; while the service's URL is unset, or when its conversion fails, the attachment is left out with an `ERROR` log. Every attachment lies between a start and an end marker with its position and file name, and a model that cannot read a PDF (Qwen, Holo) gets each PDF as one image per page, as the [main README](../README.md#shared-across-agents) describes. The reference documentation comes from the enabled sources (`CONFLUENCE_RETRIEVAL_ENABLED`, `SHAREPOINT_RETRIEVAL_ENABLED`): all queries are embedded in one call of the embedding service per source and run as dense searches gated by `RAG_MIN_SIMILARITY_SCORE`, each pinned to its source and scope; a scope that matches nothing in a source, or a source without stored documentation, adds nothing. The review uses parts of at most `RAG_MAX_RESULTS` documents, taken from the sources in turn, each source's best first, and of each document at most `RAG_MAX_RETRIEVED_PAGES_PER_DOCUMENT` parts, the best-ranked ones: the pages of a file (as their page image, else their text) or the matching passages of a Confluence page. Each part comes after a header `Reference documentation: <label>`, whose label is `<file name>, page <n> of <total>` or `<page title> > <section headings>, passage <n>`, followed in parentheses by its source (`Confluence` or `SharePoint`), its space or folder (`(drive root)` at the top of a drive), the Confluence page of an attachment and the link of a page passage. A failed search of an enabled source ends the task with an error that names the source (`Document retrieval failed for: SharePoint.`). Each source returns its top `RAG_MAX_RESULTS` × `RAG_MAX_RETRIEVED_PAGES_PER_DOCUMENT` parts before they are grouped, so when one document holds most of the best parts, fewer documents than the limit can reach the review although more match; a second query that leaves out the documents already full would lift that limit. A SharePoint folder limit matches the folder path case-sensitively. These settings are shared by the QuAIA agents and documented in the [main README](../README.md#core-configuration).

## Request and response

- **Request**: `message/stream` (or `message/send`) with the review task text of the orchestrator in a text part: `Jira user story with key <key>`, followed by the additional-fields instruction when the orchestrator has custom fields configured. A request with neither text nor files fails.
- **`agentExecutionResult`**: the result as JSON with every field written, nulls included: `suggestedImprovements` (the posted review comment) and `llmComments` with the model's comments on gaps. A failed task carries its error JSON here instead.
- **`agentUsage`**: the task's usage per operation (`review_requirements (lead)` for the main agent, `review_with_attachments` per focused review, `merge_reviews`) and model with its estimated cost (`MODEL_PRICING`), as `usage.json`.
- **`logs`**: the task's JSON log lines (S12 fields, `agentName` and `taskId` included, those of the focused reviews too), streamed every 2 s as `text/plain` chunks of one artifact, the last marked as such.

## Agent card

Name `Jira Requirements Reviewer`, description `Model: <MODEL_NAME><br>Version: <version><br>Skill: Jira Requirements Review`, one skill `jira-requirements-review` ("Review of requirements including Jira user stories, with attachments", tag `qa`), input mode `text`, output modes `text` and `image`, streaming, one JSON-RPC interface at `AGENT_BASE_URL:EXTERNAL_PORT`. `GET /source` points to this repository.

## Configuration

The shared settings (model providers, the prompt guard, run limits, pricing and metrics, logging, and the QuAIA settings for Qdrant, the embedding service, the document conversion service, the document retrieval, the Atlassian MCP server, Jira and its attachments) are those of `AgentConfig` in the [main README](../README.md#core-configuration). This agent's own settings, with their defaults in `src/main/resources/config.properties`:

| Property | Environment variable | Default | Description |
|----------|----------------------|---------|-------------|
| `port` | `PORT` | `8001` | Server port |
| `agent.version` | `REQUIREMENTS_REVIEW_AGENT_VERSION` | `1.0.0` | Version advertised in the agent card |
| `model.name` | `MODEL_NAME` | `anthropic:claude-haiku-5-5` | Model of the agent and its sub-agents, with its provider prefix (`anthropic:`, `google-gla:`, `google-vertex:`, `openai:`, `groq:`, `qwen:`) |
| `requirements.review.thinking.level` | `REQUIREMENTS_REVIEW_THINKING_LEVEL` | `medium` | Thinking effort of all three models |
| `requirements.review.max.output.tokens` | `REQUIREMENTS_REVIEW_MAX_OUTPUT_TOKENS` | `MAX_OUTPUT_TOKENS` | Output cap of one model response |
| `requirements.review.focus.area.count` | `REQUIREMENTS_REVIEW_FOCUS_AREA_COUNT` | `5` | Highest number of focus areas of one review; must be positive |
| `requirements.review.agent.prompt.version` | `REQUIREMENTS_REVIEW_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the agent's prompt and its retrieval instruction |
| `requirements.review.focus.agent.prompt.version` | `REQUIREMENTS_REVIEW_FOCUS_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the focused review's prompt and its grounding suffix |
| `requirements.review.merge.agent.prompt.version` | `REQUIREMENTS_REVIEW_MERGE_AGENT_PROMPT_VERSION` | `v1.0.0` | Version of the merge prompt |
| `agent.request.limit.per.task` | `AGENT_REQUEST_LIMIT_PER_TASK` | `50` | Model requests of one task, the focused reviews and the merge included; the token budget of a task is the shared `AGENT_TOKEN_BUDGET` (root README) |
| `agent.tool.calls.limit.per.task` | `AGENT_TOOL_CALLS_LIMIT_PER_TASK` | `30` | Tool calls of one task, the calls of the result tools left out; the agent reports its activity, so its tasks may make 60 |
| `model.max.retries` | `MAX_RETRIES` | `3` | Retries of a failing tool and transport retries of the model clients |
| `otel.service.name` | `OTEL_SERVICE_NAME` | `requirements-review-agent` | The service the token metrics are recorded under; the meter is the shared `quaia.gen_ai` of every agent |

With `CONFLUENCE_RETRIEVAL_ENABLED` or `SHAREPOINT_RETRIEVAL_ENABLED` on, the agent does not start without `EMBEDDING_SERVICE_URL`.

A prompt can be replaced without a new image by a file at `<PROMPT_OVERRIDES_DIR>/<agent path>/<version>/<file name>`, e.g. `requirements_review/v1.0.0/retrieval_instruction.md`.

## Integration Tests

`org.quaia.integration.RequirementsReviewIntegrationTest` starts the agent from its real bean scope and sends the orchestrator's review task over A2A; only the models of the main agent, the focused reviews and the merge are scripted (`FakeChatModel`, carrying the story and the focus areas from the task and the tool results into the next calls), and Jira (the Atlassian MCP server and the REST API), Qdrant, the embedding service and the document conversion service are the WireMock doubles of `agent_core`'s test-jar. With Confluence retrieval on and a prompt override in place, it asserts that the override reaches every request of the review model; that the additional fields of the task reach the model and its story read, and that the review tool reads their values over REST for every focused review; that the review tool posts the only comment, with its title, focus areas and findings, which ends the run as the agent's result without another request to the main model; that the attachments are downloaded over REST while the MCP download tool is neither offered nor called; that the `.docx` and `.xlsx` attachments reach every focused review converted, as the PDF and the Markdown of the conversion double with the internal key, between their markers; that the retrieval queries are embedded in one call and each runs as one gated dense query on the Confluence collection pinned to its source; that the task's log lines carry the agent's name and the task id, also on a focused review's thread, whose failure the comment names; and that the usage counts one focused review per focus area, one merge and the main agent. It also runs concurrent review tasks, which keep their results, comments, usage and logs apart, and checks that review tasks run one after the other by default.

```bash
# Run from the reactor root so agent_core is compiled fresh.
mvn -B test -pl requirements_review_agent -am -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false
```

## Deployment

The image is built from the shaded jar by `deployment/Dockerfile.cloud`; build the jar with `mvn clean package -pl agent_core,requirements_review_agent -am -DskipTests` first (without `clean` the jar can carry a module of `agent_core` that stops the agent at start). The Cloud Run service is deployed with internal ingress, `--memory=3Gi`, `--concurrency=2`, `--max-instances=1`, `--port=8001`, a mount for the prompt overrides; it needs no attachments mount, because the attachments are downloaded into memory. Measured in the hermetic stack under these limits (one vCPU), the agent answers its card about 3 s after the container starts and uses about 300 MiB when idle and 330 MiB with two tasks; the JVM's default heap (a quarter of the memory) needs no flag.

### Local development

The IntelliJ IDEA configuration *Requirements Review Agent* (`.run/`, not tracked, because it holds secrets) starts `org.quaia.RequirementsReviewServer` with every variable the agent reads that QuAIA's `.env` holds, inline. From the command line:

```bash
mvn clean install -pl requirements_review_agent -am -DskipTests
GOOGLE_API_KEY=<key> ATLASSIAN_MCP_SERVER_URL=http://localhost:9000/mcp JIRA_URL=<url> JIRA_USERNAME=<user> JIRA_API_TOKEN=<token> java --sun-misc-unsafe-memory-access=allow -jar requirements_review_agent/target/requirements-review-agent-3.1.0-SNAPSHOT.jar
```
