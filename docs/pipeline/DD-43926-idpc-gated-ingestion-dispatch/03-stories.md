# Tickets: Create IDPC ingestion tasks only when an IDPC is available (Part 1)

> **Stage 3 — User Story** · Service: `cp-case-document-knowledge-service` (CDKS)
> **Spike:** [DD-43926](https://hmcts.atlassian.net/browse/DD-43926) (investigation & recommendation).
> **Design:** [`02-design.md`](./02-design.md) v3 (03-Dec-2026; nightly only, §7 / ADR-004) · **ADRs:** [`../adrs/DD-43926-idpc-gated-ingestion-dispatch.md`](../adrs/DD-43926-idpc-gated-ingestion-dispatch.md)
> **Scope:** Part 1 only, **nightly discovery only**. Part 2 (Service Bus events) is deferred.
> **Parent:** [DD-43976](https://hmcts.atlassian.net/browse/DD-43976).

## Ticket map

| Jira | What | Type | Status |
|---|---|---|---|
| [DD-43976](https://hmcts.atlassian.net/browse/DD-43976) | Parent – IDPC-gated ingestion (Part 1) | Parent | Raised |
| [DD-43977](https://hmcts.atlassian.net/browse/DD-43977) | **Progression type filter:** Progression team adds a `documentTypeId` filter in their service (delivered on branch); CHECK-task baseline | Spike / Analysis | Raised |
| [DD-43978](https://hmcts.atlassian.net/browse/DD-43978) | **CDKS only, nightly only:** batch fetch + wait task | Story | Raised – **this delivery** |

No other tickets and **no other changes** in DD-43978: no unique index, no purge, no clean-up. The
per-case CHECK task, `GET_CASES_FOR_HEARING`, the `ProgressionDtoMapper` IDPC type check and the
`cdk.ingestion.document-batch-dispatch.enabled` toggle all stay, because intraday (and the nightly
toggle-off path) still use them.

---

## P — Parent: IDPC-gated ingestion (Part 1)

**Jira:** [DD-43976](https://hmcts.atlassian.net/browse/DD-43976)

**User story**
**As** the CDKS service owner
**I want** nightly discovery to fetch documents for many listed cases in one Progression call, and create ingestion tasks only when a new IDPC is found
**So that** CDKS stops creating one check task and one Progression call for every listed case

**Done when**
- DD-43977 is closed (type filter live, or recorded as not needed; baseline counts recorded).
- DD-43978 is done and has run in production for at least one release with no missed IDPC.
- The toggle inventory (DD-43875) and the design/ADR files reflect the final state.

**Out of scope:** intraday discovery; Part 2 (Service Bus events) – deferred.

---

## DD-43977 — Progression type filter (`documentTypeId`) + baseline

**Jira:** [DD-43977](https://hmcts.atlassian.net/browse/DD-43977) · Tracked separately; summarised here
only so the dependency is clear. Not part of DD-43978.

- The **Progression team** adds an optional `documentTypeId` filter to the batched
  `courtdocumentsearch` query, **in their own service and repo** (branch
  `dev/DD-43926-courtdocumentsearch-documenttypeid-filter`).
- CDKS's nightly batch call sends it under DD-43978 (design §6, v3.1). No separate toggle: Progression is
  deployed first in each environment, then the batch toggle is switched on.
- **Baseline:** per day, count the log lines `Created CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS` and
  `Saved CaseDocument placeholder` (counts only, no case data), so the gain can be shown later.

---

## DD-43978 — Nightly batch document fetch (`FETCH_DOCUMENTS_BATCH`) + wait task

**Jira:** [DD-43978](https://hmcts.atlassian.net/browse/DD-43978) · **Type:** Story · **Parent:** DD-43976 ·
**Depends on:** none · **Design:** §7 (v3), ADR-004 · **CDKS only.**

**Title:** [CDKS] Nightly discovery: replace per-case IDPC check with batched document fetch (`FETCH_DOCUMENTS_BATCH`)

**User story**
**As** the CDKS service owner
**I want** nightly discovery to fetch documents for up to 50 listed cases in one Progression call, and create RETRIEVE tasks only for the cases that really have a new IDPC once all batches have finished
**So that** CDKS creates far fewer jobs and Progression calls, while RETRIEVE keeps today's stagger and priority

**Context**
Uses the **same** Progression query and media type as `CheckIdpcAvailabilityAllDefendantsTask`, with a
list of case IDs, plus `documentTypeId=<IDPC type id>` so Progression returns IDPC documents only. The
response is read by `ProgressionBatchDtoMapper`, a copy of `ProgressionDtoMapper` without the type check;
`ProgressionDtoMapper` itself is unchanged for intraday and "Process IDPC" (design §6, v3.1). The new logic only decides which cases have a new IDPC.
From there, behaviour is as today.

**Scope**
- **Only** nightly discovery (`DiscoveryService.runNightlyDiscovery`) on its
  `cqrs.client.hearing.is-hearing-for-cases-enabled = true` path, when
  `cdk.ingestion.document-batch-dispatch.enabled` is on.
- **Unchanged:** intraday discovery; `GET_CASES_FOR_HEARING`; the nightly `false` path; manual
  "Process IDPC" and manual `/ingestions/start`; `RETRIEVE_MATERIAL_AND_UPLOAD` and everything after it;
  `NightlyEntryTaskPlanner` policy and the `scheduler.nightly-discovery.stagger.*` / `priority.*` flags;
  multi-defendant handling (one placeholder and RETRIEVE per defendant, as today).
- **Discovery:** after today's dedupe, split the case IDs into batches of 50 (200 → 4, 500 → 10,
  600 → 12). In one transaction, insert one `PENDING` row per batch in `document_fetch_batch`, all with
  the same new `run_id`, `batch_count` and `run_started_at`. Then create one `FETCH_DOCUMENTS_BATCH` job
  per batch, **all with the same start time** (no spacing; the task manager runs them in parallel).
  Then create one `AWAIT_DOCUMENT_FETCH_BATCHES` job with `runId`, `requestId`, `cppuid`, `batchCount`.
- **`FETCH_DOCUMENTS_BATCH`** (built like `CheckIdpcAvailabilityAllDefendantsTask`, design §7.6):
  - job data `requestId`, `cppuid`, `runId`, `batchNumber`, `batchCount`, `caseIds` (≤ 50). IDs only;
  - one call through a new `ProgressionClient.getCourtDocumentsForCases(caseIds, cppuid)`: same path,
    media type and headers as today, `caseId` comma-joined with no spaces, no `defendantId`;
  - IDPC only (existing mapper), latest material per (caseId, defendantId), skip material already held
    (existing rule, via a new select-only `IdpcAvailabilityService.findNewIdpcDocuments`);
  - updates its row to `COMPLETED` with `idpc_documents` and `cases_with_idpc`, or to `FAILED` with
    `failure_reason`. **No placeholder, no RETRIEVE.**
- **`AWAIT_DOCUMENT_FETCH_BATCHES`** (built like `CheckAllDocumentsIngestionStatusTask`, design §7.7):
  retries while any row of the run is `PENDING`. Then:
  - **all rows `COMPLETED`** → hand over (design §7.8): re-check "already held", save the
    `WAITING_FOR_UPLOAD` placeholder, set the latest-defendant flag as today, stamp start time and
    priority with the existing `NightlyEntryTaskPlanner` over the IDPC cases only, and create RETRIEVE
    through `RetrieveMaterialAndUploadJobDataService`;
  - **any row `FAILED`, or retries used up with any row still `PENDING`** → the **whole run fails**:
    no placeholder and no RETRIEVE for any case of the run; ERROR log (AC10). The next nightly run
    fetches every case again.
- **Table** `document_fetch_batch` (design §7.5): one Flyway migration, next free version, through
  `migration-reviewer`. No purge in this ticket.
- **New configuration** (toggle inventory, DD-43875):
  - `cdk.ingestion.document-batch-dispatch.enabled` – default **false** (`CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED`)
  - `cdk.ingestion.document-batch.size` – default 50 (`CP_CDK_INGESTION_DOCUMENT_BATCH_SIZE`)
  - `cdk.jobmanager.retry.fetch-documents-batch` – `max-attempts` 5, `delay-seconds` 60
    (`CDK_JOBMANAGER_RETRY_FETCH_DOCUMENTS_BATCH_*`)
  - `cdk.jobmanager.retry.fetch-batches-await` – `max-attempts` 400, `delay-seconds` 30
    (`CDK_JOBMANAGER_RETRY_FETCH_BATCHES_AWAIT_*`), about 3 h 20 min
  - Both retry settings are new fields in `JobManagerRetryProperties`, same pattern as `default`,
    `verify-document-status` and `questions-retry`.

**Acceptance criteria**

AC1 – Batches replace per-case CHECK in nightly
Given batch dispatch is on, and nightly discovery lists 120 unique cases
When nightly discovery runs
Then 3 `document_fetch_batch` rows are inserted with status `PENDING`, the same `run_id` and
`batch_count` = 3
And 3 `FETCH_DOCUMENTS_BATCH` jobs are created, with 50, 50 and 20 case IDs, all with the same start time
And then one `AWAIT_DOCUMENT_FETCH_BATCHES` job with `batchCount` = 3
And no `CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS` job is created.

AC2 – Duplicates
Given the same case is listed in two rooms or on two hearing dates
When nightly discovery builds the batches
Then the case appears in exactly one batch.

AC3 – One call per batch, correct parameters
Given a batch job runs
Then exactly one `courtdocumentsearch` call is made, with the same path, media type and headers as the
CHECK task
And `caseId` is comma-joined with no spaces
And `defendantId` is not sent.

AC4 – Batch saves a summary only
Given the response has a new IDPC for case A, only non-IDPC documents for case B, and nothing for case C
When the batch job completes
Then its row is `COMPLETED`, `cases_with_idpc` = 1, and `idpc_documents` lists case A only
And no placeholder and no RETRIEVE job exist yet.

AC5 – Material already held is skipped
Given the latest IDPC material for a case and defendant is already in `case_documents`
When a batch returns it again
Then it is not in `idpc_documents`, and no placeholder and no RETRIEVE job are created.

AC6 – Grouping by case and defendant (same as today)
Given a batch response has IDPCs for several cases, and several defendants per case
Then `idpc_documents` holds the latest material per (caseId, defendantId)
And at hand-over one placeholder and one RETRIEVE job are created per defendant, with the
latest-defendant flag set exactly as `IdpcAvailabilityService` sets it today.

AC7 – Batch retry on 5xx, timeout or 429
Given Progression/APIM returns 5xx, times out, or returns 429
Then the job is retried using `fetch-documents-batch` (5 × 60 s by default) and the row stays `PENDING`
And a 429 is logged as throttled.
Given the retries are used up
Then the case IDs are logged at ERROR (IDs only) and the row becomes `FAILED` (`RETRIES_EXHAUSTED`).

AC8 – Other 4xx
Given a 4xx other than 429
Then the job is not retried, an ERROR is logged with the batch size and case IDs, and the row becomes
`FAILED` (`CLIENT_ERROR_4XX`).

AC9 – Wait task waits for every batch, then hands over
Given a run with `batchCount` = 4
When the wait task runs and any row is `PENDING`
Then it creates nothing and is retried using `fetch-batches-await` (400 × 30 s by default)
When all 4 rows are `COMPLETED`
Then it hands over once: placeholders and RETRIEVE jobs for the cases in `idpc_documents` only.

AC10 – Whole run fails on any failed batch or timeout
Given any row of the run is `FAILED`, or the wait task's retries are used up while any row is `PENDING`
Then no placeholder and no RETRIEVE job are created for **any** case of the run
And one ERROR line is logged with `runId`, `batchCount`, the failed and pending batch numbers, each
failed batch's `failure_reason`, and the text "no retrieval tasks created" (no case data)
And the next nightly run fetches all the cases again.

AC11 – Existing stagger and priority unchanged
Given 200 listed cases, of which 100 have a new IDPC, and the nightly stagger and priority flags on
When the wait task hands over
Then RETRIEVE jobs are created for those 100 cases only, with start times and priorities from
`NightlyEntryTaskPlanner` (nearest hearing first), and all RETRIEVE jobs of one case share them
And with both flags off, every RETRIEVE starts now with the default priority, as today.

AC12 – No duplicates on retry
Given a batch job is retried after its row became final, then the row is not changed.
Given the wait task is retried after a partial hand-over (for example a pod restart), then no material
gets a second placeholder or RETRIEVE job.

AC13 – Toggle off, and other flows, keep today's behaviour
Given batch dispatch is off, then nightly discovery creates per-case CHECK tasks exactly as today.
Given batch dispatch is on, then intraday discovery, the nightly `is-hearing-for-cases-enabled = false`
path, manual "Process IDPC" and manual `/ingestions/start` behave exactly as today.
Existing tests pass unchanged, and `NightlyDiscoverySchedulerLiveTest` gets a toggle-on variant.

AC14 – CHECK jobs already queued still complete
Given CHECK jobs were queued before the toggle was switched on
When they run
Then they complete as they do today.

AC15 – Run visible per nightly run
Given a nightly run has finished
Then one query on `document_fetch_batch` grouped by `run_id` shows batches triggered, completed, failed
and pending, cases listed, and cases with an IDPC (design §7.5).

AC16 – Logging
Each batch logs one JSON line with `requestId`, `runId`, `batchNumber`, `batchCount`, `casesInBatch`,
`casesWithIdpc`, `status` (and `failureReason` when `FAILED`).
Nightly discovery logs one line with `runId`, `casesListed`, `casesAfterDedup`, `batchesCreated`.
The wait task logs one line at the end with `runId`, `batchCount`, `batchesCompleted`, `batchesFailed`,
`batchesPending`, `casesWithIdpc`, `retrievalTasksCreated`, `outcome` (`HANDED_OVER` / `RUN_FAILED`).
No names, URNs or document content are logged.

AC17 – Quality gates
PMD and JaCoCo pass without lowering thresholds; the migration is approved through `migration-reviewer`;
`gradle integration` is green.

**Tests**
- Unit: batching (120 → 50/50/20, 500 → 10), removing duplicates, same start time for all batches; URL
  building (no spaces, no `defendantId`); grouping by (case, defendant); row update `COMPLETED` /
  `FAILED` and no overwrite on retry; 5xx, timeout, 429 and 4xx paths; wait task: pending → retry, all
  completed → hand-over, any failed → run failed, retries used up → run failed, retried after partial
  hand-over; hand-over with stagger and priority flags on and off; retry settings bound from config.
- Integration (`src/integrationTest`, WireMock Progression stub, synthetic IDs only): nightly run with two
  batches, cases with a new IDPC, non-IDPC only and no documents, RETRIEVE created only after both rows
  are `COMPLETED`; 500 then 200 is retried and the wait task waits for it; one batch with a 4xx → no
  RETRIEVE for the whole run and the ERROR line; toggle off gives today's CHECK behaviour; intraday
  unchanged with the toggle on.

**Out of scope:** intraday discovery; the nightly `is-hearing-for-cases-enabled = false` path; manual
flows; any change to the stagger/priority policy or flags; Progression type filter (DD-43977); unique
index on `case_documents`; purge of `document_fetch_batch`; clean-up of the CHECK task; Part 2.

> **Jira sync needed:** the DD-43978 description in Jira still has the v2 scope and ACs. Copy this
> section into Jira once it is approved.

---

## Decisions (refinement, 03-Dec-2026)

| # | Topic | Decision |
|---|---|---|
| 1 | A batch fails, or the wait times out | Whole run fails: no RETRIEVE for any case of the run; ERROR log with run, batches, reasons and "no retrieval tasks created"; the next nightly run retries all cases |
| 2 | How long the wait task waits | New `cdk.jobmanager.retry.fetch-batches-await`, 400 × 30 s, same style as existing retry settings |
| 3 | Batch task retry | New `cdk.jobmanager.retry.fetch-documents-batch`, 5 × 60 s |
| 4 | 429 Too Many Requests | Retried like a 5xx; no `Retry-After` handling |
| 5 | Batch size and spacing | 50 per batch; no spacing – all batches start together |
| 6 | Unique index on `case_documents` | Not in this ticket (the risk exists today) |
| 7 | Purge of `document_fetch_batch` | Not in this ticket |
| 8 | Multi-defendant cases | Same as today: one placeholder and RETRIEVE per defendant |
| 9 | Order of cases into batches | Same order as `NightlyEntryTaskPlanner` today |
| 10 | Document for a case not in the batch | Dropped; count in the batch log line |
| 11 | Zero cases after dedupe | Nothing created; log `batchesCreated=0` |
| 12 | Non-HTTP errors (bad response, DB error, hand-over exception) | Retried like a 5xx |
| 13 | Rows still `PENDING` when the wait task gives up | Left as they are; the ERROR line is the outcome |
| 14 | Log format | `key=value` in the message; 429 at WARN |
| 15 | Env-var names | `CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED`, `CP_CDK_INGESTION_DOCUMENT_BATCH_SIZE` |
| 16 | Integration tests | Run the IT suite twice: toggle on (main) and toggle off (tagged group) |

## Open questions

| ID | Question | Proposed answer | Who |
|---|---|---|---|
| OQ-1 | Retention of `document_fetch_batch` rows (IDs plus the material file label) | Agree a period; add a purge in a later ticket if needed | Information assurance |
| OQ-2 | Can Progression/APIM take all nightly batches at once (no spacing)? Maximum `caseId` count and URL length | Batch size 50; watch 429s in NFT and production | Progression, APIM |
| OQ-3 | Should intraday adopt batching later? | Out of scope for DD-43978; separate ticket if wanted | Service owner |
