# Embedding Service

## Overview

QuAIA's embedding service turns document and query texts into dense vectors. It runs Google's EmbeddingGemma 2 in process on ONNX Runtime, with the model's own tokenizer through DJL, and answers the QuAIA agents and the RAG sync, which call it through `agent_core`'s `EmbeddingServiceModel`. It is no agent: it serves four HTTP routes and is deployed as an internal **Cloud Run** service.

## Routes

| Route | Key | Answer |
|-------|-----|--------|
| `GET /health` | none | `200` `{"status": "ok"}`, also while the model loads |
| `GET /ready` | none | `200` `{"status": "ready"}` once the text model is loaded, waiting for a load in progress; `503` `{"detail": "Model not ready"}` while it cannot be loaded |
| `POST /embed-document-text` | `X-API-Key` when `INTERNAL_SERVICE_API_KEY` is set | `200` `{"embeddings": [{"dense": [<float>, …]}, …], "model": <EMBEDDING_TEXT_MODEL>}`, one vector of 768 values per text in the order of the texts, for a body `{"texts": [<text>, …]}` |
| `POST /embed-query-text` | as above | as above, for query texts |

The embed routes answer `401` `{"detail": "Unauthorized"}` for a missing or wrong key, `422` `{"detail": <reason>}` for an invalid body, a batch of more than `EMBEDDING_MAX_BATCH_SIZE` texts, a text of more than `EMBEDDING_MAX_TEXT_LENGTH` characters or a text of more tokens than `EMBEDDING_TOKEN_BUDGET`, `413` for a body over 10 MB and `500` `{"detail": "Internal Server Error"}` when the model cannot be loaded or a text cannot be embedded.

## How texts are embedded

- The model is loaded in the background from the start; a request that arrives during the load waits for it, and a failed load is tried again by the next request.
- A document text is embedded after the prompt `title: none | text: `, a query text after `task: search result | query: `, each text whole, without truncation, in a run of its own.
- The model encodes at most `EMBEDDING_TOKEN_BUDGET` tokens at once over all requests, the prompt and the special tokens of each text included: a text waits until its tokens fit, in the order of arrival, which bounds the memory of the model's runs. A text with more tokens than the budget is refused with `422` before any text of its request is embedded; the default of 7,000 tokens is about 31,000 characters of English text.
- The answer names the model by `EMBEDDING_TEXT_MODEL`, the identity the vector store's metadata collection checks.

## Configuration

The module reads the shared settings of `agent_core` that the [root README](../README.md#core-configuration) lists for the QuAIA services (`INTERNAL_SERVICE_API_KEY`, `EMBEDDING_MAX_BATCH_SIZE`, logging) and its own:

| Property | Environment Variable | Default | Description |
|----------|----------------------|---------|-------------|
| `port` | `PORT` | `8080` | Port of the service |
| `host` | `AGENT_HOST` | `0.0.0.0` | Address the service binds |
| `embedding.text.model` | `EMBEDDING_TEXT_MODEL` | `google/embeddinggemma-2` | Model identity reported with every embedding |
| `embedding.text.model.path` | `EMBEDDING_TEXT_MODEL_PATH` | `local_models/embedding_model` | Directory of `tokenizer.json`, `onnx/model.onnx` and `onnx/model.onnx_data`, relative to the working directory unless absolute |
| `embedding.max.text.length` | `EMBEDDING_MAX_TEXT_LENGTH` | `50000` | Most characters (Unicode code points) of one text |
| `embedding.token.budget` | `EMBEDDING_TOKEN_BUDGET` | `7000` | Most tokens the model encodes at once over all requests, and so the most tokens of one text |

The version of the service is `agent.version` in `config.properties`, which `AGENT_VERSION` overrides; it follows *Versioning* in `AGENTS.md`.

## Model files

The build fetches the ONNX export `onnx-community/embeddinggemma-2-ONNX` at the pinned revision with the SHA-256 of every file (properties of `pom.xml`) into `target/model` at `package`: `tokenizer.json` and the fp32 `onnx/model.onnx` with its 1.1 GB external data `onnx/model.onnx_data`. Another model or revision needs its three digests changed with it.

## Tests

The unit tests and the integration tests download nothing: they run a character-level fixture tokenizer (`src/test/resources/org/quaia/embedding/fixture_model`, one token per character between `<bos>` and `<eos>`) with an encoder that answers the token ids it receives in place of the model. The integration test `org.quaia.embedding.integration.EmbeddingIntegrationTest` starts the service from its real bean scope and checks its routes over HTTP:

```bash
mvn -B test -pl agent_core,embedding_service -am -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true
```

## Deployment

The image (`deployment/Dockerfile.cloud`) is built on `amazoncorretto` (glibc, with `libstdc++` for the native libraries of ONNX Runtime and the tokenizer) and holds the model at `/app/local_models/embedding_model`; the Docker build refuses a `target/model` without all three files. The tokenizer extracts its native library into `DJL_CACHE_DIR` (`/app/.djl.ai`), and the JVM runs with `--enable-native-access=ALL-UNNAMED`.

```bash
mvn -B clean package -pl agent_core,embedding_service -am -P linux -DskipTests
docker build -f embedding_service/deployment/Dockerfile.cloud -t embedding-service .
```

Under the Cloud Run limits of the deployment (8 GiB, 2 CPUs, five concurrent requests) the container answers its health check about 2 seconds after its start and its readiness check, with the model loaded, about 4 seconds after it. The memory of a model run grows faster than its tokens: one text of about 7,000 tokens peaks at about 6.1 GiB of anonymous memory and takes about 2.3 minutes, one of about 11,000 tokens (50,000 characters) needs about 11.4 GiB, which is why the token budget defaults to 7,000; with it, five parallel requests of 32 texts of 50,000 characters each are answered `422` within 2 seconds at a peak of 1.1 GiB. ONNX Runtime sizes its thread pool by the host's cores, not by the container's CPU limit, so under the limit its runs are throttled and the times above are longer than the CPUs alone would make them.
