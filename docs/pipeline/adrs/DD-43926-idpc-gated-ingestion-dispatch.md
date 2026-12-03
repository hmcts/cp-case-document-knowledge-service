# ADRs – DD-43926: Create IDPC ingestion tasks only when an IDPC is available

Jira: [DD-43926](https://hmcts.atlassian.net/browse/DD-43926) (spike — investigation & recommendation).
Design paper: [`../DD-43926-idpc-gated-ingestion-dispatch/02-design.md`](../DD-43926-idpc-gated-ingestion-dispatch/02-design.md) (v3, 03-Dec-2026)
Tickets: parent [DD-43976](https://hmcts.atlassian.net/browse/DD-43976) – see [`../DD-43926-idpc-gated-ingestion-dispatch/03-stories.md`](../DD-43926-idpc-gated-ingestion-dispatch/03-stories.md)

## ADR-001: Fetch documents for many cases in one Progression call, one task per batch

- **Status:** Proposed (TA forum); refined by ADR-004 (nightly only)
- **Context:** Today one `CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS` task is created per listed case. Each one calls Progression, which returns every document type, and CDKS keeps only the IDPC. Progression `courtdocumentsearch` already accepts a comma-separated list of `caseId` values and reads them with one database query (design §5.1).
- **Decision:** Discovery removes duplicate case IDs, orders them by hearing date and splits them into batches of N (default 50). It creates one `FETCH_DOCUMENTS_BATCH` job per batch, with start times S seconds apart. Each job makes **one** Progression call on the existing endpoint and media type. How results become RETRIEVE tasks is set by ADR-004.
- **Consequences:**
  - (+) About 50 times fewer jobs and Progression calls, at a planned rate.
  - (+) Retry per batch; pending batches survive a pod restart.
  - (−) Batch size is limited by APIM URL length and rate limits (to confirm).
  - (−) It is still polling: a new IDPC is seen at the next discovery run.
- **Not chosen:** one long task that loops over all batches (lost on restart, retries repeat finished batches, no rate control).

## ADR-002: Type filter – Progression adds `sectionId`, tracked in DD-43977

- **Status:** Direction agreed; delivery tracked in [DD-43977](https://hmcts.atlassian.net/browse/DD-43977)
- **Context:** Without a type filter, Progression returns every document type for every case in the batch, and CDKS drops all but the IDPC.
- **Decision:** The Progression team adds a `sectionId`-based type filter to the batched query in their own service. Until it is live, CDKS calls without a filter and keeps its existing `ProgressionDtoMapper` type check. When it is live, CDKS adds the parameter behind its own toggle (DD-43977). This design does not specify the Progression change (design §6).

## ADR-003: Consume Progression document events from Azure Service Bus

- **Status:** Deferred – target design, no implementation ticket now
- **Context:** Polling finds a new IDPC only at the next run. HMCTS standards for Modern by Default services require cross-service async events to use Azure Service Bus with Managed Identity. CPP is upgrading its events to Service Bus.
- **Decision (target):** CDKS subscribes to a Progression court-document event on Service Bus, with a subscription filter on `documentTypeId` and Managed Identity. It stores events in a local IDs-only table, `document_availability`, unique on (case, defendant, material). The Part 1 batch fetch stays as a nightly safety check.
- **Consequences:**
  - (+) A new IDPC is picked up in seconds, with no Progression call for most cases.
  - (−) Depends on Progression and Platform (topic, subscription, event contract).
  - (−) A new table, which needs a retention rule and must go through `migration-reviewer`.
- **Not chosen:** a direct Artemis subscription (not in line with the standard; needs user/password and keystore, not Managed Identity), and `public.progression.court-document-added` (its payload has personal data).

## ADR-004: Nightly only – parallel batch tasks find IDPCs; one wait task hands over, all or nothing

- **Status:** Proposed (DD-43978 refinement, 03-Dec-2026)
- **Context:** In design v2 each `FETCH_DOCUMENTS_BATCH` job created RETRIEVE tasks itself, for both nightly and intraday. That bypasses the nightly stagger and priority: today `NightlyEntryTaskPlanner` stamps each CHECK job and RETRIEVE inherits it. The service owner wants the change limited to nightly discovery, with everything after "which cases have an IDPC" left as it is, and no other changes in the ticket.
- **Decision:**
  - Nightly discovery only, `is-hearing-for-cases-enabled = true` path, behind `cdk.ingestion.document-batch-dispatch.enabled`.
  - Discovery splits the cases into batches of 50, inserts one `PENDING` row per batch in `document_fetch_batch` (same `run_id` and `batch_count` on every row), creates all batch jobs with the **same start time** (they run in parallel), then one `AWAIT_DOCUMENT_FETCH_BATCHES` job holding `runId` and `batchCount`.
  - Each batch task, built like `CheckIdpcAvailabilityAllDefendantsTask`, makes one Progression call and updates its row with the new IDPCs found (`idpc_documents` jsonb) or `FAILED` with a reason. Retry: new `cdk.jobmanager.retry.fetch-documents-batch` (5 × 60 s); 429 is retried like a 5xx.
  - The wait task, built like `CheckAllDocumentsIngestionStatusTask`, retries with new `cdk.jobmanager.retry.fetch-batches-await` (400 × 30 s) while any row is `PENDING`.
    - All rows `COMPLETED`: it saves placeholders and creates RETRIEVE for the IDPC cases only, using the existing planner and flags unchanged.
    - **Any row `FAILED`, or retries used up: the whole run creates nothing.** One ERROR line names the run, the batches and the reasons, and says "no retrieval tasks created". The next nightly run retries all cases.
- **Consequences:**
  - (+) The existing stagger and priority apply, unchanged, to only the cases with a real IDPC.
  - (+) One table; each nightly run is visible: batches triggered, completed, failed, cases with an IDPC.
  - (+) The placeholder is saved only at hand-over, so a failed run cannot hide an IDPC from later runs.
  - (+) A clear outcome per run: handed over, or failed with reasons.
  - (−) One failed batch means no nightly ingestion for that night.
  - (−) No spacing: batches hit APIM together; 429s rely on retry.
  - (−) A new migration. No purge yet (retention open with information assurance).
  - (=) No unique index and no clean-up in this ticket. The CHECK task, the old nightly path and the toggle stay: intraday still uses the CHECK task, and the toggle is the rollback switch.
- **Not chosen:**
  - Batch 1 creating the wait task: if batch 1 failed, no wait task would exist.
  - A shared "batches remaining" counter: it loses updates across pods.
  - Splitting a failed batch: it changes the batch count mid-run.
  - Partial hand-over when a batch fails: all-or-nothing preferred.
  - Spaced start times and `Retry-After` handling: not needed for nightly; 429 is retried.
  - Changing intraday: out of scope.
