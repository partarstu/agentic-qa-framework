# Document Conversion Service

## Overview

QuAIA's document conversion service turns office files into formats every model reads: documents and presentations into PDF with a headless LibreOffice, workbooks into Markdown, and PDFs into one PNG per page for the models that cannot read a PDF. The requirements review and test case design agents (for the attachments of a Jira story, and for the PDFs of a model on the Qwen or Holo route) and the RAG sync call it through `agent_core`'s `DocumentConversionClient`. It is no agent: it serves five HTTP routes and is deployed as an internal **Cloud Run** service.

## Routes

| Route | Key | Answer |
|-------|-----|--------|
| `GET /health` | none | `200` `{"status": "ok"}` |
| `GET /ready` | none | `200` `{"status": "ready"}` once `soffice` is on the `PATH`; `503` `{"detail": "LibreOffice is not installed"}` otherwise |
| `POST /convert/pdf?fileName=<name>` | `X-API-Key` when `INTERNAL_SERVICE_API_KEY` is set | `200` with the PDF (`application/pdf`) of the document or presentation in the body (`.doc`, `.docx`, `.odt`, `.rtf`, `.ppt`, `.pptx`, `.odp`) |
| `POST /convert/markdown?fileName=<name>[&maxSheets=<n>]` | as above | `200` `{"sheets": [{"name": <sheet name>, "markdown": <section>}, …], "totalSheetCount": <n>}` for the workbook in the body (`.xls`, `.xlsx`, `.ods`): its first worksheets, at most `maxSheets` and `CONVERSION_MAX_WORKSHEETS`, in tab order, and how many it has |
| `POST /convert/page-images` | as above | `200` `{"pages": [<Base64 PNG or null>, …], "totalPageCount": <n>}` for the PDF in the body: its first pages, at most `CONVERSION_MAX_PAGES`, `null` for a page that cannot be rendered, and how many it has |

The file comes as the raw request body; the extension of `fileName` selects how it is read. The convert routes answer `401` `{"detail": "Unauthorized"}` for a missing or wrong key, `415` for an extension the route does not convert or a page-image body that is no PDF, `413` for a body over `CONVERSION_MAX_FILE_BYTES`, `422` `{"detail": <reason>}` for a missing `fileName`, an invalid `maxSheets`, an empty body, a file whose content is not of the format its extension names (since LibreOffice would import any content it does not recognize as plain text: `.doc`, `.ppt` and `.xls` must be OLE2 containers, `.xls` also BIFF2 to BIFF4; `.docx`, `.pptx` and `.xlsx` ZIP archives, so that a legacy file renamed to one of them and an encrypted one, which LibreOffice could not open without its password, are refused too; `.odt`, `.odp` and `.ods` ZIP archives; `.rtf` RTF) or a file that cannot be converted, `503` when no conversion or rendering slot frees within `CONVERSION_TIMEOUT_SECONDS` (the client repeats the call) and `500` `{"detail": "Internal Server Error"}` for any other failure.

## How files are converted

- **Documents and presentations**: LibreOffice converts the file to PDF in a temporary directory, under the fixed name `document.<extension>`, so that nothing of the caller's file name reaches the file system or the command line. Each conversion runs in a fresh LibreOffice profile that runs no macros, never updates links, blocks the content a document links from an untrusted location (every conversion's directory is one) and sends every HTTP(S) request to a proxy on the discard port of the loopback address, so that a crafted document makes LibreOffice fetch nothing. A conversion is killed after `CONVERSION_TIMEOUT_SECONDS`, and at most `CONVERSION_CONCURRENCY` conversions run at once.
- **Workbooks**: an `.xls` or `.ods` workbook is first converted to `.xlsx` by LibreOffice; the `.xlsx` is streamed worksheet by worksheet. Each worksheet becomes a section `## Sheet <position>: <name>` with a table of its rows that hold a value: a `Row` column with the row's number in the sheet, then one column per column letter up to the last column that holds a value. Cell values are written as the workbook displays them: a number in the General format as its stored value in full, in plain notation (`2500`, `0.3`, `4006381333931`, which the General format would show as `4.00638E+12`), any other number as its number format shows it (`0.30` with two decimal places, `1,234.50` with a thousands separator); dates, times and durations as `yyyy-mm-dd hh:mm:ss`, `hh:mm:ss` and `1 day, 2:00:00`; booleans as `True` and `False`; formulas by their cached result; `|` is escaped and line breaks become `<br>`. A worksheet without values says so. Since a table has a cell for every column up to the last one used, the Markdown of a workbook is bounded by `CONVERSION_MAX_MARKDOWN_CHARACTERS`.
- **Page images**: each page up to `CONVERSION_MAX_PAGES` is rendered at `CONVERSION_RENDER_DPI` with PDFBox through `agent_core`'s `PdfPageRenderer`, the filled-in form fields included, within a cap of 4096 by 4096 pixels. At most two PDFs are rendered at once, since each rendering holds its document and page bitmaps in memory; a request waits for a free rendering slot up to `CONVERSION_TIMEOUT_SECONDS`.
- Every conversion is logged with the file name, its size, the outcome (PDF size, worksheets or pages) and its duration.

## Configuration

The module reads the shared settings of `agent_core` that the [root README](../README.md#core-configuration) lists for the QuAIA services (`INTERNAL_SERVICE_API_KEY`, logging) and its own:

| Property | Environment Variable | Default | Description |
|----------|----------------------|---------|-------------|
| `port` | `PORT` | `8080` | Port of the service |
| `host` | `AGENT_HOST` | `0.0.0.0` | Address the service binds |
| `conversion.timeout.seconds` | `CONVERSION_TIMEOUT_SECONDS` | `120` | Longest LibreOffice conversion of one file, and the longest wait for a free conversion slot |
| `conversion.concurrency` | `CONVERSION_CONCURRENCY` | `1` | Most LibreOffice conversions at the same time; the Cloud Run deployment serves as many requests at once |
| `conversion.max.file.bytes` | `CONVERSION_MAX_FILE_BYTES` | `52428800` | Largest file a request may send |
| `conversion.max.worksheets` | `CONVERSION_MAX_WORKSHEETS` | `200` | Most worksheets converted to Markdown, whatever a caller asks for |
| `conversion.max.pages` | `CONVERSION_MAX_PAGES` | `50` | Most pages of a PDF rendered as images |
| `conversion.render.dpi` | `CONVERSION_RENDER_DPI` | `150` | Resolution of the page images |
| `conversion.max.markdown.characters` | `CONVERSION_MAX_MARKDOWN_CHARACTERS` | `2000000` | Most characters of the Markdown of one workbook: the table that reaches it ends with a note, and the later worksheets are counted but not converted |

The version of the service is `agent.version` in `config.properties`, which `AGENT_VERSION` overrides; it follows *Versioning* in `AGENTS.md`.

## Tests

The unit tests replace LibreOffice by a stand-in process (`StubProcess`) and build their workbooks and PDFs with POI and PDFBox.

## Deployment

The image (`deployment/Dockerfile.cloud`) is built on `eclipse-temurin` with LibreOffice Writer, Impress and Calc and the Carlito, Caladea, Liberation and Noto fonts, which keep the page layout and broad-Unicode text stable:

```bash
mvn -B clean package -pl agent_core,document_conversion_service -am -DskipTests
docker build -f document_conversion_service/deployment/Dockerfile.cloud -t document-conversion-service .
```

The deployment (`deploy/manifest.yaml`) runs it with internal ingress, `--concurrency=1` (one request per instance, as many as the conversion slots, so that a busy instance scales out instead of queuing), `--max-instances=3`, 2 GiB and one CPU (`_DOCUMENT_CONVERSION_MEMORY`, `_DOCUMENT_CONVERSION_CPU`), egress to private ranges only and `/ready` as its startup probe. Its callers find it at `DOCUMENT_CONVERSION_SERVICE_URL` (`_DOCUMENT_CONVERSION_SERVICE_URL`).
