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
  IDPC type is dropped by the existing `ProgressionDtoMapper`).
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
| Toggle-off | `false` | Only ITs tagged `toggle-off`: the existing `NightlyDiscoverySchedulerLiveTest` and IT-11 |

Stage 5 adds the JUnit tag, a second `integration` task (or a parameterised one) in `build.gradle`, and
the env override for the second compose start. Both runs must pass for `check`/`build`.

---

## 2. Integration test scenarios (`src/integrationTest/`)

New class `uk.gov.hmcts.cp.cdk.jobmanager.caseflow.DocumentFetchBatchLiveTest` (IT-03–IT-10, IT-12, IT-13),
a toggle-on variant in `scheduler/NightlyDiscoverySchedulerBatchDispatchLiveTest` (IT-01, IT-02 via the
scheduler seam — the "toggle-on variant" AC13 asks for), and regression runs of existing classes
(IT-11, IT-14).

**IT-01 — Discovery creates one run: PENDING rows, batch jobs, one wait job** *(AC1, AC2, AC16)*
- **Given** the toggle is on, batch size 2, a seeded configuration for a random centre/room, and the
  hearing stub lists cases A, B, C, D for every calculated date (so each case appears several times)
- **And** a priority-1 stub answers any batch containing these IDs with "no documents"
- **When** the nightly cron fires
- **Then** one run exists with exactly 2 `document_fetch_batch` rows, same `run_id`, `batch_count` = 2,
  `batch_number` 1 and 2, same `run_started_at` and `request_id`
- **And** `cases_in_batch` is 2 on each row and every case of A–D appears in exactly one row's `cases`
  (with a `hearingDate`)
- **And** every `courtdocumentsearch` request for these cases has a comma in `caseId` (no request has a
  single case ID → no per-case CHECK was dispatched)
- **And** both rows reach `COMPLETED` with `cases_with_idpc` = 0 and `idpc_documents` = `[]`.
- **To be proven by:** `NightlyDiscoverySchedulerBatchDispatchLiveTest.nightlyRun_createsOneRunWithPendingBatches_andNoPerCaseCheck`

**IT-02 — Happy path: two batches, RETRIEVE only after both rows are COMPLETED** *(AC3, AC4, AC9, AC12, AC15)*
- **Given** the toggle is on, batch size 2, hearing stub lists A, B, C, D
- **And** batch {A, B} returns "IDPC for A" + "non-IDPC only for B" immediately
- **And** batch {C, D} returns "nothing for C" + "IDPC for D" with a fixed delay of 10 s
- **When** the nightly cron fires
- **Then** while row 2 is `PENDING`, row 1 is `COMPLETED` with `cases_with_idpc` = 1 and `idpc_documents`
  holding exactly one item for (A, def 1, material 1) with fields `caseId`, `defendantId`,
  `courtDocumentId`, `materialId`, `materialName`, `uploadDateTime`, `hearingDate` and nothing else
- **And** at that moment there is **no** `case_documents` row for A and no material-content request for
  material 1 (no placeholder or RETRIEVE before hand-over)
- **When** row 2 becomes `COMPLETED` (`cases_with_idpc` = 1, D only)
- **Then** a `case_documents` row exists for A and for D (one each), and material content was requested
  for both materials; none for B or C
- **And** exactly one `courtdocumentsearch` request was made per batch, each with header `CJSCPPUID` =
  system user, `Accept: application/vnd.progression.query.courtdocuments+json`, and no `defendantId`
  query parameter
- **And** on later cron runs for the same cases (configuration still active), the newer runs record
  `cases_with_idpc` = 0 and no second `case_documents` row appears for A or D (already held).
- **To be proven by:** `NightlyDiscoverySchedulerBatchDispatchLiveTest.nightlyRun_handsOverOnlyIdpcCases_afterAllBatchesCompleted`

**IT-03 — 500 then 200: batch retried, wait task waits** *(AC7, AC9)*
- **Given** a run seeded through the jobs-table seam: rows 1, 2 `PENDING`, `batch_count` = 2;
  batch 1 {A} returns "IDPC for A"; batch 2 {B} fails once with 500 then returns "IDPC for B";
  `FETCH_DOCUMENTS_BATCH` jobs for both and one `AWAIT_DOCUMENT_FETCH_BATCHES` job
- **When** the jobs run
- **Then** batch 2's stub received 2 requests and row 2 ends `COMPLETED`
- **And** RETRIEVE is created for **both** A and B (the wait task did not give up or hand over early).
- **To be proven by:** `DocumentFetchBatchLiveTest.serverErrorThenOk_batchRetried_andRunHandsOver`

**IT-04 — One batch 4xx: whole run fails, nothing created** *(AC8, AC10)*
- **Given** a seeded run of 2 batches; batch 1 {A} returns "IDPC for A"; batch 2 {B} returns 400
- **When** the jobs run and the wait job has finished
- **Then** row 1 is `COMPLETED` (`cases_with_idpc` = 1), row 2 is `FAILED` with `failure_reason` =
  `CLIENT_ERROR_4XX`, `idpc_documents` null, and batch 2's stub received exactly **1** request (no retry)
- **And** there is no `case_documents` row for A or B and no material-content request for material 1.
- **To be proven by:** `DocumentFetchBatchLiveTest.clientError_failsBatch_andNoRetrievalForWholeRun`

**IT-05 — Retries used up: FAILED (RETRIES_EXHAUSTED), run fails** *(AC7, AC10)*
- **Given** a seeded run of 2 batches; batch 1 {A} returns "IDPC for A"; batch 2 {B} always returns 500
- **When** the jobs run and the wait job has finished
- **Then** row 2 is `FAILED` with `failure_reason` = `RETRIES_EXHAUSTED`, after the initial call plus the
  configured retries (2 in compose)
- **And** there is no `case_documents` row for A or B.
- **To be proven by:** `DocumentFetchBatchLiveTest.serverErrorEveryTime_failsBatchAfterRetries_andRunFails`

**IT-06 — 429 is retried like a 5xx** *(AC7)*
- **Given** a seeded run of 1 batch {A}; the stub returns 429 once, then "IDPC for A"
- **When** the jobs run
- **Then** the stub received 2 requests, row is `COMPLETED`, RETRIEVE is created for A.
- **To be proven by:** `DocumentFetchBatchLiveTest.tooManyRequests_isRetried`

**IT-07 — Multi-defendant case** *(AC6)*
- **Given** a seeded run of 1 batch {D}; the stub returns "multi-defendant D" (def 1 older, def 2 newer)
- **When** the jobs run
- **Then** `idpc_documents` has 2 items, one per (D, defendant); `cases_with_idpc` = 1
- **And** after hand-over there are 2 `case_documents` rows for D (one per defendant) and 2
  material-content requests.
- **To be proven by:** `DocumentFetchBatchLiveTest.multiDefendantCase_onePlaceholderAndRetrievePerDefendant`
  (latest-defendant flag value: UT-34)

**IT-08 — Material already held is skipped** *(AC5)*
- **Given** a `case_documents` row already exists for (A, def 1, material 2) in phase `INGESTED`
- **And** a seeded run of 1 batch {A}; the stub returns "two versions for A" (latest = material 2)
- **When** the jobs run and the wait job has finished
- **Then** the row is `COMPLETED` with `cases_with_idpc` = 0 and `idpc_documents` = `[]`
- **And** no new `case_documents` row for A and no material-content request for material 2.
- **To be proven by:** `DocumentFetchBatchLiveTest.alreadyHeldMaterial_isSkipped`

**IT-09 — Wait task gives up while a row stays PENDING** *(AC10)*
- **Given** a seeded run of 2 batches: row 1 `COMPLETED` with an `idpc_documents` item for A; row 2
  `PENDING` with **no** `FETCH_DOCUMENTS_BATCH` job; one `AWAIT_DOCUMENT_FETCH_BATCHES` job
- **When** the wait job has used its retries (compose: 20 × 3 s)
- **Then** the wait job is gone from `jobs` and there is no `case_documents` row for A.
- **To be proven by:** `DocumentFetchBatchLiveTest.awaitRetriesUsedUp_withPendingRow_runFails`

**IT-10 — Per-run report query** *(AC15)*
- **Given** IT-02 (handed over) and IT-04 (failed) have produced their runs
- **When** the §7.5 report query runs, filtered to those `run_id`s
- **Then** IT-02's run shows `batches_triggered` 2, `completed` 2, `failed` 0, `pending` 0, `cases` 4,
  `cases_with_idpc` 2; IT-04's run shows 2 / 1 / 1 / 0, `cases` 2, `cases_with_idpc` 1.
- **To be proven by:** `DocumentFetchBatchLiveTest.perRunReport_showsTriggeredCompletedFailedPending`
  (self-contained: seeds its own two runs through the jobs-table seam rather than depending on test order)

**IT-11 — Toggle off: nightly creates per-case CHECK as today** *(AC13)*
- **Given** the toggle is **off** (runs in the toggle-off IT run, §1.4; tagged `toggle-off`)
- **When** the existing `NightlyDiscoverySchedulerLiveTest` runs, unchanged
- **Then** it passes (court-document-search called with the single `caseId`)
- **And** (one added assertion in a new method) no `document_fetch_batch` row contains that case.
- **To be proven by:** `NightlyDiscoverySchedulerLiveTest` (unchanged) +
  `NightlyDiscoverySchedulerLiveTest.toggleOff_createsNoBatchRows`

**IT-12 — Intraday unchanged with toggle on** *(AC13)*
- **Given** the toggle is on, a `scheduled_ingestion_request` for today for a random centre/room
  (pattern of `IntradayDiscoverySchedulerLiveTest`), a `hearings` stub returning one hearing with case E
  (new helper, synthetic IDs), and a stub for `caseId` = E returning "no documents"
- **When** the intraday cron fires
- **Then** `courtdocumentsearch` is called with `caseId` equal to E alone (CHECK task)
- **And** no `document_fetch_batch` row contains E.
- **To be proven by:** `DocumentFetchBatchLiveTest.intradayWithToggleOn_stillUsesPerCaseCheck`

**IT-13 — CHECK job queued before the switch still completes** *(AC14)*
- **Given** the toggle is on, and a `CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS` job for case F is seeded in
  `jobs` (as if queued before the switch); the stub for F returns an IDPC
- **When** the job runs
- **Then** a `case_documents` row for F exists and material content is requested (today's behaviour).
- **To be proven by:** `DocumentFetchBatchLiveTest.queuedCheckJob_completesAsToday`

**IT-14 — Manual flows unchanged with toggle on (regression)** *(AC13)*
- **Given** the toggle is on
- **Then** `IngestionProcessByCaseHttpLiveTest` and `IngestionProcessHttpLiveTest` pass unchanged.
- The nightly `is-hearing-for-cases-enabled = false` path cannot run in this compose stack (it is set
  `true`); it is covered by UT-05.

---

## 3. Unit test scenarios (`src/test/`, JUnit 5 + Mockito + AssertJ)

### 3.1 `DiscoveryServiceTest` (extend)

| ID | Given / When / Then | AC |
|---|---|---|
| UT-01 | **Given** toggle on, size 50, 120 unique matched cases **When** `runNightlyDiscovery` **Then** the batch repository inserts 3 `PENDING` rows in one call/transaction (same `runId`, `batchCount` 3, same `runStartedAt`, `cases` with `hearingDate`); 3 `FETCH_DOCUMENTS_BATCH` dispatches with 50, 50, 20 case IDs; **all with the same start time** and the nightly default priority; then (Mockito `InOrder`) one `AWAIT_DOCUMENT_FETCH_BATCHES` with `batchCount` 3 and the same start time; `dispatchCaseDocumentIngestionTasksCheckIdpcAvailability` never called | AC1 |
| UT-02 | Parameterised batch counts: 1 → 1, 50 → 1, 51 → 2, 200 → 4, 500 → 10, 600 → 12; with `document-batch.size` = 2, 5 → 3 | AC1 |
| UT-03 | **Given** the same case in two rooms and on two dates **Then** it appears in exactly one batch, with its nearest hearing date | AC2 |
| UT-04 | Job data: every batch job has `requestId` (same for the whole run), `cppuid` (system user), `runId`, `batchNumber` 1…N, `batchCount`, `caseIds`; IDs only (no names, no hearing details); wait job has `runId`, `requestId`, `cppuid`, `batchCount` | AC1, AC16 |
| UT-05 | **Given** toggle on and `is-hearing-for-cases-enabled` = false **Then** `GET_CASES_FOR_HEARING` per room/date as today; batch repository and new dispatches never called | AC13 |
| UT-06 | **Given** toggle off **Then** existing nightly tests pass unchanged (per-case CHECK with planner start time/priority); batch repository never called | AC13 |
| UT-07 | **Given** toggle on **When** `runIntradayDiscovery` **Then** behaviour identical to today (existing intraday tests re-run with toggle on) | AC13 |
| UT-08 | Discovery log: one INFO line with `runId`, `casesListed` (before dedupe), `casesAfterDedup`, `batchesCreated`; no case IDs in that line | AC16 |
| UT-09 | **Given** toggle on and 0 matched cases **Then** no `document_fetch_batch` rows, no batch jobs, no wait job; discovery log line shows `casesListed=0`, `batchesCreated=0` (decision T5) | AC1 |

### 3.2 `ProgressionClientImplTest` (extend) — `getCourtDocumentsForCases`

| ID | Scenario | AC |
|---|---|---|
| UT-10 | URI path = configured `courtDocsPath`; single query parameter `caseId` whose value is the IDs joined by `,` with **no spaces** (no `%20`, comma not double-encoded); **no `defendantId`** parameter | AC3 |
| UT-11 | Headers: configured CJSCPPUID header = `cppuid`; `Accept` = `acceptForCourtDocSearch` — identical to `getCourtDocumentsForAllDefendants` (assert both methods send the same headers for the same user) | AC3 |
| UT-12 | Mapping: non-IDPC items dropped by the unchanged `ProgressionDtoMapper`; latest material per **(caseIds[0], defendantId)** (two cases sharing a defendant ID stay separate; two versions for one pair keep the newer); items without `defendantId` dropped as today; multi-defendant case → one entry per defendant | AC4, AC6 |
| UT-13 | Null body, null or empty `documentIndices` → empty list | AC4 |
| UT-14 | 5xx, 429, other 4xx and I/O timeout (`ResourceAccessException`) propagate unchanged to the caller (the client does not swallow or classify) | AC7, AC8 |
| UT-15 | Existing `getCourtDocumentsForAllDefendants` / `getCourtDocuments` tests pass unchanged | AC13 |

### 3.3 `IdpcAvailabilityServiceTest` (extend)

| ID | Scenario | AC |
|---|---|---|
| UT-16 | `findNewIdpcDocuments(caseId, materials)` returns only materials for which `DocumentIdResolver.resolveExistingDocIdForDefendant` is empty; **never** calls `CaseDocumentRepository` (select only, `verifyNoInteractions`) | AC5 |
| UT-17 | A `WAITING_FOR_UPLOAD` placeholder counts as held (resolver returns a doc) → material excluded | AC5, AC12 |
| UT-18 | Existing `retrieveDocuments` tests pass unchanged (CHECK and manual flows) | AC13, AC14 |

### 3.4 `FetchDocumentsBatchTaskTest` (new, `jobmanager/caseflow/`)

| ID | Given / When / Then | AC |
|---|---|---|
| UT-20 | Success: exactly **one** `getCourtDocumentsForCases(caseIds, cppuid)` call; row updated to `COMPLETED` with `idpc_documents` and `cases_with_idpc` via the conditional update (`… AND status = 'PENDING'`); returns `COMPLETED`; `executionService.executeWith` and `CaseDocumentRepository` never called (no RETRIEVE, no placeholder) | AC3, AC4 |
| UT-21 | Response: IDPC for A, non-IDPC only for B, nothing for C → `cases_with_idpc` 1, `idpc_documents` = A only; no IDPC at all → `[]` and 0 | AC4 |
| UT-22 | `idpc_documents` item has exactly `caseId`, `defendantId`, `courtDocumentId`, `materialId`, `materialName` (truncated as `MaterialNameValidator` does today), `uploadDateTime`, `hearingDate` (from the row's `cases`) — no other fields | AC4, AC16 |
| UT-23 | Already-held material (via `findNewIdpcDocuments`) excluded from `idpc_documents` | AC5 |
| UT-24 | Several cases × several defendants → one item per (case, defendant), latest material each | AC6 |
| UT-25 | 5xx with `getRetryAttemptsRemaining()` > 0 → `INPROGRESS`, `shouldRetry` true; row not updated (stays `PENDING`) | AC7 |
| UT-26 | Timeout (`ResourceAccessException`) with retries left → same as UT-25 | AC7 |
| UT-27 | 429 with retries left → same as UT-25, plus a log line marking it throttled (text "throttled", `runId`, `batchNumber`) | AC7 |
| UT-28 | 5xx / timeout / 429 with `getRetryAttemptsRemaining()` = 0 → row `FAILED`, `failure_reason` `RETRIES_EXHAUSTED`, `idpc_documents` null; ERROR log lists the case IDs (IDs only); returns `COMPLETED`, no retry | AC7 |
| UT-29 | 400, 403, 404 (parameterised) on first attempt → row `FAILED` `CLIENT_ERROR_4XX`; no retry requested; ERROR log with batch size and case IDs; the response body is neither stored nor logged | AC8 |
| UT-30 | Retried after the row is already final (conditional update affects 0 rows) → row unchanged, task completes without error | AC12 |
| UT-31 | `getRetryDurationsInSecs()` = `fetch-documents-batch` list (default 5 × 60) — not `default` | AC7 |
| UT-32 | Batch log: one line per outcome with `requestId`, `runId`, `batchNumber`, `batchCount`, `casesInBatch`, `casesWithIdpc`, `status`, plus `failureReason` when `FAILED`; no `materialName`, no response content | AC16 |

### 3.5 `AwaitDocumentFetchBatchesTaskTest` (new, `jobmanager/caseflow/`)

| ID | Given / When / Then | AC |
|---|---|---|
| UT-40 | Any row `PENDING`, none `FAILED`, retries left → `INPROGRESS`, `shouldRetry` true; hand-over component never called; no ERROR | AC9 |
| UT-41 | Fewer `COMPLETED` rows than job-data `batchCount` (a row missing) → treated as not finished (retry) — design §7.7 "all `batchCount` rows" | AC9 |
| UT-42 | All `batchCount` rows `COMPLETED` → hand-over called **once** with the union of all rows' `idpc_documents`; returns `COMPLETED`; end log `outcome=HANDED_OVER` | AC9 |
| UT-43 | Any row `FAILED` (others `COMPLETED` or `PENDING`) → hand-over never called, no placeholder, no dispatch; returns `COMPLETED` with no retry; end log `outcome=RUN_FAILED` | AC10 |
| UT-44 | Retries used up (`getRetryAttemptsRemaining()` = 0) with a row `PENDING` → as UT-43, ERROR lists the pending batch numbers | AC10 |
| UT-45 | ERROR line (UT-43/44): exactly **one** line with `runId`, `batchCount`, failed batch numbers each with its `failure_reason`, pending batch numbers, and the text `no retrieval tasks created`; contains no case ID, material ID or name | AC10, AC16 |
| UT-46 | End log line: `runId`, `batchCount`, `batchesCompleted`, `batchesFailed`, `batchesPending`, `casesWithIdpc`, `retrievalTasksCreated`, `outcome` | AC16 |
| UT-47 | `getRetryDurationsInSecs()` = `fetch-batches-await` list (default 400 × 30) | AC9 |
| UT-48 | Re-run after a partial hand-over: materials whose placeholder now exists are skipped by the re-check; the rest are handed over; no material gets a second placeholder or RETRIEVE. (Placeholder-then-RETRIEVE ordering is as today; no new atomicity requirement – decision T6.) | AC12 |

### 3.6 Hand-over component (new; called by the wait task)

| ID | Given / When / Then | AC |
|---|---|---|
| UT-33 | Per item: re-check held; save `WAITING_FOR_UPLOAD` placeholder with the same fields `IdpcAvailabilityService` sets today (`docName` IDPC, `blobUri` default, `materialId`, `defendantId`, `courtdocId`, new `docId`) | AC6, AC9 |
| UT-34 | Latest-defendant flag per case: defendant with max `uploadDateTime` among the case's **new** items, null times ignored — parameterised comparison against today's `IdpcAvailabilityService.retrieveDocuments` output for the same input | AC6 |
| UT-35 | RETRIEVE job data built only through `RetrieveMaterialAndUploadJobDataService.enrich`, same keys as today | AC9 |
| UT-36 | 200 cases listed, 100 with IDPC → planner called with the 100 IDPC cases only (`caseId`, `hearingDate`); RETRIEVE start time / priority taken from the planner; all RETRIEVE jobs of one case share them | AC11 |
| UT-37 | Stagger + priority flags on → nearest hearing first, staggered times, proximity priorities; both off → every RETRIEVE starts "now" at `JobPriority.DEFAULT` | AC11 |
| UT-38 | Item already held at re-check → skipped, no placeholder, no RETRIEVE | AC5, AC12 |

### 3.7 `NightlyEntryTaskPlannerTest`, `JobManagerServiceTest` (extend)

| ID | Scenario | AC |
|---|---|---|
| UT-50 | Existing planner tests pass unchanged; if a new entry point accepting (`caseId`, `hearingDate`) is added, it yields the same plan as `plan()` for equivalent input | AC11, AC13 |
| UT-51 | New dispatch methods set `assignedTaskName` (`FETCH_DOCUMENTS_BATCH`, `AWAIT_DOCUMENT_FETCH_BATCHES`, `RETRIEVE_MATERIAL_AND_UPLOAD`), the given start time and priority, and the given job data | AC1, AC11 |

### 3.8 Configuration binding (new `JobManagerRetryPropertiesBindingTest`, `ApplicationContextRunner` as in `SchedulerPropertiesBindingTest`)

| ID | Scenario | AC |
|---|---|---|
| UT-60 | Defaults from `application-cdk.yml`: `fetch-documents-batch` 5 / 60, `fetch-batches-await` 400 / 30; `default`, `verify-document-status`, `questions-retry` unchanged | AC7, AC9 |
| UT-61 | Env overrides `CDK_JOBMANAGER_RETRY_FETCH_DOCUMENTS_BATCH_MAX_ATTEMPTS` / `_DELAY_SECONDS` and `CDK_JOBMANAGER_RETRY_FETCH_BATCHES_AWAIT_*` bind | AC7, AC9 |
| UT-62 | `cdk.ingestion.document-batch-dispatch.enabled` defaults to **false**; `cdk.ingestion.document-batch.size` defaults to 50 and binds an override | AC1, AC13 |

### 3.9 Repository and migration (new `DocumentFetchBatchRepositoryTest`, `@DataJpaTest` + Testcontainers PostgreSQL as `CaseDocumentRepositoryTest`)

| ID | Scenario | AC |
|---|---|---|
| UT-70 | Flyway applies the new migration (next free version after `V1016`); table has the §7.5 columns and types; primary key `(run_id, batch_number)` rejects a duplicate; index on `(run_id, status)` exists | AC15, AC17 |
| UT-71 | `idpc_documents` and `cases` jsonb round-trip unchanged (all seven item fields) | AC4 |
| UT-72 | Conditional update `… WHERE run_id = ? AND batch_number = ? AND status = 'PENDING'` returns 1 for a `PENDING` row and 0 for `COMPLETED` / `FAILED`; a second update cannot overwrite the first | AC12 |
| UT-73 | Count-by-status for one run ignores other runs | AC9 |
| UT-74 | The §7.5 per-run report query over seeded rows (one handed-over run, one failed run, one with a `PENDING` row) returns the expected triggered / completed / failed / pending / cases / cases_with_idpc | AC15 |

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
| AC1 Batches replace CHECK | IT-01 | UT-01, UT-02, UT-04, UT-51, UT-62 |
| AC2 Duplicates | IT-01 | UT-03 |
| AC3 One call, correct parameters | IT-02 | UT-10, UT-11, UT-20 |
| AC4 Batch saves a summary only | IT-02 | UT-12, UT-13, UT-20, UT-21, UT-22, UT-71 |
| AC5 Already held skipped | IT-08, IT-02 (later runs) | UT-16, UT-17, UT-23, UT-38 |
| AC6 Grouping by case and defendant | IT-07 | UT-12, UT-24, UT-33, UT-34 |
| AC7 Retry on 5xx / timeout / 429 | IT-03, IT-05, IT-06 | UT-14, UT-25–UT-28, UT-31, UT-60, UT-61 |
| AC8 Other 4xx | IT-04 | UT-14, UT-29 |
| AC9 Wait for every batch, then hand over | IT-02, IT-03 | UT-40, UT-41, UT-42, UT-47, UT-33, UT-35, UT-73 |
| AC10 Whole run fails | IT-04, IT-05, IT-09 | UT-43, UT-44, UT-45 |
| AC11 Stagger and priority unchanged | — (flags off in compose) | UT-36, UT-37, UT-50, UT-51 |
| AC12 No duplicates on retry | IT-02 (later runs) | UT-17, UT-30, UT-38, UT-48, UT-72 |
| AC13 Toggle off and other flows unchanged | IT-11, IT-12, IT-14 | UT-05, UT-06, UT-07, UT-15, UT-18, UT-50, UT-62 |
| AC14 Queued CHECK jobs complete | IT-13 | UT-18 |
| AC15 Run visible per run | IT-10 | UT-70, UT-74 |
| AC16 Logging | — (container logs not read by ITs) | UT-04, UT-08, UT-22, UT-27, UT-28, UT-29, UT-32, UT-45, UT-46 |
| AC17 Quality gates | — | QG-01, QG-02, QG-03, UT-70 |

Totals: **14 integration scenarios** (IT-01–IT-14), **56 unit scenarios** (UT-01–UT-74, numbered in
blocks), **3 quality gates**.

---

### 3.10 Refinement decisions (new unit scenarios)

| ID | Scenario | AC / decision |
|---|---|---|
| UT-80 | `FetchDocumentsBatchTask`: response holds an IDPC whose `caseIds[0]` is not in the batch's `caseIds` → it is **not** in `idpc_documents`; batch log line includes `droppedOutOfBatch=1` (IDs only) | AC4, T4 |
| UT-81 | `FetchDocumentsBatchTask`: unreadable response body, or a DB error updating the row → treated as retryable (INPROGRESS + retry); on the last attempt → row `FAILED` (`RETRIES_EXHAUSTED`) | AC7, T7 |
| UT-82 | `AwaitDocumentFetchBatchesTask`: exception during hand-over → retried with `fetch-batches-await`; re-run hands over the rest without duplicates | AC12, T7 |
| UT-83 | `AwaitDocumentFetchBatchesTask`: retries used up with rows `PENDING` → run fails; the `PENDING` rows are **left unchanged** (no status update) | AC10, T8 |
| UT-84 | `FetchDocumentsBatchTask`: 429 → log line at **WARN** with `key=value` fields (`runId`, `batchNumber`, `status=THROTTLED`); all new log lines use `key=value` in the message | AC7, AC16, T9 |
| UT-85 | `DiscoveryService`: with the priority flag on, batch membership follows nearest hearing first; with it off, Hearing API order (same order as `NightlyEntryTaskPlanner`) | AC1, T3 |

Totals after refinement: **14 integration scenarios**, **62 unit scenarios**, 3 quality gates.

---

## 6. Decisions on the test-spec questions (03-Dec-2026)

| ID | Question | Decision |
|---|---|---|
| T1 | How to prove toggle off and toggle on in one compose stack | Run the IT suite twice (§1.4); `build.gradle` / compose change in Stage 5 |
| T2 | Env-var names | `CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED` (default false), `CP_CDK_INGESTION_DOCUMENT_BATCH_SIZE` (default 50) |
| T3 | Order of cases into batches | Same as `NightlyEntryTaskPlanner` today (UT-85) |
| T4 | Document for a case not in the batch | Dropped; count in the batch log line (UT-80) |
| T5 | Zero cases after dedupe | Nothing created; log `batchesCreated=0` (UT-09) |
| T6 | Pod stops between placeholder and RETRIEVE at hand-over | Same as today; out of scope for this story |
| T7 | Non-HTTP errors (bad response, DB error, hand-over exception) | Retried like a 5xx in both tasks (UT-81, UT-82) |
| T8 | Rows still `PENDING` when the wait task gives up | Left as they are; the ERROR line is the run outcome (UT-83) |
| T9 | Log format and 429 level | `key=value` in the message, as existing CDKS lines; 429 at WARN (UT-84) |

Still to confirm in Stage 5 (not a decision): task manager removes a finished job's `jobs` row, which the
ITs use as the "wait task finished" signal (§1.3).
