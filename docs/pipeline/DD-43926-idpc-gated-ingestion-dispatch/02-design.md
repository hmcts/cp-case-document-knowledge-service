# TA Forum Paper: Create IDPC ingestion tasks only when an IDPC is available

| Item | Detail |
|---|---|
| Service | `cp-case-document-knowledge-service` (CDKS) |
| Jira | Spike [DD-43926](https://hmcts.atlassian.net/browse/DD-43926) · parent [DD-43976](https://hmcts.atlassian.net/browse/DD-43976) · type filter [DD-43977](https://hmcts.atlassian.net/browse/DD-43977) · CDKS implementation [DD-43978](https://hmcts.atlassian.net/browse/DD-43978) |
| Pipeline stage | Stage 2 – Architecture and Design (draft v3, not yet approved) |
| Version | **v3 – 03-Dec-2026** |
| Related documents | [`00-input-brief.md`](./00-input-brief.md), [`03-stories.md`](./03-stories.md), [ADRs](../adrs/DD-43926-idpc-gated-ingestion-dispatch.md) |

> [!IMPORTANT]
> **In one line:** nightly discovery asks Progression about **50 cases in one call**, runs all batches
> in parallel, waits until **every batch** of the run has answered, and then creates ingestion tasks
> **only for the cases that really have a new IDPC**, with today's stagger and priority. If any batch
> fails, the whole run creates nothing and the next night tries again.

| Version | Change |
|---|---|
| v1 – 05-Nov-2026 | Batch call per 50 cases, CDKS filters IDPC from the full response |
| v2 – 11-Nov-2026 | After architecture review: proposed a new Progression `documentTypeId` filter; one fetch task per batch creating RETRIEVE directly; Service Bus for Part 2 |
| **v3 – 03-Dec-2026** | Refinement decisions (§7.12) applied. **Nightly discovery only.** Batch tasks only *find* IDPCs; one **wait task** creates RETRIEVE after all batches of the run finish, through the existing stagger/priority planner (ADR-004). Intraday unchanged. Progression change **removed from this paper**: the Progression team adds a `sectionId` type filter in their own service (DD-43977); until then CDKS calls the existing query without a filter. |
| **v3.1 – 04-Dec-2026** | Progression filter delivered as **`documentTypeId`** (not `sectionId`) on branch `dev/DD-43926-courtdocumentsearch-documenttypeid-filter`. The nightly batch call now sends `documentTypeId=<IDPC type id>` and uses a copy of the mapper without the type check (`ProgressionBatchDtoMapper`). Intraday and “Process IDPC” keep `ProgressionDtoMapper` and send no filter. No separate toggle: deploy Progression first (§6, §9.3). |

---

## 1. Summary

Today nightly discovery creates one check task for every listed case. Each task calls Progression,
gets **every document** of the case, and keeps only the IDPC. Most of this work is repeated, and much
of it finds nothing.

| | Today (nightly) | Part 1 – batch fetch + wait (DD-43978) | Part 2 – events (deferred) |
|---|---|---|---|
| Progression calls for 5,000 listed cases | 5,000 | **100** (50 cases per call), in parallel | Zero for cases with an event |
| Jobs before RETRIEVE | 5,000 CHECK jobs | **100 batch jobs + 1 wait job** | – |
| RETRIEVE tasks | One per new IDPC, staggered per listed case | One per new IDPC, staggered **over the IDPC cases only** | From the event |
| Progression change needed | – | **None** (existing endpoint takes a comma-separated `caseId`) | Service Bus event |

## 2. Decisions requested from the forum

| No. | Decision | Section |
|---|---|---|
| D1 | Approve **Part 1 for nightly discovery**: batches of 50 case IDs, one fetch task per batch (all in parallel), one wait task per run, then hand-over to RETRIEVE with the existing stagger and priority; any failed batch fails the whole run. | 7 |
| D2 | Approve the CDKS table `document_fetch_batch` (one row per batch, all batches of a run share a `run_id`). | 7.5 |
| D2a | Note the refinement decisions (all-or-nothing run, retries, no spacing, no unique index, no purge). | 7.12 |
| D3 | Note that the **type filter** is owned by DD-43977: the Progression team adds a `documentTypeId` filter to the batch query in their service; the nightly batch call sends it (v3.1). | 6 |
| D4 | Note **Part 2** (Service Bus events) as the target design. **Deferred.** | 8 |

---

## 3. Background – how it works today

```mermaid
flowchart LR
  S([Nightly / intraday discovery<br/>every 10 min, 07:00–19:50]) --> H[GET_CASES_FOR_HEARING<br/>calls Hearing API]
  H -->|one task for every listed case,<br/>IDPC or no IDPC| C[CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS]
  C -->|one call per case, per run.<br/>Returns ALL document types| P[(Progression<br/>courtdocumentsearch)]
  C -->|CDKS keeps IDPC only.<br/>If new IDPC| R[RETRIEVE_MATERIAL_AND_UPLOAD]
  classDef pain fill:#fdecea,stroke:#c0392b,color:#000;
  class C,P pain;
```

### Problems with the present design

| No. | Problem | Where in code |
|---|---|---|
| P1 | A check task is created for every listed case, even when the case has no IDPC. Many of these tasks do nothing. The exact number is not yet measured (see Section 12). | `GetCasesForHearingTask`, `DiscoveryService.dispatchCaseEligibilityCheck` |
| P2 | The same cases are checked again and again. For a requested court room, intraday discovery runs up to 78 times on the hearing day, and every run calls Progression once per case. | `IntradayDiscoveryScheduler`, `ProgressionClientImpl.getCourtDocumentsForAllDefendants` |
| P3 | Progression returns **every document** of the case (statements, exhibits, notices…). It transforms each one, checks its permissions and sends it to CDKS, and CDKS then throws away everything except the IDPC. | `CourtDocumentQueryView.searchCourtDocuments`, `ProgressionDtoMapper.mapToLatestMaterialInfo:38-42` |
| P4 | An IDPC added after the last run (19:50), or for a case not yet listed, is picked up only at a later run. | Scheduler cron, `scheduled_ingestion_request` |
| P5 | Job rows, retries (3 × 20 s) and logs grow with the number of listed cases, not with the number of IDPCs. This makes support harder. | `CheckIdpcAvailabilityAllDefendantsTask` |
| P6 | The flow is not easy to follow. The service owner has asked: *"task only created when IDPC there, to make things simple."* | `00-input-brief.md` |

## 4. Goals

1. Create an ingestion task only when there is a new IDPC to ingest.
2. Ask Progression only for what CDKS needs: IDPC documents, many cases per call, and no repeat check.
3. Pick up a new IDPC quickly.
4. Do not miss any IDPC, and do not ingest the same material twice.
5. Keep data protection as it is: IDs only in tables, messages and logs, apart from the material file label CDKS already stores today.
6. Keep each change behind a toggle, so it is safe to roll out and roll back.
7. Build the Progression change **generic**, so other services can filter by any document type.

---

## 5. What Progression provides today

We checked the Progression code (`hmcts/cpp-context-progression`, branch `main`, commit `ceebd3c`,
23-Oct-2026).

| Capability | Details | Use in this design |
|---|---|---|
| **Batch query: `GET /courtdocumentsearch?caseId=id1,id2,id3`** | The RAML says `caseId` is "comma separated". The view splits the list and reads all documents for all the cases with **one database query** (`findByProsecutionCaseIds(List)`). The media type is `application/vnd.progression.query.courtdocuments+json`, the **same endpoint and media type CDKS calls today** with one case ID. | **Part 1** – the batch call (Section 7) |
| **Type filter in SQL (paginated search only)** | The paginated search (`courtdocuments.with.pagination`) already filters on the document type, in SQL, through its `sectionId` parameter: `jsonb_extract_path_text(payload, 'documentTypeId')`. It takes only one case ID and returns PDF summaries only. | Basis for the Progression-side type filter (DD-43977, Section 6). Not called by CDKS. |
| **Event: `public.progression.idpc-document-received`** | Raised by `CourtDocumentAddedProcessor` when an IDPC (`41be14e8-9df5-4b08-80b0-1e670bc80a5b`) is added. One event per defendant per material. Payload: `caseId`, `defendantId`, `materialId`, `publishedDate`. Published today on the CPP Artemis public topic. | **The source** for the Part 2 Service Bus event (Section 8) |
| Event `public.progression.court-document-added` | A general event for all documents. Its payload has the case URN and defendant names. | Not used, because it contains personal data |

### 5.1 Batch query – verified in Progression code

**How long it has existed.** `git blame` shows that every line quoted below comes from commit
`27b2bf2a`, "Initial commit of migrated source code", dated 17-Dec-2025, when Progression moved to
GitHub. So the feature is **older than 17-Dec-2025**. Two later commits changed
`CourtDocumentQueryView.java` (`982819b0`, 19-Mar-2026; `f58c1ea2`, 03-Sep-2026), but neither touched
these lines. It is a long-standing, stable part of the API.

#### 5.1.1 Call path, step by step

**Step 1 – RAML contract: the endpoint accepts a list of case IDs.**
File: `progression-query/progression-query-api/src/raml/progression-query-api.raml`
(shortened; unrelated media types and parameters removed)

```yaml
# line 3
baseUri: http://localhost:8080/progression-query-api/query/api/rest/progression
...
# line 342
/courtdocumentsearch:
  get:
      description: |
        ...
        (mapping):
            responseType: application/vnd.progression.query.courtdocuments+json   # line 348
            name: progression.query.courtdocuments                                # line 349
        ...
      queryParameters:
              caseId:                                                             # line 367
                description: caseId(s) - comma separated to be searched           # line 368
                type: string
                example: b44fa9bb-dc36-4375-83a9-ff1bc4cd4374,1f1fba3c-34ee-454e-b3be-5fb845b2de4a
                required: false
              ...
              sectionId:                                                          # line 392
                description: sectionId of the material
                type: string
                required: false
              ...
      responses:
            200:
                body:
                  application/vnd.progression.query.courtdocuments+json:           # line 428
                    example:  !include json/progression.query.courtdocuments.json
                    schema:  !include json/schema/progression.query.courtdocuments.json
```

The `baseUri` plus `/courtdocumentsearch` is the same path that CDKS calls today
(`application-clients.yml`: `court-docs-path`).

**Step 2 – Access control: the CDKS system user is allowed.**
File: `progression-query/progression-query-api/src/main/resources/uk/gov/moj/cpp/progression/query/api/accesscontrol/query-access-control.drl`, lines 32–40

```drools
rule "Query - Access control for  progression.query.courtdocuments"
  when
    $outcome: Outcome();
    $action: Action(name == "progression.query.courtdocuments");
    eval(userAndGroupProvider.isMemberOfAnyOfTheSuppliedGroups($action, "System Users","Court Clerks", ... ))
  then
    $outcome.setSuccess(true);
end
```

**Step 3 – Query API: the request is passed to the view unchanged.**
File: `progression-query/progression-query-api/src/main/java/uk/gov/moj/cpp/progression/query/api/CourtDocumentQueryApi.java`, lines 129–139

```java
@Handles(COURT_DOCUMENTS_SEARCH_NAME)          // "progression.query.courtdocuments" (line 65)
public JsonEnvelope searchCourtDocuments(final JsonEnvelope query) {
    final Optional<UserGroupsDetails> magsGroup = getMagistratesGroup(query);
    final Optional<HearingDetails> hearingDetails = getHearingDetails(query);

    if (magsGroup.isPresent() && hearingDetails.isPresent() && isSharedCourtDocumentsQuery(query, hearingDetails.get())) {
        return requestSharedCourtDocuments(query, magsGroup.get().getGroupId().toString());
    }
    return courtDocumentQueryView.searchCourtDocuments(query);
}
```

The special branch applies only to a Magistrates user **and** a `hearingId` parameter
(`getHearingDetails`, lines 289–293). CDKS sends neither, so the request always goes to the view.

**Step 4 – Query view: the list is split and searched in one go.**
File: `progression-query/progression-query-view/src/main/java/uk/gov/moj/cpp/progression/query/CourtDocumentQueryView.java`

```java
// lines 219-223 – how the caseId parameter is parsed
private List<UUID> commaSeparatedUuidParam2UUIDs(final String strUuids) {
    return Stream.of(strUuids.split(","))
            .map(UUID::fromString)
            .collect(Collectors.toList());
}

// lines 300-303 – branch taken when only caseId is sent (no defendantId)
} else if (isNotEmpty(strCaseIds)) {
    foundSearchParameter = true;
    final List<CourtDocumentEntity> byProsecutionCaseIds = courtDocumentRepository
            .findByProsecutionCaseIds(commaSeparatedUuidParam2UUIDs(strCaseIds));
```

After the read, the same view applies these steps to **every document read**:

| Line | Code | Effect |
|---|---|---|
| 227 | `getUserGroupsByUserId(envelope)` | One user-groups lookup **per request**, not per case |
| 335 | `getAllDocumentTypeAccess()` | One reference-data lookup **per request**, not per case |
| 338 | `.filter(entity -> !entity.isRemoved())` | Removed documents are excluded |
| 340 | `.map(this::courtDocument)` | JSON parse of each document, plus one database lookup per document (`CourtDocumentTransform.java:40`) |
| 341 | `isAllowedToAccessDocumentForGivenAction(...)` | Document-type permission for the caller |
| 343 | `id2CourtDocument.put(courtDocument.getCourtDocumentId(), ...)` | Each court document is returned **once**, even if it matches more than one case |
| 353, 362 | `getPermittedGroups(...)`, `filterPermittedMaterial(...)` | Material-level user-group permission |
| 369 | `sorted(Comparator.comparing(CourtDocument::getSeqNum))` | Stable order |

The per-document cost (lines 338–369) is paid for **every** document type today. The `documentTypeId`
filter (DD-43977, Section 6) removes non-IDPC documents **before** this step, in the SQL query.

**Step 5 – Repository: one SQL query for all cases in the batch.**
File: `progression-viewstore/progression-viewstore-persistence/src/main/java/uk/gov/moj/cpp/prosecutioncase/persistence/repository/CourtDocumentRepository.java`, lines 36–38

```java
@Query("FROM CourtDocumentEntity cde join fetch cde.indices cdi where cdi.prosecutionCaseId in (:caseIds) ORDER BY cde.seqNum ASC")
List<CourtDocumentEntity> findByProsecutionCaseIds(
                @QueryParam("caseIds") final List<UUID> caseIds);
```

**Step 6 – Response: each IDPC tells us its case and its defendants.**
IDPC is a defendant-level document. File: `progression-query/progression-query-view/src/main/java/uk/gov/moj/cpp/progression/query/CourtDocumentTransform.java`, lines 62–64

```java
private void map(final DefendantDocument document, CourtDocumentIndex.Builder index) {
    index.withCaseIds(Arrays.asList(document.getProsecutionCaseId()));
    index.withDefendantIds(document.getDefendants());
```

So in a batch response, every IDPC `documentIndices[]` item has exactly **one** `caseId` and its list
of `defendantIds`. CDKS can group the results by case and defendant without ambiguity.

**Step 7 – Progression's own unit test already uses a comma-joined list.**
File: `progression-query/progression-query-view/src/test/java/uk/gov/moj/cpp/progression/query/CourtDocumentQueryViewTest.java`

```java
// line 512
public void shouldFindDocumentsByCaseIdsAndApplicationIdPermitted() throws IOException {
    shouldFindDocuments(true, true, asList(UUID.randomUUID(), UUID.randomUUID()), null, ...);
}
// line 1092 (inside the helper) – how the request parameter is built
jsonBuilder.add(CASE_ID_SEARCH_PARAM, caseIds.stream().map(UUID::toString).collect(Collectors.joining(",")));
```

#### 5.1.2 Findings that affect the design

| No. | Finding | Evidence | Effect on the design |
|---|---|---|---|
| E1 | The list is split on `,` with **no trimming**. An ID with a space fails `UUID.fromString`, and the whole request fails. | `CourtDocumentQueryView.java:219-223` | CDKS joins IDs with `,` and no spaces (Section 7.4). |
| E2 | Do **not** send `defendantId` in the batch call. With it, a different branch runs (`findByProsecutionCaseIdAndDefendantId`), and the master-defendant lookup works only for one case (`caseIdList.size() == 1`). | `CourtDocumentQueryView.java:265-296` | CDKS sends `caseId` only. |
| E3 | Today Progression does **not** filter by type in this query. The response holds every document type. | Steps 4–5 (no type predicate) | Superseded (v3.1): Progression now accepts `documentTypeId`; the nightly batch call sends it (Section 6). |
| E4 | There is no limit on the number of IDs in Progression code. The practical limits are the URL length (APIM) and the response size. | `CourtDocumentQueryView.java:219-223`, `CourtDocumentRepository.java:36` | Batch size is configurable (default 50). |
| E5 | Permission lookups are made **once per request**, so batching also cuts Progression's own calls to user groups and reference data. | `CourtDocumentQueryView.java:227, 335` | Extra benefit, no action. |
| E6 | A document linked to more than one case in the batch is returned only once. | `CourtDocumentQueryView.java:343` | When grouping, CDKS links the document to each `caseId` in its list. For IDPC there is only one (Step 6). |
| E7 | The response schema lists `"required": ["documents"]`, but the property is `documentIndices`. CDKS uses this media type successfully today. | `progression-query-api/src/raml/json/schema/progression.query.courtdocuments.json` | Raise to Progression as a minor fix (DD-43977). |
| E8 | `courtdocuments-all` (System Users only) also takes a list of case IDs, but **skips the user-group and material permission filtering**. | DRL lines 42–47, `CourtDocumentQueryView.java:469-490` | **Not used.** CDKS stays on the permission-checked `courtdocuments` mapping. |

#### 5.1.3 How an IDPC is identified

An IDPC is identified **only** by `document.documentTypeId == 41be14e8-9df5-4b08-80b0-1e670bc80a5b`.

| Source | What it shows |
|---|---|
| Progression reference-data fixture `progression-query-view/src/test/resources/get-all-document-type-access.json:2205-2210` | `"id": "41be14e8-…"`, `"section": "IDPC bundle"`, `"sectionCode": "IDPC"`, `"documentCategory": "Defendant level"` |
| Progression `CourtDocumentAddedProcessor.java:62` | `IDPC_DOCUMENT_TYPE_ID = fromString("41be14e8-9df5-4b08-80b0-1e670bc80a5b")` – the same ID raises `idpc-document-received` |
| CDKS `application-clients.yml:31` | `doc-type-id: "41be14e8-9df5-4b08-80b0-1e670bc80a5b"` |

The CDKS type check, the event and any future Progression filter use **one and the same type ID**, so
Part 1 and Part 2 agree on what an IDPC is.

**The name is not reliable.** Progression's own integration test adds an IDPC with
`"name": "SJP Notice"` (`progression-integration-test/src/test/resources/progression.add-idpc-court-document.json:12-14`).
This is why the filter is on the type ID and never on the name.

---

## 6. Type filter – Progression `documentTypeId` (DD-43977), used by the nightly batch call

Without a filter, Progression returns **every document type** for each case (E3), and CDKS keeps only
the IDPC through its type check in `ProgressionDtoMapper`.

- **Progression change (DD-43977, Progression team's repo):** branch
  `dev/DD-43926-courtdocumentsearch-documenttypeid-filter` adds an optional **`documentTypeId`** query
  parameter (one or more UUIDs, comma separated) to `courtdocumentsearch`. For `caseId` searches it is
  applied in SQL (`findByProsecutionCaseIdsAndDocumentTypeIds`, `jsonb_extract_path_text(payload,
  'documentTypeId')`) and again in memory for all search paths. Absent = all types (unchanged). An
  invalid UUID returns **400**. Endpoint path, media type and response shape are unchanged.
- **CDKS (DD-43978, v3.1):** only the nightly batch call (`ProgressionClient.getCourtDocumentsForCases`,
  used by `FETCH_DOCUMENTS_BATCH`) sends `documentTypeId=<cqrs.client.progression.doc-type-id>`. Its
  response is read by **`ProgressionBatchDtoMapper`**, a copy of `ProgressionDtoMapper` without the type
  check, because Progression has already filtered.
- **Unchanged:** `ProgressionDtoMapper` and the per-case calls (`getCourtDocuments`,
  `getCourtDocumentsForAllDefendants`) used by intraday, the nightly toggle-off path and "Process IDPC"
  send no filter and keep the CDKS type check.
- **Deployment order (decision, 04-Dec-2026): no separate CDKS toggle for the filter.** An older
  Progression would most likely ignore the unknown parameter and return every type, which the batch
  mapper would not drop. So the Progression change must be deployed in an environment **before**
  `cdk.ingestion.document-batch-dispatch.enabled` is switched on there.
- **400 risk:** CDKS treats a 4xx (not 429) as a failed batch, which fails the whole run. The configured
  `doc-type-id` must be a valid UUID (it is: `41be14e8-…`).
- **Ask Progression:** confirm the query plan for the `documentTypeId` predicate (no index of its own; the
  `caseId` predicate narrows rows first).

---

## 7. Part 1 – Nightly batch fetch, wait for all batches, then hand over (DD-43978)

### 7.1 Scope

| Flow | Change |
|---|---|
| **Nightly discovery**, `cqrs.client.hearing.is-hearing-for-cases-enabled = true`, toggle `cdk.ingestion.document-batch-dispatch.enabled = true` | **Yes** – this section |
| Same, toggle off | None: one CHECK task per case, as today |
| Nightly, `is-hearing-for-cases-enabled = false` (one `GET_CASES_FOR_HEARING` per room and date) | None |
| Intraday discovery, `GET_CASES_FOR_HEARING` | None |
| Manual "Process IDPC" (`/ingestions/start-by-case`), manual `/ingestions/start` | None |
| `RETRIEVE_MATERIAL_AND_UPLOAD` and everything after it | None |

**Principle:** the new logic only answers *which listed cases really have a new IDPC*. From there,
everything is as today: same placeholder, same latest-defendant flag, same RETRIEVE job data, same
`NightlyEntryTaskPlanner` stagger and priority, same flags.

### 7.2 Idea

```mermaid
flowchart LR
  S([Nightly discovery<br/>02:00]) --> H[Hearing API<br/>no change]
  H -->|dedupe as today,<br/>batches of 50| T[(document_fetch_batch<br/>N rows PENDING<br/>same run_id)]
  S --> F[FETCH_DOCUMENTS_BATCH ×N<br/>all start together]
  S -->|after all batch jobs| A[AWAIT_DOCUMENT_FETCH_BATCHES<br/>runId, batchCount]
  F -->|ONE call per batch<br/>caseId=c1,…,c50| P[(Progression<br/>courtdocumentsearch)]
  P -->|documents| F
  F -->|its row → COMPLETED<br/>+ IDPCs found, or FAILED| T
  A -->|any row PENDING? retry<br/>any FAILED? run fails| T
  A -->|all COMPLETED:<br/>IDPC cases only,<br/>existing stagger + priority| R[RETRIEVE_MATERIAL_AND_UPLOAD<br/>unchanged]
  F -.->|case with no IDPC| X((nothing))
  classDef new fill:#e8f6ef,stroke:#1e8449,color:#000;
  class F,A,T new;
```

**Today against Part 1, for 200 listed cases of which 100 have a new IDPC:**

| | Today | Part 1 |
|---|---|---|
| Jobs before RETRIEVE | 200 CHECK | 4 batch + 1 wait |
| Progression calls | 200 | 4 |
| RETRIEVE jobs | 100 | 100 |
| Stagger slots used | 200 (one per listed case) | 100 (IDPC cases only) |

### 7.3 Flow

```mermaid
sequenceDiagram
  autonumber
  participant D as Nightly DiscoveryService
  participant DB as document_fetch_batch
  participant TM as Task manager
  participant F as FETCH_DOCUMENTS_BATCH ×N
  participant P as Progression
  participant A as AWAIT_DOCUMENT_FETCH_BATCHES
  D->>D: matched hearing cases → dedupe (as today) → batches of 50
  D->>DB: insert N rows PENDING, same run_id, batch_count = N (one transaction)
  D->>TM: N batch jobs, all with the same start time (run in parallel)
  D->>TM: 1 wait job (runId, batchCount = N)
  par each batch job
    F->>P: GET courtdocumentsearch?caseId=c1,…,c50&documentTypeId=<IDPC>
    P-->>F: IDPC documents only (documentTypeId filter)
    F->>F: IDPC only, latest per (case, defendant), skip already held
    F->>DB: its row → COMPLETED + idpc_documents (or FAILED)
  end
  loop while any row PENDING (fetch-batches-await: 400 × 30 s)
    A->>DB: count rows by status
  end
  alt all rows COMPLETED
    A->>DB: read idpc_documents
    A->>A: placeholder per new IDPC; NightlyEntryTaskPlanner over IDPC cases (existing flags)
    A->>TM: RETRIEVE_MATERIAL_AND_UPLOAD per new IDPC (unchanged job data)
  else any row FAILED, or retries used up with a row PENDING
    A->>A: ERROR "no retrieval tasks created" – nothing saved, nothing dispatched
  end
```

### 7.4 Batches and start times

1. **Cases.** Nightly discovery gets and deduplicates the matched hearing cases exactly as today
   (`NightlyEntryTaskPlanner`'s case map keeps each case once with its nearest hearing date).
2. **Batches** of `cdk.ingestion.document-batch.size` (default 50): 200 cases → 4, 500 → 10, 600 → 12.
   A batch is **never split**, so the batch count is fixed for the run. 50 UUIDs make about 1,850
   characters in the URL. IDs are joined with `,` and **no spaces** (E1); `defendantId` is not sent (E2).
3. **Start time: no spacing.** Every batch job, and the wait job, gets the run's start time. The task
   manager runs the batches in parallel, up to its thread limit (§7.4.1). A 429 from APIM is retried
   like a 5xx (§7.9).
4. **Priority** of the batch and wait jobs: the existing nightly default. RETRIEVE priorities come from
   the planner at hand-over (§7.8).

#### 7.4.1 How task manager runs jobs

Checked in `cp-task-manager`, commit `ca4c60c`, module `task-manager-service`.

| Fact | Evidence |
|---|---|
| Jobs are rows in the database, so they survive a restart | `persistence/service/JobService.java` |
| A job does not run before its `assignedTaskStartTime` | `domain/executor/TaskExecutor.java:180` |
| Jobs are picked by priority (1 = highest), then by start time | `JobService.java:84-111` |
| Retry is per job, using the task's own retry list (`getRetryDurationsInSecs()`; without it, no retry) | `TaskExecutor.java:241` |
| The executor polls every 5 s, takes up to 50 jobs, and runs them on 5–10 threads per pod, with no per-type limit | `domain/executor/JobExecutor.java:100-149` |

So with 2 pods, about 10–20 batch calls run at the same time; 100 batches finish in a few rounds.

### 7.5 Table `document_fetch_batch`

One Flyway migration, next free version, through `migration-reviewer`.

**One row per batch. All batches of one nightly run share the same `run_id`**, and every row repeats
`batch_count` and `run_started_at`, so each run can be seen in one query: batches triggered, finished,
failed, and cases with an IDPC.

| Column | Type | Notes |
|---|---|---|
| `run_id` | uuid | One per nightly run, shared by all its batches |
| `batch_number` | int | 1 … `batch_count`. **Primary key `(run_id, batch_number)`** |
| `batch_count` | int | Number of batches the run triggered (same on every row of the run) |
| `run_started_at` | timestamptz | When nightly discovery created the run (same on every row) |
| `request_id` | varchar | Correlation ID of the run, for logs |
| `status` | varchar | `PENDING` → `COMPLETED` or `FAILED` |
| `cases` | jsonb | The ≤ 50 cases of the batch: `caseId` and nearest `hearingDate` |
| `cases_in_batch` | int | Size of `cases` |
| `cases_with_idpc` | int | Cases with at least one new IDPC (0 if none) |
| `idpc_documents` | jsonb | **The summary**: one item per new IDPC, per (case, defendant). Empty array if none. Null while `PENDING` or if `FAILED`. |
| `failure_reason` | varchar | `RETRIES_EXHAUSTED` (5xx, timeout or 429 after the last retry) or `CLIENT_ERROR_4XX`; null otherwise. Never the response body. |
| `created_at`, `updated_at` | timestamptz | |

Indexes: primary key; `(run_id, status)` for the wait task.

**Example rows of one run (synthetic IDs)** – batch 3 failed, so this run creates no RETRIEVE (§7.7):

| run_id | batch_number | batch_count | status | cases_in_batch | cases_with_idpc | failure_reason |
|---|---|---|---|---|---|---|
| `aaaa…0001` | 1 | 4 | COMPLETED | 50 | 23 | |
| `aaaa…0001` | 2 | 4 | COMPLETED | 50 | 31 | |
| `aaaa…0001` | 3 | 4 | FAILED | 50 | 0 | RETRIES_EXHAUSTED |
| `aaaa…0001` | 4 | 4 | COMPLETED | 50 | 18 | |

**Example `idpc_documents` (synthetic IDs):**

```json
[
  {
    "caseId": "11111111-1111-4111-8111-111111111111",
    "defendantId": "33333333-3333-4333-8333-333333333333",
    "courtDocumentId": "44444444-4444-4444-8444-444444444444",
    "materialId": "55555555-5555-4555-8555-555555555555",
    "materialName": "idpc-bundle.pdf",
    "uploadDateTime": "2026-11-04T09:15:00Z",
    "hearingDate": "2026-12-04"
  }
]
```

Only the fields the RETRIEVE job data already carries today. `materialName` is the file label CDKS
already stores in RETRIEVE job data. No names, URNs or document content. About 300 bytes per item: a
batch of 50 cases with two defendants each is about 30 KB.

**Per-run report:**

```sql
SELECT run_id, run_started_at, max(batch_count) AS batches_triggered,
       count(*) FILTER (WHERE status = 'COMPLETED') AS completed,
       count(*) FILTER (WHERE status = 'FAILED')    AS failed,
       count(*) FILTER (WHERE status = 'PENDING')   AS pending,
       sum(cases_in_batch) AS cases, sum(cases_with_idpc) AS cases_with_idpc
  FROM document_fetch_batch
 GROUP BY run_id, run_started_at
 ORDER BY run_started_at DESC;
```

**Retention:** no purge in DD-43978. Rows are small (about 100 a night for 5,000 cases). The period is
an open question for information assurance; a purge can follow in a later ticket.

**Why one table and no counter.** The wait task gets `batchCount` in its own job data, and checks rows
by status. A shared "batches remaining" counter is not used: two pods finishing batches together could
lose an update.

### 7.6 `FETCH_DOCUMENTS_BATCH` – built like `CheckIdpcAvailabilityAllDefendantsTask`

It makes the same Progression call as the CHECK task (same endpoint, media type, APIM + Managed Identity
client, `CJSCPPUID` header), with up to 50 case IDs instead of one.

| | `CheckIdpcAvailabilityAllDefendantsTask` (today) | `FetchDocumentsBatchTask` (new) |
|---|---|---|
| Shape | `@Component @Task(...) implements ExecutableTask` | Same |
| Job data in | `requestId`, `cppuid`, `caseId` | `requestId`, `cppuid`, `runId`, `batchNumber`, `batchCount`, `caseIds` (≤ 50) |
| Progression call | `ProgressionClient.getCourtDocumentsForAllDefendants(caseId, cppuid)` | New `ProgressionClient.getCourtDocumentsForCases(List<UUID> caseIds, cppuid)`: same path and headers, `caseId` comma-joined, no spaces, no `defendantId` |
| Keep IDPC only | `ProgressionDtoMapper.mapToLatestMaterialInfo` | Same mapper, unchanged |
| Latest material | Per `defendantId` (one case) | Per **(`caseIds[0]`, `defendantId`)**; `LatestMaterialInfo` already carries `caseIds` (E6). Multi-defendant cases: one entry per defendant, as today. |
| "Already held" | `IdpcAvailabilityService` via `DocumentIdResolver` | Same rule, through a new select-only `IdpcAvailabilityService.findNewIdpcDocuments(caseId, materials)` |
| Placeholder | Saved | **Not saved here** (§7.8) |
| Output | Dispatches RETRIEVE | **Updates its own `document_fetch_batch` row** |
| Retry | `cdk.jobmanager.retry.default` (3 × 20 s) | New `cdk.jobmanager.retry.fetch-documents-batch` (5 × 60 s), same `RetryConfig` pattern |

The row update is `... WHERE run_id = ? AND batch_number = ? AND status = 'PENDING'`, so a retried batch
cannot overwrite a finished row. On the last attempt, a failure sets the row to `FAILED` instead of
asking for another retry. **Last attempt = `getRetryAttemptsRemaining() == 1`** (code review B1): task-manager
1.0.11 starts a job at `max-attempts`, decrements on each retry and never picks up a job at 0, so
`max-attempts` is the **total number of attempts** (5 × 60 s = 5 calls, 4 waits). Both new retry settings
must be at least 2; the service refuses to start otherwise (N3).

### 7.7 `AWAIT_DOCUMENT_FETCH_BATCHES` – the wait task

Built like `CheckAllDocumentsIngestionStatusTask`: check the database; if not ready, return
`INPROGRESS` with `shouldRetry = true`.

| Point | Behaviour |
|---|---|
| Created | By nightly discovery, **after** all batch jobs. Job data: `runId`, `requestId`, `cppuid`, `batchCount`. |
| Retry | New `cdk.jobmanager.retry.fetch-batches-await` – 400 × 30 s (about 3 h 20 min), same `RetryConfig` pattern. Used up = the deadline. |
| Any row `PENDING` | Retry |
| All `batchCount` rows `COMPLETED` | **Hand over** (§7.8). Log `outcome=HANDED_OVER`. |
| **Any row `FAILED`** | **Whole run fails.** No placeholder and no RETRIEVE for any case of the run. One ERROR line with `runId`, `batchCount`, the failed batch numbers with their `failure_reason`, and "no retrieval tasks created". Log `outcome=RUN_FAILED`. The task completes (no further retry). |
| **Retries used up with any row still `PENDING`** | **Whole run fails**, as above, listing the pending batch numbers. |
| Retried after a partial hand-over (pod restart) | Each material is re-checked as "already held" before its placeholder, so nothing is dispatched twice |

The next nightly run fetches every case of a failed run again, because nothing was saved for them.

### 7.8 Hand-over – existing behaviour from here on

Only when **every** row of the run is `COMPLETED`.

1. Read `idpc_documents` from all rows of the run (for example 100 cases out of 200).
2. Per case, per defendant: re-check "already held", save the `WAITING_FOR_UPLOAD` placeholder, and set
   the latest-defendant flag **exactly as `IdpcAvailabilityService` does today**.
3. Pass these cases (`caseId`, `hearingDate`) to the **existing** `NightlyEntryTaskPlanner` with the
   **existing** flags `scheduler.nightly-discovery.stagger.*` and `scheduler.nightly-discovery.priority.*`.
   Today the planner stamps each CHECK job and RETRIEVE inherits it; now it stamps the RETRIEVE jobs
   directly. Same policy (nearest hearing first), over the IDPC cases only. All RETRIEVE jobs of one case
   share its start time and priority. With both flags off, every RETRIEVE starts now at the default
   priority, as today.
4. Build RETRIEVE job data with `RetrieveMaterialAndUploadJobDataService`, unchanged. From
   `RETRIEVE_MATERIAL_AND_UPLOAD` onwards nothing changes (`CTX_LATEST_DEFENDANT` still drives
   `CheckIngestionStatusForAllDefendantsTask`).

> [!IMPORTANT]
> **Why the placeholder is saved by the wait task, not the batch.**
> `DocumentIdResolver.SQL_FIND_EXISTING_DOC_FOR_DEFENDANT` counts `WAITING_FOR_UPLOAD` as "already held".
> If a batch saved it and the run then failed, every later run would skip that material and the IDPC
> would never be ingested. Saved only at hand-over, a failed run leaves nothing behind, and the next
> nightly run finds the IDPC again.

### 7.9 Error handling

| Situation | Batch row | Run |
|---|---|---|
| 5xx, timeout or 429 | Retry with `fetch-documents-batch` (5 × 60 s); stays `PENDING`. 429 logged as throttled. | – |
| Retries used up | `FAILED` (`RETRIES_EXHAUSTED`); case IDs at ERROR (IDs only) | Run fails, no RETRIEVE |
| Other 4xx | No retry; `FAILED` (`CLIENT_ERROR_4XX`); ERROR with batch size and case IDs | Run fails, no RETRIEVE |
| A row never leaves `PENDING` | – | Wait task's retries used up → run fails, no RETRIEVE |
| Wait task itself fails | – | Nothing was saved, so the next nightly run finds the IDPCs again |
| Hand-over fails part-way | – | The hand-over runs in its own transaction (`REQUIRES_NEW`), so every placeholder and RETRIEVE job of the run is rolled back; the wait task retries it, and on its last attempt logs the run-failed ERROR (M1) |
| The wait job cannot be dispatched | Rows stay `PENDING` | Discovery logs the run-failed ERROR (`reason=AWAIT_DISPATCH_FAILED`) with the `runId` (M3) |
| Pod restart | Nothing special: jobs and rows are in the database | – |
| Two placeholder saves for the same material (hand-over and a manual "Process IDPC" or intraday CHECK at the same moment) | Re-check at hand-over. The remaining race exists today and is not changed by this ticket. | – |

### 7.10 Configuration (added to the toggle inventory, DD-43875)

| Property | Default |
|---|---|
| `cdk.ingestion.document-batch-dispatch.enabled` | **false** (`CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED`) |
| `cdk.ingestion.document-batch.size` | 50 (`CP_CDK_INGESTION_DOCUMENT_BATCH_SIZE`) |
| `cdk.jobmanager.retry.fetch-documents-batch.max-attempts` / `.delay-seconds` | 5 / 60 (`CDK_JOBMANAGER_RETRY_FETCH_DOCUMENTS_BATCH_*`) |
| `cdk.jobmanager.retry.fetch-batches-await.max-attempts` / `.delay-seconds` | 400 / 30 (`CDK_JOBMANAGER_RETRY_FETCH_BATCHES_AWAIT_*`) |
| `scheduler.nightly-discovery.stagger.*`, `scheduler.nightly-discovery.priority.*` | **Unchanged** |

Both retry settings are new fields in `JobManagerRetryProperties`, beside `default`,
`verify-document-status` and `questions-retry`.

### 7.11 Gains, trade-offs and limits

- **Gains:** about 50 times fewer jobs and Progression calls for nightly; retry per batch; survives a
  restart; RETRIEVE only for a real new IDPC, staggered over IDPC cases only; each nightly run visible
  in one table.
- **Trade-off – all or nothing:** one failed batch means no ingestion for the whole run that night;
  the next night retries everything. Chosen for simplicity and a clear outcome per run.
- **Trade-off – no spacing:** batches hit APIM together; 429s are retried. Watch 429s when switching on.
- **Trade-off – waiting:** RETRIEVE waits for the slowest batch (at most about 3 h 20 min). Nightly
  runs at 02:00, before court.
- **Dependency:** the batch call relies on Progression's `documentTypeId` filter (§6); Progression must be
  deployed first in each environment before the batch toggle is switched on.
- **Limit:** still polling; intraday is unchanged. Part 2 removes the polling.

### 7.12 Refinement decisions (03-Dec-2026)

| # | Topic | Decision |
|---|---|---|
| 1 | A batch fails, or the wait times out | Whole run fails; no RETRIEVE; ERROR with run, batches, reasons, "no retrieval tasks created" |
| 2 | Wait length | New `fetch-batches-await` retry, 400 × 30 s |
| 3 | Batch retry | New `fetch-documents-batch` retry, 5 × 60 s |
| 4 | 429 | Retried like a 5xx; no `Retry-After` handling |
| 5 | Batch size and spacing | 50 per batch; no spacing |
| 6 | Unique index on `case_documents` | Not in this ticket |
| 7 | Purge of `document_fetch_batch` | Not in this ticket |
| 8 | Multi-defendant cases | Same as today |
| 9 | Order of cases into batches | Same order as `NightlyEntryTaskPlanner` today |
| 10 | Document for a case not in the batch | Dropped; counted in the batch log line |
| 11 | Zero cases after dedupe | Nothing created; log `batchesCreated=0` |
| 12 | Non-HTTP errors | Retried like a 5xx in both tasks |
| 13 | Rows still `PENDING` when the wait task gives up | Left as they are |
| 14 | Log format | `key=value` in the message; 429 at WARN |

---

## 8. Part 2 – Progression events on Azure Service Bus

> [!NOTE]
> **Deferred.** Part 2 is the target design only. No implementation ticket is raised for it now. It
> will be picked up once Part 1 is live and Platform's Service Bus timeline is known.

### 8.1 Idea

CPP is upgrading its events to **Azure Service Bus**. This matches the HMCTS standard for Modern by
Default services: **cross-service async events go through Azure Service Bus, with Managed Identity**,
idempotent handlers and explicit dead-letter handling. CDKS will subscribe to Progression's document
events on Service Bus, filtered to the IDPC type.

With a complete event (Section 8.3), CDKS can create the RETRIEVE task **straight from the event**,
with **no call to Progression**.

```mermaid
flowchart LR
  subgraph PR[Progression]
    PE[CourtDocumentAddedProcessor]
  end
  subgraph ASB[Azure Service Bus]
    T[[Topic<br/>progression.court-document-events]]
    SUB[/Subscription: cdks-idpc<br/>SQL filter:<br/>documentTypeId = IDPC/]
    DLQ[(Dead-letter queue)]
    T --> SUB
    SUB -.->|after max deliveries| DLQ
  end
  subgraph CD[CDKS]
    L[DocumentEventListener<br/>Managed Identity]
    TB[(document_availability<br/>IDs only)]
    DS[Discovery]
    F[FETCH_DOCUMENTS_BATCH<br/>nightly safety check only]
    R[RETRIEVE_MATERIAL_AND_UPLOAD]
  end
  PE -->|IDs-only event,<br/>documentTypeId as property| T
  SUB --> L
  L -->|save, no duplicates| TB
  L -->|case already in CDKS:<br/>ingest now| R
  DS -->|listed case found in table:<br/>no Progression call| R
  DS -->|nightly: listed cases<br/>with no event| F
  F --> R
  classDef bus fill:#e8f1fb,stroke:#1f618d,color:#000;
  class T,SUB,DLQ bus;
```

### 8.2 How CDKS behaves with events

| Case | What CDKS does | Progression calls |
|---|---|---|
| A new IDPC version for a case CDKS **already holds** | The listener saves the row and creates the RETRIEVE task at once (seconds). | **None** |
| An IDPC for a case **not yet in scope** | The listener saves the row. When the case is listed, discovery finds it in the table and creates RETRIEVE. | **None** |
| A listed case with **no event row** | Nothing intraday. The **nightly safety check** runs the Part 1 batch fetch for these cases. This covers missed events, IDPCs added before go-live, and documents changed to the IDPC type after being added. | One filtered call per 50 cases, nightly only |
| The same event delivered twice | The unique key means the second insert does nothing. | None |

So **intraday Progression calls for IDPC fall to zero**. Part 1 stays as the nightly safety net and as
the fallback while events are not yet live.

### 8.3 Event contract (to agree with Progression)

**One generic event for all court document types**, IDs only, with the type as a message property. Any
service can subscribe to the types it needs with a subscription filter, so any service can filter on the type it needs.

| Part | Field | Notes |
|---|---|---|
| Message properties (used by subscription filters) | `eventName` = `court-document-available`, `documentTypeId`, `eventVersion` | Service Bus SQL filters work on properties, so the body is never read to route the message |
| `MessageId` | `eventId` (UUID) | Enables Service Bus duplicate detection on the topic |
| Body | `eventId`, `caseId`, `defendantId`, `courtDocumentId`, `documentTypeId`, `materialId`, `materialName`, `uploadDateTime`, `publishedAt` | Everything CDKS needs for the placeholder and RETRIEVE. One message per defendant per material, as today. |
| Not included | Case URN, names, dates of birth, addresses, document content | Same data-protection rule as today |

> [!NOTE]
> `materialName` is the file label of the material. CDKS already receives it from the query and stores
> it today (`case_documents.doc_name`). Its use in a cross-service message is to be confirmed by
> information assurance (Q4). If it is not allowed, the event is still used as the trigger, and CDKS
> takes the label from **one filtered batch call** for the event cases only. Even then, every call
> returns an IDPC: there is no call for a case without one.

**Minimum fallback.** If Progression only moves the existing `public.progression.idpc-document-received`
to Service Bus as it is (IDs: case, defendant, material, published date), the design still works: the
event is the trigger, and the missing `courtDocumentId` and material name come from one filtered batch
call for those cases only.

### 8.4 New parts in CDKS

| Part | What it does |
|---|---|
| `DocumentEventListener` | A Service Bus subscriber using Spring Cloud Azure (`spring-cloud-azure-starter-servicebus`) or `ServiceBusProcessorClient`, authenticated by **Managed Identity** (`DefaultAzureCredential`). It validates the body against the published schema, saves the row, and completes the message **only after the database commit** (peek-lock). |
| `document_availability` table (next free Flyway version; DD-43978 takes the next one first, §7.5) | `case_id`, `defendant_id`, `court_document_id`, `document_type_id`, `material_id`, `material_name`, `upload_date_time`, `source` (`EVENT` / `RECONCILIATION`), `status` (`SIGNALLED` / `DISPATCHED` / `SUPERSEDED`), `first_seen_at`, `updated_at`. **Unique on (case_id, defendant_id, material_id).** Index on `case_id`. No names, URNs or content. Through `migration-reviewer`. |
| Discovery change | For the listed cases, read the table first (local query). Create RETRIEVE for rows with new material. Create fetch tasks only in the nightly safety check, for listed cases with no row. |
| Configuration | `cdk.events.servicebus.namespace` (fully qualified name), `topic`, `subscription`. **No connection string, no SAS key.** |
| Infrastructure (outside this repo) | Topic subscription `cdks-idpc`, its SQL filter rule, and the `Azure Service Bus Data Receiver` role for the CDKS managed identity, in the platform infrastructure code. |

### 8.5 Error handling for events

| Situation | Handling |
|---|---|
| Duplicate delivery (at-least-once) | Unique key, the insert does nothing, the message is completed. |
| Older version arrives after a newer one | The latest `uploadDateTime` wins. The older row is marked `SUPERSEDED`. |
| Bad message (schema fails) | Dead-lettered at once with a reason. Only IDs are logged. Alert on DLQ depth. |
| Database down or transient error | The message is abandoned and redelivered. After the max delivery count (for example 10) it goes to the DLQ. |
| Listener down or deploying | Messages wait in the subscription, within its time-to-live (agreed with Platform). The nightly safety check covers anything older. |
| Event for a type CDKS did not ask for | Cannot happen: the subscription filter drops it inside Service Bus. The listener still ignores it if it arrives. |

### 8.6 Scope rule

Progression sends the event for every IDPC in the country, but CDKS only ingests for cases in its
configured scope (`scheduled_ingestion_request`, `discovery_scheduler_configuration`). So:

- every event is saved, because a row is small and holds IDs only;
- a RETRIEVE task is created only when the case already has CDKS documents (new version), or when the
  case is on an in-scope hearing list;
- rows for cases that never come into scope are deleted after a retention period (Q3).

### 8.7 Testing

- Unit tests for the handler: duplicate, older version, bad message, out-of-scope case.
- Integration tests drive the handler directly, with the Progression query stubbed in WireMock as today.
  The Service Bus emulator needs a connection string, which the CDKS rule does not allow in compose
  files. So the real Service Bus binding (Managed Identity, subscription filter, DLQ) is proved in the
  dev environment.

---

## 9. Common points

### 9.1 Security and data protection

- Only IDs, plus the material file label CDKS already stores, are kept in tables, messages and logs.
  No names, URNs or document content.
- The general `court-document-added` event is not used, because it has personal data.
- Progression calls stay on the existing APIM + Managed Identity chain.
- Service Bus (Part 2) is reached by **Managed Identity only**, with the least role (`Data Receiver`) on
  the CDKS subscription only.
- Progression's permission filtering is unchanged, so CDKS cannot see anything it cannot see today.
- No new REST endpoint in CDKS, so its RBAC / ACL rules do not change.

### 9.2 Monitoring

Metrics use the `cdk_` prefix agreed in DD-43185.

| Metric | Meaning |
|---|---|
| `cdk_document_batch_calls_total`, `cdk_document_batch_failures_total` | Batch calls and failures |
| `cdk_document_batch_throttled_total` | 429 responses |
| `cdk_document_fetch_run_total{outcome=handed_over\|run_failed}` | Nightly runs by outcome |
| `cdk_idpc_tasks_created_total{trigger=nightly_batch}` | RETRIEVE tasks created at hand-over |

**Alerts:** any nightly run with `outcome=RUN_FAILED` (no ingestion that night); 429s on many batches in
one run. The per-run report (§7.5) supports dashboards
(DD-43432 KQL set).

### 9.3 Rollout plan

| Step | Toggle | What happens | Move on when |
|---|---|---|---|
| 0 – Baseline | – | Measure today: CHECK tasks against placeholders saved (DD-43977) | Baseline agreed |
| 1 – Nightly batch | `cdk.ingestion.document-batch-dispatch.enabled` | Nightly uses batches + wait task. Watch 429s and run outcomes. | One release in production with no missed IDPC |
| 1a – Precondition | – | Progression `documentTypeId` change deployed in the environment (§6) | Before step 1 in that environment |
| 3 – Events *(Part 2, deferred)* | – | – | – |

**Rollback:** switch the toggle off and nightly returns to one CHECK task per case. The table is
additive, so no data change is needed. There is **no clean-up step**: the CHECK task stays for intraday.

---

## 10. Asks to other teams

| Team | Ask | Needed for |
|---|---|---|
| **Progression** | (a) Confirm the maximum supported number of `caseId` values for the system user. | Part 1 |
| | (b) `documentTypeId` filter on the batched query (DD-43977) – delivered on branch; deploy before the CDKS batch toggle is on; confirm query plan. | Part 1 |
| | (c) Court document events on Azure Service Bus (§8.3). | Part 2 |
| **APIM** | (a) Maximum URL length, which sets the batch size N. | Part 1 |
| | (b) The rate limit on the Progression API: can it take all nightly batches at once (no spacing)? | Part 1 |
| | (c) Does APIM return `Retry-After` with 429? | Part 1 |
| **Information assurance** | Retention period for `document_fetch_batch` (IDs plus the material file label); no purge in DD-43978. | Part 1 |
| **Platform** | Service Bus topic, subscription and role (§8.4). | Part 2 |

## 11. Options considered

| | A. Today: CHECK per case | B. Batch task creates RETRIEVE itself (v2) | **C. Batch tasks find, one wait task hands over (v3)** | D. Events (Part 2) |
|---|---|---|---|---|
| Progression calls for 5,000 cases | 5,000 | 100 | **100** | Zero for event cases |
| RETRIEVE only for a new IDPC | Yes | Yes | **Yes** | Yes |
| Existing stagger and priority on RETRIEVE | Yes (via CHECK) | **No** – up to 50 RETRIEVE per batch at once | **Yes**, over IDPC cases only | – |
| Run-level status | No | No | **Yes** (one table) | – |
| New tables | None | None | **One** | One |
| Recommendation | Replace for nightly | Not chosen | **Build (DD-43978)** | Target, deferred |

Also not chosen: batch 1 creating the wait task (no wait task if batch 1 fails); a shared counter (lost
updates); splitting a failed batch (changes the batch count mid-run); partial hand-over when a batch
fails (all-or-nothing chosen). See ADR-004.

## 12. Risks

| Risk | Chance | Impact | Action |
|---|---|---|---|
| APIM rate limit (429) with no spacing | Medium | Retries; possibly a failed run | 429 retried (5 × 60 s); alert on 429s; ask APIM (§10) |
| One batch fails | Low | No ingestion for the whole run that night | Next nightly run retries all cases; alert on `RUN_FAILED` |
| A batch never finishes | Low | Run fails after about 3 h 20 min | Same as above |
| Wait task fails | Low | RETRIEVE delayed one night | Placeholder saved only at hand-over, so nothing is hidden from the next run |
| Batch toggle switched on before Progression `documentTypeId` is deployed | Low | Non-IDPC documents handed over | Rollout step 1a; switch the toggle off |
| Batch tasks compete with ingestion for executor threads | Low | Slower ingestion during the run | Nightly runs at 02:00, before most ingestion |

## 13. Open questions for the forum

| ID | Question | What we found | Proposed answer | Who answers |
|---|---|---|---|---|
| Q1 | Generic court-document event with a `documentTypeId` property, or move the existing `idpc-document-received` to Service Bus as it is? | A generic event serves any type and any consumer, and matches the generic query filter. The existing event lacks `courtDocumentId` and material name. | Generic event (Section 8.3), with the existing event as the minimum fallback. | **TA forum** with **Progression** |
| Q2 | In Part 2, should a new IDPC be ingested at once for any case in a configured court, or only for cases CDKS already holds? | Ingesting for every configured court means ingesting cases that may never be listed, which adds RAG cost. | Only for cases CDKS already holds. Others wait for discovery. | **Service owner** |
| Q3 | How long should rows be kept for cases that never come into scope? | CDKS has no retention rule today. The rows hold IDs only. | Follow the HMCTS retention policy for case data; suggest 90 days for unlisted cases. | **Information assurance / DPO** |
| Q4 | Can `materialName` be in the cross-service event? | CDKS already receives and stores it from the query. | Yes, as a file label; if not, use one filtered call for event cases only (Section 8.3). | **Information assurance** |
| Q5 | How often should the safety check run once events are live? | It is the Part 1 nightly batch fetch: about 1,000 cases make about 20 calls. | Nightly. | **CDKS team**, when Part 2 is picked up |

| Q6 | Maximum number of `caseId` values per call, and can APIM take all batches at once? | Sets N; no spacing | N = 50; confirm in NFT | **Progression, APIM** |
| Q7 | Retention of `document_fetch_batch` | IDs plus the material file label | Agree a period; purge in a later ticket | **Information assurance** |

## 14. Evidence (code references)

**Progression** (`hmcts/cpp-context-progression`, commit `ceebd3c`)
- `progression-query-api/src/raml/progression-query-api.raml:342-432` – `/courtdocumentsearch`, `caseId` "comma separated" (line 368), `sectionId` (line 392).
- `progression-query-view/.../CourtDocumentQueryView.java` – `searchCourtDocuments` (lines 242–369), `commaSeparatedUuidParam2UUIDs` (219–223), paginated `withSectionId` (510).
- `progression-viewstore/.../CourtDocumentRepository.java:36-38` – `findByProsecutionCaseIds(List)`.
- `progression-viewstore/.../CourtDocumentIndexCriteriaRepository.java:75-77` – existing `sectionId` → `documentTypeId` filter (paginated search; basis for DD-43977).
- `progression-query-view/.../CourtDocumentTransform.java:40` (per-document lookup), `:62-64` (case and defendants of an IDPC).
- `progression-event-processor/.../document/CourtDocumentAddedProcessor.java:62` – `IDPC_DOCUMENT_TYPE_ID`; `public-publications-descriptor.yaml:239`.

**CDKS**
- `ProgressionClientImpl.getCourtDocumentsForAllDefendants` (today groups by defendant only).
- `ProgressionDtoMapper.mapToLatestMaterialInfo:38-42` (CDKS type check; kept in v3).
- `IdpcAvailabilityService.retrieveDocumentsScoped`, `RetrieveMaterialAndUploadJobDataService.enrich`.
- `CheckIdpcAvailabilityAllDefendantsTask` (model for the batch task), `CheckAllDocumentsIngestionStatusTask` (model for the wait task).
- `NightlyEntryTaskPlanner` (existing stagger and priority, reused at hand-over), `DiscoveryService.runNightlyDiscovery`.
- `DocumentIdResolver.SQL_FIND_EXISTING_DOC_FOR_DEFENDANT` (counts `WAITING_FOR_UPLOAD` as held – why the placeholder is saved at hand-over).
- `RetrieveMaterialAndUploadTask:187` (material download URL, unchanged).
- `application-clients.yml:31` (IDPC type ID).

**Task manager** (`cp-task-manager`, commit `ca4c60c`, module `task-manager-service`)
- `domain/executor/JobExecutor.java:100-149` (poll interval, pool size, jobs per poll).
- `domain/executor/TaskExecutor.java:180` (start-time check), `:241` (`canRetry`).
- `persistence/service/JobService.java:84-111` (priority and start-time order), `:195` (`updateNextTaskDetails`).
