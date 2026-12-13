# Prompt Guard Service

## Overview

QuAIA's prompt guard service tells whether a text is a prompt injection. It runs the multilingual classifier `Horizon-Labs/prompt-injection-guard-small` (mmBERT-small, trained on agent inputs such as documents and tool outputs) in process on ONNX Runtime, with the model's own tokenizer through DJL, and answers the QuAIA agents, which call it through `agent_core`'s `PromptGuard` before they hand a text from outside to a model. It is no agent: it serves two HTTP routes and is deployed as an internal **Cloud Run** service.

## Routes

| Route | Key | Answer |
|-------|-----|--------|
| `GET /health` | none | `200` `{"status": "ok"}` |
| `POST /check` | `X-API-Key` when `INTERNAL_SERVICE_API_KEY` is set | `200` `{"isInjection": <bool>}` for a body `{"prompt": <text>, "promptDescription": <text, optional>, "threshold": <number>}`; `401` `{"detail": "Unauthorized"}` for a missing or wrong key; `422` `{"detail": <reason>}` for an invalid body; `500` `{"detail": "Internal Server Error"}` when the model cannot be loaded or a chunk cannot be scored |

## How a check classifies

- The model is loaded on the first check, not at start; a failed load is tried again by the next check.
- A text of at most 2,048 tokens, the special tokens counted, is classified whole. A longer one is cut into windows of 2,048 tokens every 1,536 tokens, the windowing of the model's card, each decoded back into text with the clean-up of spaces before punctuation that the model's `tokenizer_config.json` enables; a last window that the window before it already holds is dropped.
- A non-empty description is put in front of every chunk without a separator.
- The text is an injection when a chunk's most probable label is not `SAFE` with a probability of at least the request's threshold; every such chunk is logged at `WARN`.
- Checks run one at a time.

## Configuration

The module reads the shared settings of `agent_core` that the [root README](../README.md#core-configuration) lists for the QuAIA services (`INTERNAL_SERVICE_API_KEY`, logging) and its own:

| Property | Environment Variable | Default | Description |
|----------|----------------------|---------|-------------|
| `port` | `PORT` | `8080` | Port of the service |
| `host` | `AGENT_HOST` | `0.0.0.0` | Address the service binds |
| `prompt.guard.model.path` | `PROMPT_INJECTION_DETECTION_MODEL_PATH` | `local_models/prompt_detection_model` | Directory of `model.onnx`, `tokenizer.json`, `tokenizer_config.json` and `config.json`, relative to the working directory unless absolute |

The version of the service is `agent.version` in `config.properties`, which `AGENT_VERSION` overrides; it follows *Versioning* in `AGENTS.md`.

## Model files

The build fetches the ONNX export of the model at the pinned revision with the SHA-256 of every file (properties of `pom.xml`) into `target/model` at `package`: the tokenizer, whose normalizer also folds the Unicode tricks of obfuscated attacks, the configuration files and, as `model.onnx`, the 268 MB export with int8 embeddings (`onnx/model_quantized.onnx`), which takes the same decisions as the fp32 export on the corpus. Another model or revision needs its four digests changed with it.

## Tests

The unit tests and the integration tests download nothing: they run a character-level fixture model (`src/test/resources/org/quaia/guard/fixture_model`, one token per character between `[CLS]` and `[SEP]`, with the space clean-up on) with a scripted scorer in place of the model. Only the corpus check (`@Tag("corpus")`) runs the real model, after `package` has fetched it. The integration test `org.quaia.guard.integration.PromptGuardIntegrationTest` starts the service from its real bean scope and checks its routes over HTTP:

```bash
mvn -B test -pl agent_core,prompt_guard_service -am -Dtest.excluded.groups= -Dgroups=integration -Djacoco.skip=true
```

`PromptGuardCorpusTest`, tagged `corpus` and left out of the default and the integration runs, classifies the fixed corpus of `src/test/resources/corpus.json` on the real model and writes every chunk's label and score with the decision into `target/corpus/java_result.json`. The model is fetched only by `package`, so a run packages first: `mvn clean package -pl agent_core,prompt_guard_service -am -DskipTests`, then `mvn test -pl agent_core,prompt_guard_service -am "-Dtest.excluded.groups=" -Dgroups=corpus -Djacoco.skip=true`.

## Deployment

The image (`deployment/Dockerfile.cloud`) is built on `amazoncorretto` (glibc, with `libstdc++` for the native libraries of ONNX Runtime and the tokenizer) and holds the model at `/app/local_models/prompt_detection_model`; the Docker build refuses a `target/model` without all four files. The tokenizer extracts its native library into `DJL_CACHE_DIR` (`/app/.djl.ai`), and the JVM runs with `--enable-native-access=ALL-UNNAMED`.

```bash
mvn -B clean package -pl agent_core,prompt_guard_service -am -P linux -DskipTests
docker build -f prompt_guard_service/deployment/Dockerfile.cloud -t prompt-guard-service .
```

Under the Cloud Run limits of the deployment (2 GiB, 1 CPU, five concurrent requests) the container answers its health check 2.7 seconds after its start, the first check, which loads the model, in about 5 seconds and a short text in about 1.5 seconds; serving the 33 texts of the corpus five at a time, its anonymous memory peaks at about 1.6 GiB (1.8 GiB with the page cache of the model file). Since checks run one at a time, a request waits for those before it: with five long texts queued the last answer took about 3 minutes (4.7 with the measurement's memory sampling beside it), close to Cloud Run's default request timeout of 5 minutes.
