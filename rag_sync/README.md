# RAG Sync

## Overview

The RAG sync indexes the content the QuAIA agents search into Qdrant: the issues of a Jira project, the test cases of a project in Zephyr Scale or Xray, the pages and attachments of a Confluence space and the files of a SharePoint drive. It is no agent: it has no model and no A2A card. The orchestrator starts it as the Cloud Run sync job by its job name, or calls the local sync service by its URL.

The module runs on the shared clients of `agent_core` (`clients.jira`, `clients.testmanagement`, `clients.confluence`, `clients.graph`, `clients.vector` with the embedding service) and on its sync state in `clients.vector.sync`: the scope lock, the fingerprints that skip unchanged content, the cursors and the stored outcome, all in the metadata collection.

## Entry points

Both entry points run one sync of one scope to completion, under the scope's lock, and store its outcome in the metadata collection, where the orchestrator's dashboard shows it.

### Command-line runner of the sync job

`org.quaia.rag.RagSyncCli`, the image's entry point (`java -jar /app/app.jar <source> <options>`), which the Cloud Run job runs with the scope's options:

| Source | Options |
|--------|---------|
| `jira` | `--project-key` (required) |
| `test_cases` | `--project-key` (required) |
| `confluence` | `--space-key` (required, may start with `~`), `--page-id`, `--attachment-name-pattern`, `--skip-page-body` |
| `sharepoint` | `--drive-id` (required), `--folder-path`, `--attachment-name-pattern` |

Every source also takes `--lock-token`, the token of the lock the orchestrator took for the run; without it the runner takes the lock itself. `-h` or `--help` prints the usage and exits with 0. The exit code is the outcome: `0` a clean run, `2` a run with item failures or invalid arguments, `1` a lock held by another run or any other failure, `3` a lock lost during the run.

### Local sync service

`org.quaia.rag.RagSyncServer` (`--port`, defaulting to `PORT`), which the stack runs in place of the job: `GET /health` and one route per source, `POST /sync/jira`, `/sync/test_cases`, `/sync/confluence` and `/sync/sharepoint`, each with the camelCase JSON body of the command-line options (`projectKey`, `spaceKey`, `pageId`, `attachmentNamePattern`, `skipPageBody`, `driveId`, `folderPath`) and an optional `lockToken`. Every sync route requires `INTERNAL_SERVICE_API_KEY` as `X-API-Key` (401 otherwise, 503 while the key is unset). A route runs the sync inline and answers 200 with `{"message", "details": {"status", "processedCount"}}`, 422 for an invalid body, 409 while another run holds the scope's lock and 500 with the failure as `detail`.

## What a sync does

- **Jira**: the project's issues updated since the stored cursor, whatever their status, as one point per issue in the tickets collection; the issues gone from Jira are deleted, and the next cursor is the run's start less a minute of overlap.
- **Test cases**: a full resync of the project's test cases with the statuses of `TEST_CASE_INDEX_STATUSES`: new and changed ones are upserted, the ones no longer listed are deleted.
- **Confluence**: the pages of a space (or one page) with their attachments, normalized to Markdown and chunked with their heading breadcrumbs; every attachment page becomes a page record with its text and image. Unchanged pages and attachments are skipped by their fingerprints, a listing that did not complete deletes nothing, and the pages and attachments that left the space are removed.
- **Stored attachment pages**: every page of an attachment or file is stored as one or more parts (points of its collection, `confluence_documents` or `sharepoint_documents`) whose payload holds, among others, `spaceKey` (Confluence), `attachmentName`, `pageNumber`, `pageCount` (the file's real page count), `partIndex` (from 0), `breadcrumb` (`<page title> > <attachment name> > page <n> of <count>` for Confluence, `<folder path>/<name> > page <n> of <count>` for SharePoint), `text` (the breadcrumb, a blank line and the part's text, or the breadcrumb alone for a page without text) and, on part 0 only, `image` (the Base64 PNG page image, absent for a page without one).
- **SharePoint**: the drive's files through the Graph delta enumeration, resumed from the stored delta link, within the folder and the name pattern; deleted and moved files are removed, and a complete full enumeration reconciles the stored files. A delta link on another origin than `SHAREPOINT_GRAPH_BASE_URL` is never requested with the Graph token: the drive is enumerated in full instead.
- **Documents**: a file's format is told by the extension of its name, ignoring case: `.pdf`; `.png`, `.jpg`, `.jpeg`, `.gif`, `.webp`, `.bmp`, `.tif`, `.tiff`; `.docx`, `.pptx`, `.doc`, `.ppt`, `.odt`, `.odp`, `.rtf`; `.xlsx`, `.xls`, `.ods`; `.csv`, `.txt`, `.md`. Any other file is skipped with a warning.
    - **PDF**: one page per PDF page, with its own text (PDFBox) and a PNG rendering (`agent_core`'s `PdfPageRenderer`, filled-in form fields drawn); a page with fewer than `RAG_OCR_TEXT_THRESHOLD_CHARACTERS` characters of its own text gets the OCR text of its rendering instead, any other page the OCR text of its embedded images, each image once, under the line `[embedded image text]`. OCR is Tesseract with the shipped `script/Latin` data, offline; a page whose OCR is unavailable or fails keeps its own text.
    - **Images**: one page per frame of a TIFF, the first frame only of an animated GIF or WebP, one page for PNG, JPEG and BMP, each with its OCR text and the frame as an upright PNG (EXIF orientation applied) whose longer side is at most `RAG_MAX_IMAGE_DIMENSION`. An image whose content is of another format than its extension fails as damaged.
    - **Office documents and workbooks**: documents and presentations are converted to PDF and read like a PDF, workbooks to Markdown, one text page per worksheet, by the document conversion service (`DOCUMENT_CONVERSION_SERVICE_URL`, see the [root README](../README.md#core-configuration) and the [service's README](../document_conversion_service/README.md)). While the service's URL is unset, workbooks and the office formats without a text-only reader are skipped and logged as errors, without failing the run, and `.docx` and `.pptx` files are read by their text-only readers (paragraphs, or the text boxes of each slide), as they are when their conversion fails or gets no answer. The service converts at most `CONVERSION_MAX_WORKSHEETS` (200) worksheets, so a `RAG_MAX_PAGES_PER_DOCUMENT` above 200 needs both settings raised for workbooks.
    - **Text files**: a TXT, MD or CSV file is one page, read as UTF-8 (with or without a byte-order mark), as UTF-16 when it starts with its byte-order mark, and otherwise as Windows-1252. TXT and MD files keep their text as written.
    - **Clean-up** of every other text (CSV files, PDF, converted and image pages, the text-only readers), keeping its order: runs of spaces and tabs become one space, the lines are trimmed, more than one blank line in a row becomes one, and a word split by a hyphen at a line end is joined when the next line starts with a lower-case letter (`ABC-` / `19` stays). On a page of a PDF, a converted document or an image, the first and the last line of its own text are dropped when they hold only digits (page numbers); the embedded-image text is appended after that.
    - **Page limit**: only the first `RAG_MAX_PAGES_PER_DOCUMENT` pages, frames, slides or worksheets are stored, each with the file's real page count, and a cut file is logged as `'<name>' has <n> pages; ingesting only the first <m>.`
    - **Files that are not stored**: a password-protected file is skipped with a warning (a PDF that needs a password to open; an encrypted DOCX, PPTX or XLSX, told by the `EncryptionInfo` of its OLE2 container; a DOC by the encryption flag of its file information block; a PPT by the encrypted token of its `Current User` stream; an XLS that Excel's built-in default password does not open, so that a workbook only recommended read-only is stored; an ODT, ODP or ODS whose manifest holds encryption data), while a PDF that only restricts copying or printing is stored. A document over `RAG_MAX_ATTACHMENT_BYTES` is skipped with a warning. A damaged file, an image over 89,478,485 pixels or a failed or unanswered conversion fails only itself: the run ends `completed_with_errors` (exit code 2 of the job) and the file is tried again on the next run.

## Configuration

The module reads the shared settings of `agent_core` that the [root README](../README.md#core-configuration) lists for the QuAIA services (Qdrant and its collections, the embedding service, the document conversion service, Jira, the test management system, Confluence, SharePoint, `INTERNAL_SERVICE_API_KEY`, logging) and its own:

| Property | Environment Variable | Default | Description |
|----------|----------------------|---------|-------------|
| `port` | `PORT` | `8080` | Port of the local sync service; a blank value stops its start |
| `rag.sync.job.task.timeout.seconds` | `RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS` | `3600` | Longest run of the sync job |
| `rag.sync.lock.ttl.seconds` | `RAG_SYNC_LOCK_TTL_SECONDS` | job timeout + `300` | Lifetime of the scope lock, so that a crashed run frees its scope |
| `rag.sync.start.allowance.seconds` | `RAG_SYNC_START_ALLOWANCE_SECONDS` | `300` | How long a started but unconfirmed run keeps its scope lock before another request may take it over |
| `rag.sync.egress.wait.seconds` | `RAG_SYNC_EGRESS_WAIT_SECONDS` | `120` | How long the sync job waits, before it syncs, until the source system (Jira, Zephyr or Xray, Confluence, Microsoft Graph) accepts a TCP connection; a new Cloud Run instance with Direct VPC egress through Cloud NAT can need 30 seconds or more for its first outbound connection. When the wait ends without a connection, the sync starts anyway and fails on its own calls; `0` starts at once |
| `rag.chunk.max.tokens` | `RAG_CHUNK_MAX_TOKENS` | `512` | Size of a Confluence chunk, at 4 characters per token |
| `rag.max.attachment.bytes` | `RAG_MAX_ATTACHMENT_BYTES` | `104857600` | Largest attachment or file, checked against the listed and the downloaded size |
| `rag.max.pages.per.document` | `RAG_MAX_PAGES_PER_DOCUMENT` | `200` | Most pages of one document that are indexed |
| `rag.render.dpi` | `RAG_RENDER_DPI` | `150` | Resolution of the page renderings |
| `rag.max.image.dimension` | `RAG_MAX_IMAGE_DIMENSION` | `4096` | Longest side of a stored image |
| `rag.ocr.text.threshold.characters` | `RAG_OCR_TEXT_THRESHOLD_CHARACTERS` | `20` | Fewest characters of native text below which a page is read by OCR |
| `rag.ocr.languages` | `RAG_OCR_LANGUAGES` | `script/Latin` | OCR languages as tessdata names joined by `+`, read from `TESSDATA_PREFIX` |

The version of the service is `agent.version` in `config.properties`, which `AGENT_VERSION` overrides; it follows *Versioning* in `AGENTS.md`.

## Integration Tests

The suite in `org.quaia.rag.integration` starts the local sync service from its real bean scope (`RagSyncStack`) against the doubles of `agent_core`'s test-jar (Qdrant, embedding service, document conversion service, Jira, Zephyr, Confluence, Graph) and asserts what reached them: `JiraSyncIntegrationTest`, `TestCaseSyncIntegrationTest`, `ConfluenceSyncIntegrationTest` (with a legacy workbook converted to the Markdown of two worksheets by the conversion double), `DocumentConversionIntegrationTest` (a workbook skipped as an error while the conversion service is not set up, and failed and tried again while it gives no answer) and `SharePointSyncIntegrationTest`. `RagSyncCliGoldenTest` replays the recorded command-line cases of `src/test/resources/integration/cli_golden.json`, one per exit path and source, and compares the exit code and the stored outcome field by field.

```bash
# Run from the reactor root so agent_core is compiled fresh.
mvn -B test -pl agent_core,rag_sync -am -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true
```

## Deployment

The image (`deployment/Dockerfile.cloud`) is built on `eclipse-temurin` with the Carlito, Caladea, Liberation and Noto fonts, which render the PDFs that do not embed their fonts, and the pinned `script/Latin` tessdata, which the build downloads into `target/tessdata`. The OCR engine's native libraries are those of the Maven profile, so the jar for the image is built with `-P linux`, which the Docker build checks:

```bash
mvn -B clean package -pl agent_core,rag_sync -am -P linux -DskipTests
docker build -f rag_sync/deployment/Dockerfile.cloud -t rag-sync .
```

Under the job's Cloud Run limits (4 GiB, 2 CPUs) the largest run of the retrieval corpus peaks at about 870 MiB, and the runner starts in under 2 seconds.
