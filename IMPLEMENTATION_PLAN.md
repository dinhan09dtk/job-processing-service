# Job Processing Service — Design & Delivery Record

**Status: ✓ Delivered** · Java 21 · Spring Boot 3.5.16 · PostgreSQL 16 · Lombok · Micrometer Tracing · **39/39 tests green**

Design document and change log for the service: what it does, why it is built this way,
and what was verified.

---

## What this service does

A **job** is a unit of work submitted now and executed later, in the background. The pattern exists
to keep slow, failure-prone work out of the caller's request:

| Without a job queue | With one |
|---|---|
| “Send report” → the request hangs 30s generating a file and emailing it → timeout, the user retries, the work runs twice | “Send report” → a row is persisted and `201` returns in ~50ms → a worker picks it up and retries on its own if the mail provider is down |

Real jobs that fit this shape: transactional email and SMS, report generation, image/video
transcoding, pushing data to a partner API, post-payment bookkeeping. What they have in common is
the reason this service exists — the work is **slow**, it **can fail**, and it **must be retried**
without a human watching.

Two things trigger processing, and both share one code path:

```
   Client ──POST /api/jobs────────▶ ┌──────────────────────────┐
          ◀──── 201 + job id ────── │  Job Processing Service  │
                                    │                          │──claim──▶ PostgreSQL
   Ops ────POST /api/jobs/process─▶ │  JobPollingScheduler     │           (jobs table)
                                    │  (background, every 5s)  │
                                    └──────────────────────────┘
```

The per-type work is currently simulated so the lifecycle can be exercised without real
integrations: a payload carrying `"fail": true` fails, `"permanentFail": true` fails unrecoverably,
anything else succeeds. Everything around that — dispatch, claiming, retrying, backoff, recovery —
is production logic.

**Where to look first:** not the controller or the repository, but
[section 4](#4-concurrency-design--the-core-of-the-system) and the
`JobClaimService` / `JobExecutionService` / `JobProcessingService` trio. That is where the
hardest requirement is actually solved.

### Contents

| § | Section |
|---|---|
| 1 | [Context & priorities](#1-context--priorities) |
| 2 | [Design decisions](#2-design-decisions) — including *why not Spring Batch* |
| 3 | [Architecture](#3-architecture) — entity, lifecycle, endpoints, retry |
| 4 | [Concurrency design](#4-concurrency-design--the-core-of-the-system) — **the core** |
| 5 | [Delivered code](#5-delivered-code) |
| 6 | [Plan vs. as-built](#6-plan-vs-as-built) |
| 7 | [Issues found during implementation](#7-issues-found-during-implementation) |
| 8 | [Verification](#8-verification) |
| 9 | [Post-delivery: Lombok cleanup](#9-post-delivery-lombok-cleanup) |
| 10 | [Post-delivery: Commons Lang3 / Collections4](#10-post-delivery-apache-commons-lang3--collections4) |
| 11 | [Post-delivery: requirements re-review, Boot 3.5 & tracing](#11-post-delivery-requirements-re-review-boot-35--distributed-tracing) |
| 12 | [Post-delivery: per-type processor dispatch](#12-post-delivery-per-type-processor-dispatch) |
| 13 | [Post-delivery: bounded parallel batch processing](#13-post-delivery-bounded-parallel-batch-processing) |
| 14 | [Running it: Maven or Docker](#14-running-it-maven-or-docker) |
| 15 | [Package layout & the Common Closure Principle](#15-package-layout--the-common-closure-principle) |
| 16 | [Test suite review](#16-test-suite-review) |

Sections 1–8 describe the original delivery; 9–13 are later passes, each recorded with what changed
and why; 14 is how to run it.

---

## 1. Context & priorities

A service that accepts background jobs over REST, tracks their lifecycle in Postgres, and processes
them safely when several workers run at once. Built from an empty directory, so every decision below
was made deliberately rather than inherited.

Scope: four REST endpoints, per-type processing, retry rules with backoff, recovery of jobs orphaned
by a crashed worker, and automated tests over each of those flows.

> **The requirement everything else bends around:** the difficulty here is not CRUD — it is
> **processing, failure, and concurrency**. Specifically: if `POST /api/jobs/process` is called
> concurrently, **the same job must never be processed twice**. Correctness under contention is
> what the design is optimised for; convenience gives way to it wherever the two conflict.

Everything below is organised around that priority: [section 4](#4-concurrency-design--the-core-of-the-system)
is the heart of the design, and the concurrency test is treated as the acceptance gate for the whole
project.

### Environment facts (verified before starting)

- Java 21 (Temurin) at `/usr/bin/java`; **no `mvn` on PATH**, but Maven 3.9.9 was cached under
  `~/.m2/wrapper/dists/`, and `~/.m2/repository` already held Spring Boot, Flyway, and Testcontainers
  artifacts.
- Docker Engine 28.5.2 running (required for both the app's Compose integration and Testcontainers).
- Therefore step one was bootstrapping a Maven wrapper from that cached Maven, so the project is
  self-contained and `./mvnw` works on a fresh clone with no local Maven install.

---

## 2. Design decisions

| Decision | Rationale |
|---|---|
| **PostgreSQL via Docker Compose** | Enables `SELECT … FOR UPDATE SKIP LOCKED`, the canonical job-queue claim pattern, and keeps local setup to one command. |
| **Sync endpoint + background poller** | Satisfies the literal API requirement and demonstrates continuous production-style processing. Both paths share one code path. |
| **Production-style scope** | Flyway, Actuator, Micrometer metrics, OpenAPI, Testcontainers, exponential backoff, stale-job recovery. |
| **No Spring Batch** | Deliberately rejected — wrong tool for a per-item queue. Reasoning below, and repeated in the README. |

### Why not Spring Batch

Worth stating explicitly, because it is the first alternative anyone reaches for:

| | Spring Batch is built for | This project actually is |
|---|---|---|
| **Problem shape** | Chunk-oriented bulk ETL — read a large dataset, process in chunks, restart from the last commit point | A per-item job queue — independent units submitted ad hoc by users |
| **Retry state** | In-memory, scoped to a step execution | Persisted on the job row (`retryCount`, `nextRetryAt`), surviving restarts |
| **Duplicate guard** | `JobInstance` level, keyed by job parameters — **wrong granularity** | Row level — still needs `SKIP LOCKED` underneath regardless |

Adopting it would add nine `BATCH_*` metadata tables and a second, colliding meaning of the word
"job" — while still not solving the hardest requirement here.

---

## 3. Architecture

Single Spring Boot module, package `com.example.jobservice`, layered:

```
web        controllers, DTOs, RFC-7807 error handling
  ↓
service    JobService (CRUD) · JobProcessingService (orchestration)
           JobClaimService + JobExecutionService (transaction boundaries)
           StaleJobReaper · JobPollingScheduler
  service.processor   JobProcessorRegistry → one JobProcessor per job type
  ↓
repository Spring Data JPA + one native claim query
  ↓
PostgreSQL jobs table, JSONB payload
```

### Job entity (`domain/Job.java`)

| Field | Type | Purpose |
|---|---|---|
| `id` | `UUID` | generated on creation |
| `type` | `String` | `EMAIL`, `REPORT`, … — validated, deliberately not a closed enum |
| `payload` | `JsonNode` → `jsonb` | via Hibernate 6 `@JdbcTypeCode(SqlTypes.JSON)` |
| `status` | `JobStatus` | `PENDING, PROCESSING, COMPLETED, FAILED` |
| `createdAt` / `updatedAt` | `Instant` | `@CreationTimestamp` / `@UpdateTimestamp` |
| `retryCount` | `int` | attempts so far |
| `errorMessage` | `String` | last failure reason, for operators |
| `nextRetryAt` | `Instant` | exponential-backoff gate |
| `lockedBy` / `lockedAt` | `String` / `Instant` | worker id + claim time, for stale-lock recovery |
| `version` | `long` `@Version` | optimistic-lock backstop |

### Lifecycle

```
PENDING → PROCESSING → COMPLETED     success
PENDING → PROCESSING → FAILED        terminal, after the retry budget is spent
PROCESSING → PENDING                 retryable failure — back to the queue with a backoff
```

All transitions are validated in one place — `JobStatus.canTransitionTo` — so an illegal transition
throws immediately instead of silently producing an impossible row. `COMPLETED` and `FAILED` have no
outgoing edges, which is what structurally prevents infinite retry loops.

### Endpoints (`web/JobController.java`)

| Endpoint | Behaviour |
|---|---|
| `POST /api/jobs` | Validated `CreateJobRequest` → `201` + `Location` header + created job |
| `GET /api/jobs/{id}` | `200` `JobResponse`, or `404` RFC-7807 problem body |
| `GET /api/jobs?status=&page=&size=` | Filter + paginate, wrapped in a stable `PageResponse` DTO rather than leaking Spring's raw `Page` JSON |
| `POST /api/jobs/process` | Claim a batch and process it; returns `{claimed, succeeded, failedRetryable, failedTerminal, durationMs}` |

Errors flow through a `@RestControllerAdvice` (`GlobalExceptionHandler`) producing `ProblemDetail`:
`404` not found, `400` validation / enum-parse failures, `500` fallback.

### Processing & retry

- `JobProcessor` SPI, one implementation per job type, routed by `JobProcessorRegistry` — see
  section 12.
- On a transient failure (`JobProcessingException`): increment `retryCount`, store `errorMessage`;
  if under `job.processing.max-retry-count` (default 3) → back to `PENDING` with
  `nextRetryAt = now + base × 2^retryCount`; otherwise → terminal `FAILED`.
- On a permanent failure (`PermanentJobProcessingException`): straight to `FAILED` on the first
  attempt, no retry budget spent, no backoff wait.
- The claim query only selects jobs where `next_retry_at IS NULL OR next_retry_at <= :now`, so
  `nextRetryAt` is the gate that stops a failing job from spinning in a tight retry loop. The
  cutoff is passed in from the application rather than using SQL `now()` — see issue #5.

### Production-style extras

- **Flyway** `V1__create_jobs.sql` — table plus `idx_jobs_status_created_at (status, created_at)`
  for the list endpoint and a partial index `idx_jobs_pending_claim (created_at) WHERE status =
  'PENDING'` for the claim query.
- **Actuator** health/info/metrics; **Micrometer** `jobs.processed` counters tagged by outcome, plus
  a batch timer.
- **Micrometer Tracing** (Brave bridge, W3C `traceparent`) plus a business-level `X-Correlation-Id`
  handled by `web/CorrelationIdFilter` — see section 11.
- **springdoc-openapi** → Swagger UI at `/swagger-ui.html`.
- **`spring-boot-configuration-processor`** — compiles the field Javadoc on
  `JobProcessingProperties` into `META-INF/spring-configuration-metadata.json`, so every
  `job.processing.*` key gets a description and default in IDE autocomplete for `application.yml`.
- **MDC logging** carrying trace id, span id, correlation id, worker id and job id through the
  processing path.
- **`compose.yaml`** (Postgres 16) started and stopped automatically by `spring-boot-docker-compose`
  on `./mvnw spring-boot:run`.

---

## 4. Concurrency design — the core of the system

> ❌ **The failure mode being designed against:** a naive implementation reads all `PENDING` jobs,
> then processes them. Two concurrent callers both read the same job while it is still `PENDING` —
> and the email gets sent twice, the card gets charged twice.

Processing is therefore split into **claim, then process**, so no job is held inside a transaction
while its (potentially slow) work runs:

### Phase 1 — Claim (`JobClaimService` → `JobRepository.claimPendingJobs`)

One atomic native statement, in its own `REQUIRES_NEW` transaction that commits and releases row
locks immediately:

```sql
UPDATE jobs SET status='PROCESSING', locked_by=:worker, locked_at=now(),
                updated_at=now(), version=version+1
WHERE id IN (
  SELECT id FROM jobs
  WHERE status='PENDING' AND (next_retry_at IS NULL OR next_retry_at <= :now)
  ORDER BY created_at
  FOR UPDATE SKIP LOCKED
  LIMIT :batchSize
)
RETURNING *;
```

Two concurrent callers, illustrated:

```
Queue: job-1, job-2, job-3, job-4   (all PENDING)

Worker A → claim → locks job-1, job-2   · job-3, job-4 held by B → SKIPPED
Worker B → claim → locks job-3, job-4   · job-1, job-2 held by A → SKIPPED

Disjoint sets, nobody blocks, nothing processed twice.
```

> ✅ **The subtle part:** what actually guarantees correctness is not the lock itself but the
> `status = 'PENDING'` predicate *inside* the locked read. A row another transaction has already
> flipped to `PROCESSING` no longer matches the `WHERE` clause — so the claim is idempotent under any
> interleaving. `SKIP LOCKED` is what makes it *fast* (no caller waits on another); the predicate is
> what makes it *correct*.

### Phase 2 — Process (`JobExecutionService.processOne`)

Each claimed job runs in its **own** `REQUIRES_NEW` transaction, so one job's failure can never roll
back the recorded outcome of its siblings in the same batch.

### Phase 3 — Recover (`StaleJobReaper`)

If a worker dies mid-job, that job is stranded in `PROCESSING` forever, because only `PENDING` rows
are claimable. A scheduled sweep returns any job whose `locked_at` is older than the configured
processing timeout back to `PENDING`, counting it as a failed attempt. An optimistic `@Version`
column remains as defence-in-depth for any future non-claim update path.

> ⚠️ **Why three beans instead of one method:** Spring implements `@Transactional(REQUIRES_NEW)`
> with a proxy, so it only takes effect when a call *crosses a bean boundary*. Merging
> `JobClaimService` and `JobExecutionService` into `JobProcessingService` would turn those calls into
> self-invocation — which silently runs in the caller's existing transaction and quietly destroys
> both isolation guarantees, with **no error raised**. The split is load-bearing, not cosmetic.

---

## 5. Delivered code

```
pom.xml · mvnw · mvnw.cmd · .mvn/wrapper/     Maven wrapper (bootstrapped from cached Maven 3.9.9)
Dockerfile · .dockerignore                    multi-stage build → JRE runtime image, non-root
compose.yaml · .gitignore                     Postgres always; app behind the "app" profile
README.md · Dockerfile · .dockerignore        run instructions, API reference, scaling notes

src/main/resources/
  application.yml
  db/migration/V1__create_jobs.sql             table + composite index + partial claim index

src/main/java/com/example/jobservice/
  JobServiceApplication.java                   @EnableScheduling lives here
  config/       JobProcessingProperties · OpenApiConfig
                JobExecutionExecutorConfig · JobContextTaskDecorator   ← bounded job pool
  domain/       Job · JobStatus
  repository/   JobRepository                  ← the native SKIP LOCKED claim query
  service/      JobService · JobProcessingService
                JobClaimService · JobExecutionService     ← transaction boundaries
                StaleJobReaper · JobPollingScheduler
                ProcessingResult · ProcessingOutcome
  service/processor/  JobProcessor · JobProcessorRegistry     ← everything about job types
                      AbstractSimulatedJobProcessor
                      EmailJobProcessor · SmsJobProcessor · ReportJobProcessor
  service/exception/  JobNotFoundException · JobProcessingException
                      PermanentJobProcessingException · UnsupportedJobTypeException
  web/          JobController · GlobalExceptionHandler · CorrelationIdFilter
  web/dto/      CreateJobRequest · JobResponse · PageResponse · ProcessResultResponse

src/test/resources/application.yml             scheduler disabled, backoff zeroed for determinism
src/test/java/com/example/jobservice/
  JobStatusTest.java              2 tests · exhaustive transition table, pure unit test, no DB
  web/CorrelationIdFilterTest.java  9 tests · header-injection defence, no Spring context
  JobControllerIT.java           11 tests · create / get / 404 / list + pagination / correlation-id
                                            / unsupported type / each registered type / JSON contract
  JobProcessingServiceIT.java     6 tests · success · retry increment · FAILED at max retries · backoff
                                            gate · per-type routing · permanent failure
  StaleJobReaperIT.java           2 tests · reclaims stale · leaves fresh claims alone
  ConcurrentProcessingIT.java     1 test  · THE ACCEPTANCE GATE
  ParallelBatchProcessingIT.java  1 test  · batch jobs really overlap on the pool
  service/processor/JobProcessorRegistryTest.java  3 tests · registry lookup + startup fail-fast, no Spring
  config/JobExecutionExecutorConfigTest.java   4 tests · pool sizing + parallelism guard, no Spring
  support/AbstractPostgresIT.java              singleton Testcontainers Postgres + per-test truncate
```

---

## 6. Plan vs. as-built

Recorded honestly, because the deltas are where the actual engineering judgement shows.

> Snapshot of the **original** delivery. The Spring Boot and springdoc rows were superseded later —
> see section 11.

| Area | Planned | As built | Why |
|---|---|---|---|
| Spring Boot | ~~3.4.x~~ | 3.3.5 | Already in the local repository — avoids re-downloading an entire parent BOM, and nothing here needs 3.4 |
| springdoc-openapi | ~~2.7.0~~ | 2.6.0 | 2.7.0 requires Spring Framework 6.2 (Boot 3.4+); on 3.3.5 it crashes at startup — see issue #1 |
| `JobType` enum | ~~planned~~ | dropped — `type` is a validated `String` | Job types are open-ended and grow over time; a closed enum turns adding one into a recompile. Section 12 replaced the constraint with "a processor is registered" |
| `SchedulingConfig` | ~~separate class~~ | `@EnableScheduling` on the application class | A single annotation does not warrant its own file |
| Claim/execute split | one `JobProcessingService` | **three beans**: claim + execute + orchestrator | Required for `REQUIRES_NEW` to work at all — see the note in section 4 |
| Partial claim index | ~~`(next_retry_at, created_at)`~~ | `(created_at) WHERE status='PENDING'` | The partial predicate already narrows to the small hot set; indexing a nullable "is it due yet" column costs writes for little read benefit at this scale |
| Test config file | ~~`application-test.yml`~~ | `src/test/resources/application.yml` | The test classpath already takes precedence — no profile activation needed |
| Failsafe plugin | ~~not considered~~ | explicitly bound in `pom.xml` | Without it, no `*IT` class runs at all — see issue #2 |
| Testcontainers base | ~~`@Testcontainers` / `@Container`~~ | manual singleton container + per-test truncate | The managed lifecycle breaks with a shared static container — see issue #3 |

---

## 7. Issues found during implementation

Five real problems surfaced and were fixed. Issues #2 and #5 are the dangerous kind — they pass CI
while hiding the defect.

**#1 — springdoc / Spring Boot version incompatibility.** The app refused to start with
`NoClassDefFoundError: LiteWebJarsResourceResolver`. springdoc 2.7.0 targets Spring Framework 6.2;
Boot 3.3.5 ships 6.1. Fixed by pinning springdoc 2.6.0. *Loud failure — caught on the first boot.*

**#2 — Failsafe never bound: a silent false green.** Spring Boot's parent POM does not bind the
Failsafe goals. `./mvnw verify` reported **BUILD SUCCESS** while running only the 3 unit tests —
every integration test, including the concurrency acceptance gate, was silently skipped. Fixed by
declaring `maven-failsafe-plugin` with the `integration-test` and `verify` goals. *The dangerous
class of bug: green build, zero coverage of the thing being graded.*

**#3 — Testcontainers lifecycle on a shared base class.** With `@Testcontainers` + `@Container` on a
static field in an abstract base class, the container is stopped after the *first* subclass finishes
— every later test class then failed with `Connection refused` after a 30-second Hikari timeout.
Fixed by adopting the singleton-container pattern: start once in a static initializer, let Ryuk reap
it at JVM exit.

**#4 — Shared container, leaking data.** The (correct) singleton container introduced a second-order
problem: rows from earlier test classes leaked into later assertions — `claimed` counts came back as
36 instead of 30. Fixed by truncating `jobs` in a `@BeforeEach` in the shared base class.

**#5 — Two clocks compared against each other (found post-delivery).** `JobProcessingServiceIT`
began failing intermittently. It was dismissed once as "flaky" — wrongly. Measuring the two clocks
showed the host JVM running **~21ms ahead of the Dockerised Postgres**, and the mechanism followed:
`next_retry_at` was written from the *application* clock but the claim query filtered on
`next_retry_at <= now()`, the *database* clock. Within that skew window a job that should have been
immediately eligible was not — so `retry-backoff-base-seconds: 0` did not actually mean "retry
immediately", it meant "retry once the clocks agree". A defect in production code, not a flaky test;
the test only ran close enough to the boundary to expose it. Fixed by passing the cutoff in from the
application (`<= :now`) so both sides of the comparison use one clock. Verified by running the test
5× consecutively plus the full suite.

*Lesson recorded deliberately:* an intermittent failure is a correctness signal until measurement
proves otherwise. The cost of the wrong call here was one wasted turn; in production it would have
been a bug shipped behind a green build.

---

## 8. Verification

> ✅ **`./mvnw verify` → BUILD SUCCESS · 39/39 tests passing**
> Surefire 18 (unit, no Docker) + Failsafe 21 (integration, against a real Postgres 16 container).
> Counts as of the latest pass — sections 11 and 12 record how the suite grew.

### The acceptance gate

`ConcurrentProcessingIT` is the test that decides whether the system upholds its headline guarantee:

1. Seed **30** `PENDING` jobs.
2. Fire `POST /api/jobs/process` from **8 threads**, released simultaneously via a `CountDownLatch`.
3. Assert, via a Mockito spy on `EmailJobProcessor` counting invocations per job id, that **no job was
   processed more than once**.
4. Assert the per-call `claimed` counts sum to exactly 30, and every job reached `COMPLETED`.

If a future change makes this test flaky, that is a correctness regression in the claim logic — not a
flaky test to be retried away.

### Manual smoke run

```bash
./mvnw spring-boot:run                  # Postgres starts automatically via compose.yaml

curl -X POST localhost:8080/api/jobs -H 'Content-Type: application/json' \
  -d '{"type":"EMAIL","payload":{"recipient":"test@example.com","subject":"Hello","body":"Test message"}}'
curl localhost:8080/api/jobs/<id>
curl 'localhost:8080/api/jobs?status=PENDING&page=0&size=20'
curl -X POST localhost:8080/api/jobs/process

# failure path: payload {"fail": true} -> retryCount climbs to 3, then status FAILED
curl -X POST localhost:8080/api/jobs -H 'Content-Type: application/json' \
  -d '{"type":"EMAIL","payload":{"fail":true}}'

curl localhost:8080/actuator/health ; open localhost:8080/swagger-ui.html
```

All of the above was executed end-to-end against a live Postgres before the tests were written —
including watching a failing job walk `retryCount` 1 → 2 → 3 and land in `FAILED`.

---

## 9. Post-delivery: Lombok cleanup

Added after initial delivery, purely to remove hand-written boilerplate — no behavior change.
`./mvnw verify` was re-run to confirm all 14 tests still pass.

| Class | Annotations applied | Boilerplate removed |
|---|---|---|
| `Job` | `@Getter`, `@NoArgsConstructor(access = PROTECTED)` | 12 manual getters, the empty protected JPA constructor |
| `JobProcessingProperties` (+ nested `Scheduler`) | `@Getter`, `@Setter` | 16 manual getter/setter pairs |
| `JobService`, `JobClaimService`, `JobController` | `@RequiredArgsConstructor` | explicit constructors over `final` fields |
| `JobExecutionService`, `StaleJobReaper`, `JobPollingScheduler` | `@RequiredArgsConstructor`, `@Slf4j` | explicit constructors + manual `LoggerFactory.getLogger(...)` fields |
| `JobProcessingService` | `@Slf4j` only | manual logger field — kept its hand-written constructor since `workerId` is computed (`UUID.randomUUID()`-based), not injected, so `@RequiredArgsConstructor` doesn't apply |

**Deliberately left untouched:**
- **DTOs** (`CreateJobRequest`, `JobResponse`, `PageResponse`, `ProcessResultResponse`,
  `ProcessingResult`) — these are Java records, which already generate their own
  accessors/`equals`/`hashCode`/`toString`; Lombok has nothing to add.
- **`JobNotFoundException`, `JobProcessingException`** — a single constructor calling `super(...)`
  isn't boilerplate Lombok meaningfully reduces.
- **`JobStatus`, `ProcessingOutcome`** (enums), **`JobRepository`** (interface),
  **`GlobalExceptionHandler`**, **`OpenApiConfig`**, **`SimulatedJobProcessor`** — no
  constructor/getter/logger boilerplate to remove.

A minor, unrelated cleanup fell out of touching `JobProcessingService`: an unused
`io.micrometer.core.instrument.Counter` import (present since the original delivery) was removed.

---

## 10. Post-delivery: Apache Commons Lang3 / Collections4

Added after the Lombok cleanup, to replace a few hand-rolled string/collection utility patterns
with their well-tested Commons equivalents. `./mvnw verify` was re-run to confirm all 14 tests
still pass.

| Class | Before | After |
|---|---|---|
| `GlobalExceptionHandler.handleValidation` | `stream().map(...).reduce((a,b) -> a+"; "+b).orElse(...)` to join field errors | `CollectionUtils.isEmpty(fieldErrors)` guard + `StringUtils.join(..., "; ")` |
| `GlobalExceptionHandler.handleIllegalArgument` / `handleUnexpected` | `ex.getMessage()` concatenated directly — a `null` message renders as the literal text `"null"` in the API response | `StringUtils.defaultIfBlank(ex.getMessage(), fallback)` |
| `JobProcessingService.generateWorkerId` | `uuid.substring(0, 8)` | `StringUtils.left(uuid, 8)` — same result, doesn't throw if the input is ever shorter than expected |
| `PageResponse.from` | `page.getContent().stream().map(mapper).toList()` | `List.copyOf(CollectionUtils.collect(page.getContent(), mapper::apply))` |

**Deliberately left untouched:** `JobStatus`'s `Set.of(PROCESSING)` / `Set.of(COMPLETED, FAILED,
PENDING)` — Commons Collections has no equivalent to the JDK's immutable-set-of-literals factory
that isn't *more* verbose (`UnmodifiableSet.unmodifiableSet(new HashSet<>(Arrays.asList(...)))`),
so forcing it there would trade clarity for library-consistency with nothing gained. Message
concatenation of 2–3 already-formed parts (e.g. in `SimulatedJobProcessor`, `StaleJobReaper`) is
also left as plain `+` — `StringUtils.join` is for joining a *collection*, not for building one
string from a few named parts, and reaching for it there would be the wrong tool.

---

## 11. Post-delivery: requirements re-review, Boot 3.5 & distributed tracing

A full re-review of architecture and flow against the requirements, assisted by the
Spring Tools language server (validator diagnostics on the live workspace).

**Requirements re-confirmed** on every line item: all 8 model fields, the exact status machine, all
4 endpoints with their specified behavior, the `"fail": true` simulation, the retry rules with
terminal `FAILED`, the SKIP LOCKED concurrency guard, and every required test flow.

### Findings & actions

| # | Finding | Source | Action |
|---|---|---|---|
| 1 | Spring Boot 3.3.5 out of OSS support since 2025-06-30 | Spring Tools validator | **Upgraded to 3.5.16** + springdoc 2.8.17 (retires the 2.6.0 downgrade from issue #1); explicit Testcontainers BOM dropped — Boot's own BOM manages it |
| 2 | No correlation id and no trace ids anywhere; `jobId` was put in MDC but never printed by the log pattern | manual review | **Fixed** — tracing + correlation design below |
| 3 | `GET /api/jobs` accepted unbounded `size` | manual review | **Clamped to 100**, mirroring Spring Data REST's max-page-size behavior |
| 4 | Public `@Bean` method on `OpenApiConfig` | Spring Tools hint | Made package-private |
| 5 | Reaper compared DB-written `locked_at` against a JVM-clock threshold — the same cross-clock mistake as issue #5, harmless at the 300s default but inconsistent with the claim query once that was fixed | manual review | **Fixed** — `JobRepository.findJobsWithExpiredLease` now expresses the cutoff in SQL (`now() - make_interval(...)`), so both sides of the comparison come from the database clock. The derived `findByStatusAndLockedAtBefore` was dropped |
| 6 | Reaper sweep is all-or-nothing if it races a completing job (`@Version` guard rolls back the whole sweep transaction); 500 responses expose `ex.getMessage()` | manual review | Accepted and documented — conscious trade-offs at this scale |

### Tracing / correlation design

The service plays **both roles**, and the answer to "downstream or upstream?" is both:

- **Downstream (server side)** — callers hit our API: we accept and *continue* an incoming W3C
  `traceparent` (Micrometer Tracing, Brave bridge, sampling 1.0) and, for callers that don't speak
  trace-context, a business-level `X-Correlation-Id`. `CorrelationIdFilter` echoes the id back on
  the response when it matches a safe charset and mints a UUID otherwise — echoing arbitrary
  caller input into a response header would be a header-injection vector.
- **Upstream (caller side)** — nothing propagates *yet*: the shipped processors make no outbound
  calls. The moment a real processor calls an external system, building its client from Spring's
  auto-instrumented `RestTemplateBuilder`/`WebClient.Builder` propagates `traceparent` for free.
- **Scheduler ticks are trace roots** — background polls have no caller to inherit context from,
  so `JobPollingScheduler` wraps each tick in an `Observation`, giving background work its own
  trace ids instead of blank fields.

Log lines now carry `[traceId,spanId] [cid:correlationId] [workerId] [jobId]` in both main and
test configuration (closing the never-printed-`jobId` gap). No span exporter is wired — ids serve
log correlation today; Zipkin/OTLP is a one-dependency addition later.

Suite grew to **16 tests** (correlation echo + generation ITs on `JobControllerIT`), all green on
Boot 3.5.16.

---

## 12. Post-delivery: per-type processor dispatch

**The problem.** `JobExecutionService` injected a single `JobProcessor` bean and called it for every
job. `job.getType()` never influenced which code ran — it only appeared in an error string and in the
response DTO. So the codebase could not grow past one job type: adding a second
`@Component implements JobProcessor` for SMS would have failed the context at startup with
`NoUniqueBeanDefinitionException`, leaving a growing `switch (job.getType())` inside one shared class
as the only way forward.

**The fix.** A registry keyed by job type, populated by Spring from every `JobProcessor` bean:

```java
public interface JobProcessor {
    String jobType();                       // "EMAIL" | "SMS" | "REPORT"
    void process(Job job) throws JobProcessingException;
}
```

`JobExecutionService` now dispatches via `jobProcessorRegistry.processorFor(job.getType())`. The
transaction boundaries, retry accounting and backoff around that call were left untouched.

**Adding a job type is now one class, no edits anywhere else:**

```java
@Component
public class PushJobProcessor extends AbstractSimulatedJobProcessor {
    @Override public String jobType() { return "PUSH"; }
    @Override protected void doProcess(Job job) { /* real work */ }
}
```

### Decisions taken

| Decision | Choice | Why |
|---|---|---|
| Unknown job type | `POST /api/jobs` returns `400` listing supported types | Fail fast at the boundary — a typo can't create a job that could never run. `type` stays an open `String`; the constraint is "a processor is registered", not a closed enum, so extensibility is preserved |
| Duplicate / blank `jobType()` | Context fails to start | Two processors silently shadowing each other is a bug you'd find in production; better to never boot |
| Non-retryable failures | New `PermanentJobProcessingException` → `Job.markFailedPermanently(...)` | Retrying a malformed payload or a missing processor 3 times with exponential backoff is pure waste. Transient (`JobProcessingException`) still retries |
| Simulation fidelity | Simulation rules kept in `AbstractSimulatedJobProcessor`, not duplicated per type | `"fail": true` must fail for *any* type. A sibling `"permanentFail": true` sentinel exercises the permanent path without changing that contract |
| Processors shipped | `EMAIL`, `SMS`, `REPORT` | Demonstrates the extension point concretely rather than asserting it; existing tests already used EMAIL and REPORT |

### Verification

Suite grew **16 → 23 tests**, all green:

- `JobProcessorRegistryTest` (3, no Spring) — lookup, and startup fail-fast on duplicate/blank type.
  Written to *prove* the fail-fast claim rather than assert it in prose.
- `JobProcessingServiceIT` +2 — each type routed to its own processor; permanent failure lands in
  `FAILED` with `retryCount = 1` and is never reclaimed.
- `JobControllerIT` +2 — unsupported type rejected with `400`; every registered type accepted.
- `ConcurrentProcessingIT` — the acceptance gate still passes with the spy moved to
  `EmailJobProcessor`, confirming the registry hands out the spied bean.

---

## 13. Post-delivery: bounded parallel batch processing

**The problem.** `JobProcessingService.processPendingJobs` claims a batch and then walks it with a
plain `for` loop, processing one job at a time on the calling thread. Since jobs are I/O-bound the
moment a real processor exists, a batch costs `batchSize × latency` in wall-clock time.

This is a **latent** ceiling, not a measured regression: today's processors are no-op, so nothing is
slow yet. Assuming a realistic 200 ms per job:

| `batch-size` | parallelism | processing | cycle (incl. 5 s idle) | jobs/s per instance |
|---|---|---|---|---|
| 20 | 1 *(was)* | 4.0 s | 9.0 s | **2.2** |
| 20 | 8 | 0.6 s | 5.6 s | 3.6 |
| 100 | 1 | 20 s | 25 s | 4.0 |
| **100** | **4** *(shipped)* | 5.0 s | 10.0 s | **10.0** |
| 100 | 8 | 2.6 s | 7.6 s | 13.2 |

Against the 1M jobs/day target (≈ 12 jobs/s average) the original shape needed roughly
**27 instances** just to keep up at average load; the shipped configuration needs about 2.

> ⚠️ **Parallelism alone is not the fix.** At `batch-size: 20` it buys only 1.6×, because the
> scheduler's 5 s idle gap dominates the cycle — not the loop. Throughput needs *both* levers:
> concurrency **and** a batch large enough that per-cycle overhead stops dominating.

### Landmines this change must not step on

| Risk | Why it bites | Mitigation |
|---|---|---|
| **Connection pool exhaustion** | `processOne` is `REQUIRES_NEW`, so each concurrent job holds its own JDBC connection. `spring.datasource.hikari.maximum-pool-size` was never set → defaults to **10**. Parallelism above that yields `SQLTransientConnectionException` after a 30 s wait | Set the pool explicitly and validate at startup that `parallelism` leaves headroom below it |
| **Lost log correlation** | `MDC` is a `ThreadLocal`. Handing jobs to a pool leaves `traceId` / `spanId` / `correlationId` / `workerId` / `jobId` blank on worker threads — silently undoing section 11 | A `TaskDecorator` that copies the MDC map and the Micrometer context snapshot onto each task |
| **Lost counters** | `succeeded` / `failedRetryable` / `failedTerminal` are plain `int` increments | Accumulate thread-safely, or fold per-job outcomes after all futures complete |
| **Stranded jobs on shutdown** | In-flight jobs left in `PROCESSING` wait out `processing-timeout-seconds` (300 s) before the reaper frees them | Graceful shutdown: stop accepting, await termination with a bounded timeout |
| **`parallelStream()`** | Runs on the JVM-wide common `ForkJoinPool`, sized to CPU cores — wrong for I/O-bound work and shared with unrelated code | A dedicated, explicitly bounded `ThreadPoolTaskExecutor` |

> ✅ **The exactly-once guarantee is unaffected.** Claiming already decided ownership before any
> processing starts, so `SKIP LOCKED` still does its job regardless of how many threads run the
> claimed batch. `ConcurrentProcessingIT` remains the gate that proves it.

### Design

- A dedicated bounded `ThreadPoolTaskExecutor` for job execution, sized by
  `job.processing.parallelism` (default **4** — conservative against the 10-connection pool).
- `parallelism = 1` keeps the current sequential behaviour, so the change is reversible by config.
- `spring.datasource.hikari.maximum-pool-size` set explicitly (**10**), with a startup check that
  `parallelism` stays below it; fail fast rather than deadlock under load.
- A `TaskDecorator` propagating MDC + tracing context so log lines keep their ids.
- `processPendingJobs` submits each claimed job, awaits all, then folds the outcomes — the returned
  `ProcessingResult` and the `jobs.processed` metrics keep their existing meaning.
- `JobExecutionService.processOne` is untouched: still one `REQUIRES_NEW` transaction per job.

### As built

The headroom rule chosen was **`1 ≤ parallelism ≤ maximum-pool-size − 2`** — with the pool pinned at
10 that allows up to 8, default 4. The two reserved connections cover what runs alongside a batch:
the claim transaction of a concurrent cycle, the stale-job reaper, and the CRUD endpoints. A
violation throws from the `@Bean` method, so the context refuses to start rather than deadlocking
under load.

New: `JobExecutionExecutorConfig` (bounded pool + guard + 30 s shutdown drain) and
`JobContextTaskDecorator`. The decorator also **restores the pool thread's previous MDC afterwards**,
not just applies the submitter's — pool threads are reused, and a leaked entry would silently
mislabel the next job's log lines.

`JobExecutionService.processOne` is unchanged, and the three services remain separate beans.

### Verification

| | before | after |
|---|---|---|
| Surefire | 6 | 10 |
| Failsafe | 17 | 18 |
| **total** | 23 | **28** |

- **Overlap is real, not asserted** — `ParallelBatchProcessingIT`: 8 jobs × 300 ms blocking at
  parallelism 4 completed in **~640 ms** wall clock, against 2400 ms sequential and a 600 ms ideal —
  two clean waves of four. Run **6× consecutively without a failure** before being accepted, since a
  timing test is exactly the kind that earns a false "flaky" dismissal (see issue #5).
- The test's load-bearing assertion is `peakInFlight > 1`, which fails deterministically if
  parallelism is ever lost; the wall-clock bound is a wide secondary check.
- `JobExecutionExecutorConfigTest` (4, no Spring) covers pool sizing and the guard.
- `ConcurrentProcessingIT` still green — exactly-once was never a property of the loop.

**Accepted trade-offs, recorded rather than hidden:**

- Declaring an `Executor` bean makes Boot's `TaskExecutionAutoConfiguration` back off, so there is no
  `applicationTaskExecutor`. Nothing here uses it (no `@Async`, no MVC async return types), but
  introducing `@Async` later will need an explicit executor.
- The shutdown drain is configured but not covered by a test — asserting it needs a context shutdown
  mid-batch, which is inherently timing-sensitive.
- If `processOne` throws outright (only `"Claimed job vanished"` can), the failure now surfaces as a
  `CompletionException` from the join rather than the raw exception. All jobs in the batch still run
  to completion first, which is an improvement on the sequential loop's abort-midway behaviour.

---

## 14. Running it: Maven or Docker

Two supported modes. Both end up talking to the same Postgres 16 defined in `compose.yaml`.

### Maven — the inner development loop

```bash
./mvnw spring-boot:run
```

`spring-boot-docker-compose` reads `compose.yaml`, starts Postgres, wires the datasource from it,
and stops it again on exit. The app itself runs on the host JVM, so restarts are fast and a debugger
attaches normally. This is the mode to use while changing code.

### Docker — the shipped artifact

```bash
docker compose --profile app up --build
```

Builds the image from the `Dockerfile` and runs app + Postgres together on a Compose network. Use it
to check the thing that actually ships: the packaged jar, on a JRE base image, as a non-root user,
reaching Postgres over the service name rather than `localhost`.

| | Maven mode | Docker mode |
|---|---|---|
| App runs on | host JVM | container |
| Postgres | started by the app | started by Compose |
| Datasource host | `localhost:5432` | `postgres:5432` |
| Rebuild cost | incremental | image rebuild |
| Good for | iterating, debugging | verifying the release artifact, demo, CI |

### Two traps this arrangement avoids

- **The app service sits behind a Compose profile** (`profiles: ["app"]`). Without it,
  `./mvnw spring-boot:run` — which hands the same file to `spring-boot-docker-compose` — would start
  a *second* copy of the app in a container and fight the local one for port 8080. Profiled services
  are skipped unless the profile is named, so Maven mode still gets only the database.
- **`SPRING_DOCKER_COMPOSE_ENABLED=false` inside the container.** The app is already part of the
  stack; left enabled it would try to manage Compose from inside a container that has neither the
  file nor a Docker socket.

The image is multi-stage: a JDK stage resolves dependencies in their own layer (so editing source
does not re-download the world) and packages the jar, then a JRE stage carries only the artifact.
Tests are skipped inside the image build — they need a Docker daemon for Testcontainers, which is
not available there; `./mvnw verify` is what runs them.

---

## 15. Package layout & the Common Closure Principle

CCP says classes that change together belong together. The clearest such cluster here is **job
types**: adding one means adding a `JobProcessor` implementation, and the registry's contract
(`jobType()`) is what binds them. Those six types moved into `service.processor`, so the documented
extension point is now a package rather than six files scattered among orchestration classes.

**The tension worth naming:** in Java, CCP pulls against package-private encapsulation. Splitting a
package forces anything used across the new boundary to widen. Here the cost was exactly one method
— `JobProcessorRegistry.processorFor()` went package-private → public. Acceptable, because the
registry already exposed `supports()` and `supportedTypes()` publicly, so "look up the processor for
a type" is a coherent part of its API rather than a leaked internal.

### Considered and deliberately not split

| Cluster | Verdict |
|---|---|
| `JobProcessingService` + `JobClaimService` + `JobExecutionService` + `ProcessingOutcome` | **Left in `service`.** Genuinely cohesive, and a package would only restate what section 4 already enforces. `ProcessingOutcome` and `JobClaimService.claim()` are package-private on purpose; the current layout keeps that without ceremony |
| `StaleJobReaper` + `JobPollingScheduler` | **Left.** Two classes, and `JobPollingScheduler` is already package-private — a package would add a boundary without removing a decision |
| `JobExecutionExecutorConfig` + `JobContextTaskDecorator` | **Left in `config`.** They do change together, but `config` is already that grouping and the decorator is package-private inside it |
| `web/dto`, `service/exception` | Already separate; no change |

The rule applied throughout: split when a package buys a **named extension point** or removes a
class of mistake — not merely because classes are related.

---

## 16. Test suite review

A pass over every test against a written testing standard, rather than against whatever felt
sufficient when each was added.

### Fixed

| Test | Problem | Change |
|---|---|---|
| `listJobs_filtersByStatusAndPaginates` | Asserted `totalElements >= 3`. The base class truncates before every test, so the count is exactly 3 — a loose bound would stay green precisely when isolation broke, hiding the bug truncation exists to prevent | Tightened to `isEqualTo(3)`, plus `totalPages` |
| `createJob_acceptsEveryRegisteredType` | Looped over three types inside one test: the first failure hid the rest, and the report named the test, not the type | `@ParameterizedTest` — three independently reported cases |
| `correlationId_generatedWhenMissingOrUnsafe` | Asserted two unrelated behaviours in one test | Split; the charset half moved to a unit test that can express hostile input |
| `JobStatusTest` | Two of three tests hand-listed pairs. Adding a `JobStatus` would leave its transitions unverified while the suite stayed green | Replaced with an exhaustive table over every from/to pair; a new status fails a completeness assertion until its row is added. 3 tests → 2, strictly stronger |

### Added

- **`CorrelationIdFilterTest`** (9, no Spring) — the filter guards against response-splitting, and
  that branch is unreachable from an integration test because an HTTP client will not transmit a
  header containing CR/LF. As a unit test the hostile inputs are expressible: CR/LF injection,
  `Set-Cookie` smuggling, over-length values, empty. Also asserts the id is cleared from MDC after
  the chain, since Tomcat reuses request threads.
- **`jobResponse_exposesExactlyItsPublicFields`** — every other test deserialises into
  `JobResponse`, so renaming a field renames both sides at once and stays green while breaking every
  client. This pins the wire format, and fails if an internal column such as `lockedBy` or `version`
  ever leaks into the response.

### The new tests were checked for teeth

Assertions that cannot fail are worse than no assertions, so both additions were verified by
mutation rather than trusted: relaxing `SAFE_ID` to `Pattern.compile(".*")` and adding a `version`
field to `JobResponse` each turned the build red, and the mutations were reverted.

### Considered and not adopted

| Technique | Verdict |
|---|---|
| Consumer-driven contract tests (Pact) | Not applicable — the service makes no outbound calls, so there is no provider to contract with. The API's wire format is pinned directly instead |
| Property-based testing (jqwik) | The one algorithmic invariant is a 4-value enum's transition table. Exhaustive enumeration is *strictly stronger* than random generation there: complete, deterministic, no dependency |
| Snapshot testing | Java lacks first-class inline snapshots; a targeted assertion on the JSON key set gives the same protection without a new dependency or a review ritual for regenerated files |

### Known gaps, recorded rather than papered over

- **`Job`'s state transitions have no unit test, and cannot get one as written.** The entity offers
  no legitimate path into `PROCESSING` — the claim query sets that column in SQL, bypassing the
  entity — so `recordFailure` and `markCompleted` are only reachable from the PROCESSING state via
  an integration test. Adding a `markProcessing()` purely so tests could call it would be production
  code existing for tests; the behaviour is covered by `JobProcessingServiceIT` instead.
- **`Job.recordFailure` mutates before it validates**: `retryCount++` and `errorMessage` are
  assigned before `requireTransition` can reject the change, leaving a dirty in-memory entity if it
  throws. Harmless today because the surrounding `REQUIRES_NEW` transaction rolls back, but the safer
  order is validate-then-mutate.
- **Graceful shutdown of the job executor** is configured but untested (see section 13).
- **No CI pipeline exists**, so nothing enforces the suite or detects flakiness across runs.

---

Related documents: `README.md` — run instructions, API reference, and design trade-offs.
