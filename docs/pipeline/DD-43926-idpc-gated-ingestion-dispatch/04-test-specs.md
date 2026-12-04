# Test Specs: Nightly batch document fetch (`FETCH_DOCUMENTS_BATCH`) + wait task (DD-43978)

> **Stage 4 — Test Specs** · Service: `cp-case-document-knowledge-service` (CDKS)
> **Jira:** [DD-43978](https://hmcts.atlassian.net/browse/DD-43978) (parent DD-43976, spike DD-43926)
> **Story:** [`03-stories.md` § DD-43978](./03-stories.md#dd-43978--nightly-batch-document-fetch-fetch_documents_batch--wait-task) (AC1–AC17, Decisions 1–8)
> **Design:** [`02-design.md` §7](./02-design.md#7-part-1--nightly-batch-fetch-wait-for-all-batches-then-hand-over-dd-43978) (v3) · **ADR:** [ADR-004](../adrs/DD-43926-idpc-gated-ingestion-dispatch.md#adr-004-nightly-only--parallel-batch-tasks-find-idpcs-one-wait-task-hands-over-all-or-nothing)
>
> **Written prospectively (A-TDD).** No implementation exists yet. Every scenario names a test *to
> write* ("To be proven by"), not a test that passed. Class names for new production code follow the
> design (`FetchDocumentsBatchTask`, `AwaitDocumentFetchBatchesTask`,
> `ProgressionClient.getCourtDocumentsForCases`, `IdpcAvailabilityService.findNewIdpcDocuments`). Where
> the design does not name a class (the hand-over logic, the batch-row repository) this document says
> "hand-over component" / "batch repository"; Stage 5 picks the names.
>
> **Scope:** nightly discovery only, `is-hearing-for-cases-enabled = true`, behind
> `cdk.ingestion.document-batch-dispatch.enabled`. No contract tests (no API or OpenAPI change;
> `src/pactVerificationTest/` untouched). No accessibility tests (backend only).

---

## 1. Test data rules

- **Synthetic data only.** No real case IDs, URNs, names, court references or document content in
  stubs, seeds, fixtures or assertions (CLAUDE.md hard rule).
- **IDs.** Integration tests generate fresh `UUID.randomUUID()` values per test, as the existing ITs do
  (`NightlyDiscoverySchedulerLiveTest`, `RetrieveMaterialAndUploadRagDocumentReferenceLiveTest`), so
  tests sharing the compose database never collide. The fixed IDs below are **labels** used in this
  document and in unit tests only:

  | Label | Synthetic value |
  |---|---|
  | Case A … F | `11111111-1111-4111-8111-00000000000a` … `…00000000000f` |
  | Defendant 1 … 3 | `33333333-3333-4333-8333-000000000001` … `…000000000003` |
  | Court document 1 … n | `44444444-4444-4444-8444-00000000000n` |
  | Material 1 … n | `55555555-5555-4555-8555-00000000000n` |
  | Run 1, Run 2 | `aaaaaaaa-aaaa-4aaa-8aaa-000000000001`, `…000000000002` |
  | System user (`cppuid`) | `00000000-0000-0000-0000-000000000001` (already in compose: `CASEDOCUMENTKNOWLEDGE_SYSTEM_USER_ID`) |
  | Material file label | `idpc-bundle.pdf` (as design §7.5) |

- **Document types.** IDPC = `41be14e8-9df5-4b08-80b0-1e670bc80a5b` (`application-clients.yml`,
  `doc-type-id`). Non-IDPC = `99999999-9999-4999-8999-999999999999` (synthetic; anything other than the
  IDPC type is dropped by the existing `ProgressionDtoMapper`). **v3.1:** the batch stubs match only when
  `documentTypeId=<IDPC>` is sent, and return IDPC documents only (Progression filters), so IT-01 no
  longer includes a non-IDPC document for case B.
- **Hearing dates.** Fixed future dates (e.g. `2026-12-14`, `2026-12-15`); no real listing.

### 1.1 WireMock stub shapes (described; Stage 5 writes them)

All stubs are registered from Java helpers (new methods on the existing
`src/integrationTest/.../stub/ProgressionQueryApiStub` and `HearingQueryApiStub`), not as static
mapping files, so each test owns its own IDs. Path for all Progression stubs:
`/progression-query-api/query/api/rest/progression/courtdocumentsearch`.

> **Priority hazard.** The static mapping `wiremock/mappings/court_document_search.json` answers
> **every** `courtdocumentsearch` call (priority 10, `caseId` matches `.*`) with a canned IDPC for a
> fixed case. Every new batch stub must use `.atPriority(1)` and match narrowly on this test's own case
> IDs, as `RetrieveMaterialAndUploadRagDocumentReferenceLiveTest` does for `/document-upload`.

| Helper (new) | Request match | Response |
|---|---|---|
| `HearingQueryApiStub.stubGetHearingCasesForDayReturnsHearingCases(centre, room, caseIds…)` | `hearing-cases-for-day`, any `date` (like the existing single-case helper) | One `hearingCases` item for the seeded centre/room with all given `prosecutionCases`, in the given order. Because it answers every calculated date, each case is listed once per date → natural duplicates for AC2. |
| `ProgressionQueryApiStub.stubCourtDocumentsForBatch(caseIds, body)` | `caseId` **equalTo** the comma-joined list, no spaces, in batch order (`NightlyEntryTaskPlanner` order, decision T3); priority 1 | 200, `Content-Type: application/json`, body as below |
| `ProgressionQueryApiStub.stubCourtDocumentsForBatchWithDelay(caseIds, body, ms)` | as above | as above, `withFixedDelay(ms)` (ms well under `CP_CDK_CQRS_READ_TIMEOUT_MS` = 15000) |
| `ProgressionQueryApiStub.stubCourtDocumentsForBatchFailsOnceThenOk(caseIds, body)` | as above, WireMock scenario (`inScenario` / `whenScenarioStateIs` / `willSetStateTo`) — **new pattern for this suite** | 1st call 500, then 200 with body |
| `ProgressionQueryApiStub.stubCourtDocumentsForBatchStatus(caseIds, status)` | as above | fixed status (500 always, 400, 429) with a small synthetic JSON error body |

**Response body shape** (`documentIndices[]`, same as `__files/court_document_search_response.json`,
trimmed to the fields the mapper reads): per item `caseIds: [caseX]`, `defendantIds: [defY]`,
`document.courtDocumentId`, `document.documentTypeId` (IDPC or non-IDPC), `document.materials[]` with
`id`, `name` = `idpc-bundle.pdf`, `uploadDateTime`. Variants used below:

- **IDPC for A** — one IDPC item for (A, def 1, material 1).
- **Non-IDPC only for B** — one item for B with the non-IDPC type.
- **Nothing for C** — no item for C.
- **Two versions for A** — two IDPC items for (A, def 1), materials 1 and 2, different `uploadDateTime`
  (latest = material 2).
- **Multi-defendant D** — IDPC items for (D, def 1) and (D, def 2), different `uploadDateTime`
  (shape of the existing `court_document_search_multi_defendant_response.json`, synthetic IDs).

Downstream RETRIEVE stubs (material content, `/document-upload`, Azurite) are the **existing** static
mappings; no change.

### 1.2 Configuration overrides for the compose stack (`docker/docker-compose.integration.yml`, `app`)

| Setting | IT value | Why |
|---|---|---|
| `CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED` | `true` in the main run; `false` in the toggle-off run (§1.4) | Exercise the new path |
| `CP_CDK_INGESTION_DOCUMENT_BATCH_SIZE` | `2` | Two batches from four cases, no need for 51+ stubs |
| `CDK_JOBMANAGER_RETRY_FETCH_DOCUMENTS_BATCH_MAX_ATTEMPTS` / `_DELAY_SECONDS` | `2` / `3` | Retry path runs in seconds |
| `CDK_JOBMANAGER_RETRY_FETCH_BATCHES_AWAIT_MAX_ATTEMPTS` / `_DELAY_SECONDS` | `20` / `3` (~60 s) | Must exceed the batch retry budget plus executor poll lag, so a retried batch can still finish before the wait task gives up |
| `SCHEDULER_NIGHTLY_DISCOVERY_CRON` etc. | unchanged (`0/30 * * * * *`) | Existing |

Env-var names follow the `CP_CDK_*` style (decision T2). Stagger and priority flags stay at their
defaults (off) in compose; their effect is proven in unit tests.

### 1.3 IT conventions used below

- Every IT extends `AbstractHttpLiveTest` (JDBC via `openConnection()`), uses Awaitility
  (`atMost` ≤ 120 s, `pollInterval` 2–5 s) and `WireMock.findAll(getRequestedFor(...))` for the request
  journal, as `NightlyDiscoverySchedulerLiveTest` does.
- **Seams.** Two ways in:
  1. **Scheduler seam** — insert a `discovery_scheduler_configuration` row (existing helper pattern)
     and let the 30 s nightly cron run discovery.
  2. **Jobs-table seam** — insert `document_fetch_batch` rows and `jobs` rows
     (`FETCH_DOCUMENTS_BATCH` / `AWAIT_DOCUMENT_FETCH_BATCHES` / `CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS`)
     directly, as `RetrieveMaterialAndUploadRagDocumentReferenceLiveTest` seeds
     `RETRIEVE_MATERIAL_AND_UPLOAD`. Used where exact batch membership or a stuck row is needed.
- **Finding the run.** The cron fires every 30 s while a test configuration is active, so one test may
  produce several runs. Tests locate **their first run** as the `run_id` whose `cases` jsonb contains
  the test's case IDs with the earliest `run_started_at`, and delete their configuration in `finally`.
- **"RETRIEVE created" signal.** A `case_documents` row for (case, defendant, material) exists (any
  phase) **and** WireMock received `GET …/material/{materialId}/content`.
- **"Wait task finished" signal.** The `AWAIT_DOCUMENT_FETCH_BATCHES` row for the run is no longer in
  `jobs` (task manager removes finished jobs — to be confirmed against `task-manager-service` 1.0.11
  during Stage 5). Negative assertions ("no RETRIEVE") are only made after this signal.
- **Log assertions** are unit-level (`LogCapture`, `src/test/.../dashboard/LogCapture.java`): the IT
  harness does not read container stdout.

### 1.4 Two integration runs (decision T1)

`gradle integration` runs the IT suite **twice** against the compose stack:

| Run | `CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED` | Tests |
|---|---|---|
| Main | `true` | Every IT except those tagged `toggle-off` |
| Toggle-off | `false` | Only ITs tagged `toggle-off`: the existing `NightlyDiscoverySchedulerLiveTest`, unchanged apart from the tag |

Stage 5 adds the JUnit tag, a second `integration` task (or a parameterised one) in `build.gradle`, and
the env override for the second compose start. Both runs must pass for `check`/`build`.

---

## 2. Integration test scenarios (`src/integrationTest/`)

**Minimal set (03-Dec-2026, at the service owner's request):** three new ITs, in one new class
`uk.gov.hmcts.cp.cdk.scheduler.NightlyDiscoverySchedulerBatchDispatchLiveTest`, all through the
scheduler seam. Everything else is covered by unit tests (§3) or by **existing ITs, unchanged**:

- Toggle off: the existing `NightlyDiscoverySchedulerLiveTest` (tagged `toggle-off`) in the toggle-off run (§1.4).
- Intraday and manual flows with the toggle on: the existing `IntradayDiscoverySchedulerLiveTest`,
  `IngestionProcessByCaseHttpLiveTest` and `IngestionProcessHttpLiveTest` in the main run.
- RETRIEVE onwards: existing ITs, unchanged.

**IT-01 — Two batches; RETRIEVE only for IDPC cases, only after both batches are COMPLETED** *(AC1–AC6, AC9, AC15)*
- **Given** the toggle is on, batch size 2, and the hearing stub lists cases A, B, C, D
- **And** batch {A, B} returns "IDPC for A" + "non-IDPC only for B"; batch {C, D} returns "nothing for
  C" + "IDPC for D" with a fixed delay of 10 s
- **When** the nightly cron fires
- **Then** the run has 2 `document_fetch_batch` rows with the same `run_id`, `batch_count` = 2
- **And** while row 2 is `PENDING`, row 1 is `COMPLETED` with one `idpc_documents` item (A), and there is
  no `case_documents` row for A yet
- **And** once both rows are `COMPLETED`, a `case_documents` row and a material-content request exist for
  A and D only; none for B or C
- **And** each `courtdocumentsearch` request has a comma-joined `caseId` and no `defendantId`.
- **To be proven by:** `NightlyDiscoverySchedulerBatchDispatchLiveTest.twoBatches_handOverOnlyIdpcCases_afterAllCompleted`

**IT-02 — One batch gets a 4xx: nothing created for the whole run** *(AC8, AC10)*
- **Given** batch {A, B} returns "IDPC for A"; batch {C, D} returns 400
- **When** the cron fires and the wait job has finished
- **Then** row 1 is `COMPLETED`, row 2 is `FAILED` with `failure_reason` = `CLIENT_ERROR_4XX`, and batch
  {C, D} received exactly 1 request
- **And** there is no `case_documents` row for A and no material-content request.
- **To be proven by:** `NightlyDiscoverySchedulerBatchDispatchLiveTest.clientErrorInOneBatch_noRetrievalForWholeRun`

**IT-03 — 500 then 200: batch retried, then handed over** *(AC7, AC9)*
- **Given** batch {A, B} returns "IDPC for A"; batch {C, D} returns 500 once (WireMock scenario), then "IDPC for D"
- **When** the cron fires
- **Then** batch {C, D} received 2 requests, both rows end `COMPLETED`, and RETRIEVE is created for A and D.
- **To be proven by:** `NightlyDiscoverySchedulerBatchDispatchLiveTest.serverErrorThenOk_batchRetried_thenHandedOver`

---

## 3. Unit test scenarios (`src/test/`, JUnit 5 + Mockito + AssertJ) — minimal set

| ID | Class | Scenario | AC |
|---|---|---|---|
| UT-01 | `DiscoveryServiceBatchDispatchTest` (new) | 120 cases (one listed twice), size 50 → 3 `PENDING` rows (50/50/20, same `runId`, `batchCount` 3), 3 batch jobs at one start time with exactly the agreed keys, then one wait job; no CHECK | AC1, AC2 |
| UT-02 | `DiscoveryServiceBatchDispatchTest` | Zero cases → nothing created; log `casesListed=0, batchesCreated=0` | AC1, T5 |
| UT-03 | `ProgressionClientImplTest` (extend) | One call, `caseId=A,B` (no spaces, no `defendantId`), system-user and Accept headers; keeps the latest per (case, defendant) | AC3, AC6 |
| UT-04 | `IdpcAvailabilityServiceTest` (extend) | `findNewIdpcDocuments` returns only materials not already held; no Progression call, no save | AC5 |
| UT-05 | `FetchDocumentsBatchTaskTest` (new) | IDPC for A, nothing for B/C, document for a case outside the batch dropped → `markCompleted` with one summary; log `droppedOutOfBatch=1` | AC4, T4 |
| UT-06 | `FetchDocumentsBatchTaskTest` | 503 / timeout / 429 / DB error with retries left → INPROGRESS + retry; 429 logged at WARN `status=THROTTLED` | AC7, T7, T9 |
| UT-07 | `FetchDocumentsBatchTaskTest` | Retryable error on the last attempt → `FAILED` `RETRIES_EXHAUSTED`; ERROR line has case IDs only | AC7, AC16 |
| UT-08 | `FetchDocumentsBatchTaskTest` | 404 → `FAILED` `CLIENT_ERROR_4XX`, no retry | AC8 |
| UT-09 | `FetchDocumentsBatchTaskTest` | Row already final (conditional update 0 rows) → task completes, no ERROR | AC12 |
| UT-10 | `AwaitDocumentFetchBatchesTaskTest` (new) | A row `PENDING`, retries left → INPROGRESS + retry; no hand-over | AC9 |
| UT-11 | `AwaitDocumentFetchBatchesTaskTest` | All rows `COMPLETED` → hand-over once with the union; end line `outcome=HANDED_OVER` | AC9, AC16 |
| UT-12 | `AwaitDocumentFetchBatchesTaskTest` | Any row `FAILED` → no hand-over; one ERROR line with run, batch, reason, "no retrieval tasks created"; `outcome=RUN_FAILED` | AC10, AC16 |
| UT-13 | `AwaitDocumentFetchBatchesTaskTest` | Retries used up with rows `PENDING` → run fails; rows left unchanged | AC10, T8 |
| UT-14 | `NightlyEntryTaskPlannerTest` (extend) | `planForCases` gives the same plan as `plan` for the same input (stagger + priority on) | AC11 |
| UT-15 | `JobManagerRetryPropertiesBindingTest` (new) | Shipped defaults: 5 / 60, 400 / 30, dispatch toggle false, batch size 50 | AC1, AC7, AC9, AC13 |
| UT-16 | `IdpcHandOverServiceTest` (new) | Per IDPC item a `WAITING_FOR_UPLOAD` placeholder + RETRIEVE (job data from `enrich`); planner sees only IDPC cases; start / priority from the planner | AC9, AC11 |
| UT-17 | `IdpcHandOverServiceTest` | Multi-defendant latest-defendant flag matches today's `retrieveDocuments` (5 cases, parameterised) | AC6 |
| UT-18 | `IdpcHandOverServiceTest` | Item already held at re-check → skipped; the rest handed over once | AC5, AC12 |
| UT-19 | `JobManagerServiceTest` (extend) | The three dispatch methods stamp task name, start time, priority and job data (parameterised) | AC1, AC9 |
| UT-20 | `DocumentFetchBatchRepositoryTest` (new, Testcontainers; written with the repository in Stage 5) | Migration applies; jsonb round-trip; conditional update returns 1 for `PENDING`, 0 for a final row | AC4, AC12, AC15, AC17 |

---

## 4. Quality gates (not test scenarios)

| ID | Check | AC |
|---|---|---|
| QG-01 | `gradle pmdMain pmdTest jacocoTestReport` pass with thresholds unchanged | AC17 |
| QG-02 | Migration approved through `migration-reviewer` before merge | AC17 |
| QG-03 | `gradle integration` green against the compose stack (both runs, §1.4) | AC17 |

---

## 5. Traceability

| AC | Integration | Unit / gate |
|---|---|---|
| AC1 Batches replace CHECK | IT-01 | UT-01, UT-02, UT-15, UT-19 |
| AC2 Duplicates | IT-01 | UT-01 |
| AC3 One call, correct parameters | IT-01 | UT-03 |
| AC4 Batch saves a summary only | IT-01 | UT-05, UT-20 |
| AC5 Already held skipped | IT-01 | UT-04, UT-18 |
| AC6 Grouping by case and defendant | IT-01 | UT-03, UT-17 |
| AC7 Retry on 5xx / timeout / 429 | IT-03 | UT-06, UT-07, UT-15 |
| AC8 Other 4xx | IT-02 | UT-08 |
| AC9 Wait for every batch, then hand over | IT-01, IT-03 | UT-10, UT-11, UT-16 |
| AC10 Whole run fails | IT-02 | UT-12, UT-13 |
| AC11 Stagger and priority unchanged | — (flags off in compose) | UT-14, UT-16 |
| AC12 No duplicates on retry | — | UT-09, UT-18, UT-20 |
| AC13 Toggle off and other flows unchanged | existing ITs (§2, §1.4) | UT-15 |
| AC14 Queued CHECK jobs complete | existing CHECK-task ITs / unit tests, unchanged | — |
| AC15 Run visible per run | IT-01 | UT-20 |
| AC16 Logging | — (ITs do not read container logs) | UT-07, UT-11, UT-12 |
| AC17 Quality gates | — | QG-01, QG-02, QG-03, UT-20 |

Totals: **3 integration scenarios** (IT-01–IT-03), **20 unit scenarios** (UT-01–UT-20; UT-20 is written in
Stage 5 with the repository), **3 quality gates**.

---

## 6. Decisions on the test-spec questions (03-Dec-2026)

| ID | Question | Decision |
|---|---|---|
| T1 | How to prove toggle off and toggle on in one compose stack | Run the IT suite twice (§1.4); `build.gradle` / compose change in Stage 5 |
| T2 | Env-var names | `CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED` (default false), `CP_CDK_INGESTION_DOCUMENT_BATCH_SIZE` (default 50) |
| T3 | Order of cases into batches | Same as `NightlyEntryTaskPlanner` today (UT-01) |
| T4 | Document for a case not in the batch | Dropped; count in the batch log line (UT-05) |
| T5 | Zero cases after dedupe | Nothing created; log `batchesCreated=0` (UT-02) |
| T6 | Pod stops between placeholder and RETRIEVE at hand-over | Same as today; out of scope for this story |
| T7 | Non-HTTP errors (bad response, DB error, hand-over exception) | Retried like a 5xx in both tasks (UT-06) |
| T8 | Rows still `PENDING` when the wait task gives up | Left as they are; the ERROR line is the run outcome (UT-13) |
| T9 | Log format and 429 level | `key=value` in the message, as existing CDKS lines; 429 at WARN (UT-06) |

Still to confirm in Stage 5 (not a decision): task manager removes a finished job's `jobs` row, which the
ITs use as the "wait task finished" signal (§1.3).
