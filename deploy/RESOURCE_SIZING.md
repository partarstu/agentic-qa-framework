# Resource sizing

The CPU and memory every QuAIA agent and service needs per instance, measured on a scripted model (no billed calls) on 26 Nov – 1 Dec 2026 on one machine (Docker Desktop, 32 CPUs, 47 GB). It is the source for the deployment's resource settings. A request is the memory and CPU an instance uses while it does real work; a limit covers the peak of 30 minutes of back-to-back work with headroom. The numbers come from synthetic tasks on a scripted model: a first production deployment re-checks them after a week of real use.

## Sizes

| Component | CPU request / limit | Memory request / limit | JVM options | Work per instance |
|-----------|--------------------:|-----------------------:|-------------|-------------------|
| Requirements review, incident creation, test case design | 100m / 1 | 384Mi / 768Mi | `-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError` | up to 10 tasks |
| API test execution | 250m / 1 | 448Mi / 1Gi | `-XX:MaxRAMPercentage=25 -XX:+ExitOnOutOfMemoryError` | 1 task |
| UI test execution | 500m / 2 | 2560Mi / 4Gi | `-XX:MaxRAMPercentage=25 -XX:+ExitOnOutOfMemoryError`, 4 GB shared memory | 1 task |
| Orchestrator | 250m / 1 | 512Mi / 768Mi | `-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError` | 1 instance |
| Embedding service | 1 / 4 | 1280Mi / 2560Mi | `-XX:MaxRAMPercentage=25 -XX:+ExitOnOutOfMemoryError` | concurrent requests |
| Prompt guard service | 1 / 2 | 1280Mi / 1792Mi | `-XX:MaxRAMPercentage=25 -XX:+ExitOnOutOfMemoryError` | one check at a time |
| Document conversion service | 500m / 2 | 1Gi / 2Gi | `-XX:MaxRAMPercentage=25 -XX:+ExitOnOutOfMemoryError`, an init process | one conversion at a time |
| Knowledge base sync job | 250m / 2 | 1Gi / 2Gi | `-XX:MaxRAMPercentage=25 -XX:+ExitOnOutOfMemoryError` | one run |

- `-XX:+ExitOnOutOfMemoryError` matters: a JVM whose heap is full does not exit by itself, it stays up in back-to-back full collections and stops answering.
- Cloud Run takes only the limits; the requests are for container platforms that schedule by them.
- The task capacities are decided in *Tasks per instance*.

## What the sizes rest on

| Component | Idle | While working | Peak, 30 min back to back | CPU | Cold start | Re-checked at its size |
|-----------|-----:|--------------:|--------------------------:|-----|-----------:|------------------------|
| Requirements review | 258 MiB | 286 MiB (task 140 s at `reasoning`) | 550 MiB (83,818 tasks, none failed) | 2–10 m waiting, 1 core peak | 2.5 s | yes |
| Incident creation | 254 MiB | 289 MiB (task 162 s) | 558 MiB (93,597 tasks, none failed) | 2–9 m waiting, 1 core peak | 2.6 s | yes |
| Test case design | 255 MiB | 291 MiB (task 316 s) | 594 MiB (41,768 tasks, none failed) | 2–8 m waiting, 1 core peak | 2.7 s | yes |
| API test execution | 154 MiB | 373 MiB (task 35 s at `fast`) | 575 MiB at 1 GiB / 25 % heap; 726 MiB at 768 MiB / 50 % heap, too close to that limit (77,858 tasks, none failed) | 44 m waiting, bursts to 1 core | 1.9 s | yes, at both settings |
| UI test execution | 1,051 MiB | 2.0–2.3 GiB (task 656 s at `fast`) | 3,271 MiB (80 tasks, none failed) | ~50 m waiting, bursts to 2 cores | 8.9 s | yes |
| Orchestrator (50 API agents, 101 test cases, all passed in 628 s) | – | 348 MiB | 505 MiB | 23 m average, bursts to 1 core | – | yes |
| Embedding service | 919 MiB | 1.0–1.5 GiB | 1,866 MiB (8 concurrent 32-chunk batches) | its whole limit while embedding | 3.1 s (model loaded) | yes |
| Prompt guard service | 130 MiB | 1.17–1.23 GiB | 1,225 MiB | its whole limit while checking | 1.7 s (model loads on the first check) | yes |
| Document conversion service | 116 MiB | 0.8–1.1 GiB | 1,342 MiB | its whole limit while converting | 1.9 s | yes |
| Knowledge base sync job | – | 602–756 MiB | 676 MiB (239 chunks), 1,021 MiB (2,390 chunks) | 18–45 m average, 1.4 cores peak | – | at 4 GiB |

## Response times that decide the CPU

| Service | 1 CPU | 2 CPUs | 4 CPUs |
|---------|------:|-------:|-------:|
| Embedding, one query | 1.8 s | 0.9 s | 0.3 s |
| Embedding, 32 chunks of 512 tokens (the largest batch) | 384–400 s | ~175 s | 51 s |
| Prompt guard, 2,000-character story | 4.2 s | 2.3 s | – |
| Prompt guard, 16.7 kB attachment | 52 s | 32–35 s | – |
| Document conversion, Word to PDF with 4 callers | 4.3 s | 1.7 s | – |

- The embedding client gives up after 120 s, so only 4 CPUs bring the largest batch within it. The sync job's speed is set by the embedding service: during a sync it runs at its CPU limit.
- The prompt guard client gives up after 30 s; long texts outlast it even at 2 CPUs. Checks run one at a time, so callers queue.
- Document conversion leaks five zombie processes per conversion; until an init process reaps them, a long-running instance eventually reaches its process limit.

## Tasks per instance

The most tasks one instance runs at once at its size above, decided on 1 Dec 2026 from the measurements below. A task is one A2A request as the orchestrator sends it: one story review, one bug for a failed test case or one test case design for a story.

| Agent | Tasks per instance | Setting | Why |
|-------|-------------------:|---------|-----|
| Requirements review, incident creation, test case design | up to 10 | `AGENT_MAX_CONCURRENT_TASKS=10` | 40 ran without a failure, but under the worst case the heap after GC of test case design reached 360 of its 384 MiB already at 10; more than 10 needs a larger memory limit (e.g. 1Gi) and a new measurement |

The default of `AGENT_MAX_CONCURRENT_TASKS` stays 1 until the orchestrator routes tasks by agent type: until then it sends one task per instance whatever the capacity.

### Measurements

One instance at its size above with N task slots (`AGENT_MAX_CONCURRENT_TASKS`) ran N tasks at once at the `reasoning` latency, then N callers sent tasks without latency back to back for 5 minutes (30 Nov – 1 Dec 2026). No task failed and no instance ran out of memory at any N.

| Agent | N tested | Memory with N tasks waiting on the model, N = 1 → largest | Each further waiting task | Task time at N = 1 → largest (median / slowest) | Heap after GC, N callers without latency (of 384 MiB) |
|-------|---------:|----------------------------------------------------------:|--------------------------:|--------------------------------------------------|-------------------------------------------------------:|
| Requirements review | 1–40 | 314 → 458 MiB | ~3.7 MiB | 141 s → 158 / 173 s | 159 → 346 MiB (20 and 40) |
| Incident creation | 1–40 | 281 → 391 MiB | ~2.8 MiB | 163 s → 156 / 172 s | 147 → 336 MiB (40) |
| Test case design | 1–40 | 317 → 411 MiB | ~2.4 MiB | 317 s → 334 / 357 s | 213 → 360 MiB (10), 382 MiB (40) |

- **Memory = fixed + N × per task**: about 280–315 MiB with one waiting task plus 2.5–4 MiB for each further one, so the 768 MiB limit leaves room for far more than 40 waiting tasks. The working peak sets the limit instead: tasks working at the same time without model latency peak at 550–670 MiB whatever N.
- **The heap is what limits N.** With N callers working without latency, the heap after GC approaches the 384 MiB heap from N = 10 (test case design) and N = 20 (the other two), with GC pauses of up to 172 ms. Model latency spreads the work, so this is the worst case. Every N up to 40 ran without a failure; the capacity of 10 keeps the heap headroom.
- **CPU does not grow with N:** one instance does one core's worth of work. Without latency, its throughput is about the same at every N (12,000–17,000 reviews or incidents and 6,000–7,500 designs in 5 minutes), and only the task times grow (median 0.0 → 0.9–1.9 s). At model latency the tasks wait, so N tasks take about as long as one (median −4 % to +12 % at N = 40).

## Instances per node

On a 4 vCPU / 16 GB node, assuming about 3.8 vCPU and 13 GiB allocatable after the platform's own reservation, by the sizes' requests:

| Component | Instances per node | Bound by |
|-----------|-------------------:|----------|
| Requirements review, incident creation, test case design | ~34 | memory |
| API test execution | ~15 | CPU |
| Orchestrator | 1 | one instance by design |
| UI test execution | ~5 | memory; their CPU bursts overlap, so a node of busy UI agents also needs CPU headroom |
| Embedding, prompt guard | ~3 | CPU |
| Document conversion | ~7 | CPU |

## Not covered

- The Atlassian MCP server, Neo4j, Qdrant and self-hosted model servers.
- Memory at the sync job's proposed 2 GiB limit (measured at 4 GiB; heap after GC at most 110 MiB).

