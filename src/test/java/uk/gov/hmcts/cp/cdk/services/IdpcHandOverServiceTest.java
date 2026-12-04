package uk.gov.hmcts.cp.cdk.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_DEFENDANT_ID_KEY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_DOC_ID_KEY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_LATEST_DEFENDANT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_MATERIAL_ID_KEY;

import uk.gov.hmcts.cp.cdk.clients.progression.ProgressionClient;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;
import uk.gov.hmcts.cp.cdk.domain.CaseDocument;
import uk.gov.hmcts.cp.cdk.domain.DocumentIngestionPhase;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;
import uk.gov.hmcts.cp.cdk.jobmanager.support.JobPriority;
import uk.gov.hmcts.cp.cdk.repo.CaseDocumentRepository;
import uk.gov.hmcts.cp.cdk.repo.DocumentIdResolver;
import uk.gov.hmcts.cp.cdk.services.NightlyEntryTaskPlanner.CaseDispatch;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import jakarta.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * DD-43978 hand-over (04-test-specs §3, UT-16 … UT-18).
 * Synthetic IDs only.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("IdpcHandOverService (DD-43978)")
class IdpcHandOverServiceTest {

    private static final String CPPUID_VALUE = "00000000-0000-0000-0000-000000000001";
    private static final String REQUEST_ID_VALUE = "00000000-0000-0000-0000-0000000000ee";

    @Mock
    private DocumentIdResolver documentIdResolver;
    @Mock
    private CaseDocumentRepository caseDocumentRepository;
    @Mock
    private NightlyEntryTaskPlanner mockPlanner;
    @Mock
    private JobManagerService jobManagerService;

    private final RetrieveMaterialAndUploadJobDataService retrievalJobDataService = new RetrieveMaterialAndUploadJobDataService();
    private final LocalDate today = LocalDate.now();

    @BeforeEach
    void nothingHeldByDefault() {
        org.mockito.Mockito.lenient().when(documentIdResolver.resolveExistingDocIdForDefendant(any(), any(), any()))
                .thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("UT-16: per IDPC item a WAITING_FOR_UPLOAD placeholder + RETRIEVE (enrich job data); planner sees only IDPC cases; start/priority from it")
    void placeholdersAndRetrieveForIdpcCasesOnly() {
        final IdpcDocumentSummary near = summary(uuid("case-near"), "def-1", "mat-1", today, ZonedDateTime.now(ZoneOffset.UTC));
        final IdpcDocumentSummary far = summary(uuid("case-far"), "def-2", "mat-2", today.plusDays(2), ZonedDateTime.now(ZoneOffset.UTC));
        final ZonedDateTime plannedStart = ZonedDateTime.now().plusMinutes(7);
        when(mockPlanner.planForCases(any(LocalDate.class), anyMap())).thenAnswer(inv -> {
            final Map<UUID, LocalDate> byCase = inv.getArgument(1);
            return byCase.keySet().stream().map(id -> new CaseDispatch(id, plannedStart, 4)).toList();
        });

        final int created = service(mockPlanner).handOver(REQUEST_ID_VALUE, CPPUID_VALUE, List.of(near, far));

        @SuppressWarnings("unchecked")
        final ArgumentCaptor<Map<UUID, LocalDate>> byCase = ArgumentCaptor.forClass(Map.class);
        verify(mockPlanner).planForCases(eq(today), byCase.capture());
        assertThat(byCase.getValue()).containsOnly(
                Map.entry(uuid("case-near"), today), Map.entry(uuid("case-far"), today.plusDays(2)));

        final ArgumentCaptor<CaseDocument> saved = ArgumentCaptor.forClass(CaseDocument.class);
        verify(caseDocumentRepository, times(2)).saveAndFlush(saved.capture());
        final CaseDocument entity = saved.getAllValues().stream()
                .filter(e -> e.getMaterialId().equals(UUID.fromString(near.materialId()))).findFirst().orElseThrow();
        assertThat(entity.getDocId()).isNotNull();
        assertThat(entity.getCaseId()).isEqualTo(UUID.fromString(near.caseId()));
        assertThat(entity.getDefendantId()).isEqualTo(UUID.fromString(near.defendantId()));
        assertThat(entity.getCourtdocId()).isEqualTo(UUID.fromString(near.courtDocumentId()));
        assertThat(entity.getDocName()).isEqualTo(IdpcAvailabilityService.IDPC);
        assertThat(entity.getBlobUri()).isEqualTo(IdpcAvailabilityService.DEFAULT_BLOB_URI);
        assertThat(entity.getIngestionPhase()).isEqualTo(DocumentIngestionPhase.WAITING_FOR_UPLOAD);

        final ArgumentCaptor<JsonObject> jobs = ArgumentCaptor.forClass(JsonObject.class);
        final ArgumentCaptor<ZonedDateTime> starts = ArgumentCaptor.forClass(ZonedDateTime.class);
        final ArgumentCaptor<Integer> priorities = ArgumentCaptor.forClass(Integer.class);
        verify(jobManagerService, times(2)).dispatchRetrieveMaterialAndUpload(jobs.capture(), starts.capture(), priorities.capture());
        assertThat(starts.getAllValues()).containsOnly(plannedStart);
        assertThat(priorities.getAllValues()).containsOnly(4);
        final JsonObject nearJob = jobs.getAllValues().stream()
                .filter(j -> j.getString(CTX_MATERIAL_ID_KEY).equals(near.materialId())).findFirst().orElseThrow();
        assertThat(nearJob.getString(CTX_DOC_ID_KEY)).isEqualTo(entity.getDocId().toString());
        assertThat(nearJob).isEqualTo(retrievalJobDataService.enrich(CPPUID_VALUE, REQUEST_ID_VALUE, uuid("case-near"),
                List.of(new NewIdpcDocument(entity.getDocId().toString(), near.materialId(), near.materialName(),
                        near.defendantId(), near.courtDocumentId(), true))).get(0));
        assertThat(created).isEqualTo(2);
    }

    static Stream<Arguments> latestDefendantCases() {
        final ZonedDateTime t0 = ZonedDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.UTC);
        return Stream.of(
                Arguments.of("single defendant", List.of(t0)),
                Arguments.of("second newest", List.of(t0, t0.plusHours(1))),
                Arguments.of("first newest", List.of(t0.plusHours(2), t0, t0.plusHours(1))),
                Arguments.of("null time ignored", java.util.Arrays.asList(null, t0)),
                Arguments.of("all null → none latest", java.util.Arrays.asList(null, null)));
    }

    @ParameterizedTest(name = "UT-17: {0} → latest-defendant flag matches IdpcAvailabilityService.retrieveDocuments")
    @MethodSource("latestDefendantCases")
    void latestDefendantMatchesToday(final String label, final List<ZonedDateTime> uploadTimes) {
        final UUID caseId = uuid("case-latest");
        final List<IdpcDocumentSummary> docs = IntStream.range(0, uploadTimes.size())
                .mapToObj(i -> summary(caseId, "def-" + i, "mat-" + i, today, uploadTimes.get(i))).toList();
        stubPlannerImmediate();

        // today's behaviour, same input, via the real CHECK-path service
        final ProgressionClient progressionClient = org.mockito.Mockito.mock(ProgressionClient.class);
        when(progressionClient.getCourtDocumentsForAllDefendants(caseId, CPPUID_VALUE)).thenReturn(docs.stream()
                .map(d -> new LatestMaterialInfo(List.of(d.caseId()), "idpc-type", "IDPC", d.materialId(),
                        d.materialName(), d.uploadDateTime(), d.courtDocumentId(), d.defendantId()))
                .toList());
        final Map<String, Boolean> expected = new IdpcAvailabilityService(progressionClient, documentIdResolver,
                org.mockito.Mockito.mock(CaseDocumentRepository.class))
                .retrieveDocuments(caseId, CPPUID_VALUE).stream()
                .collect(Collectors.toMap(NewIdpcDocument::defendantId, NewIdpcDocument::latestDefendant));

        service(mockPlanner).handOver(REQUEST_ID_VALUE, CPPUID_VALUE, docs);

        final Map<String, Boolean> actual = new HashMap<>();
        capturedRetrieveJobs(docs.size()).forEach(j ->
                actual.put(j.getString(CTX_DEFENDANT_ID_KEY), j.getBoolean(CTX_LATEST_DEFENDANT)));
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    @DisplayName("UT-18: item already held at re-check → skipped; rest handed over once")
    void alreadyHeldSkipped() {
        final UUID caseId = uuid("case-rerun");
        final IdpcDocumentSummary alreadyDone = summary(caseId, "def-done", "mat-done", today, ZonedDateTime.now(ZoneOffset.UTC));
        final IdpcDocumentSummary remaining = summary(caseId, "def-rest", "mat-rest", today, ZonedDateTime.now(ZoneOffset.UTC));
        when(documentIdResolver.resolveExistingDocIdForDefendant(caseId, UUID.fromString(alreadyDone.materialId()),
                UUID.fromString(alreadyDone.defendantId()))).thenReturn(Optional.of(uuid("existing-doc")));
        stubPlannerImmediate();

        final int created = service(mockPlanner).handOver(REQUEST_ID_VALUE, CPPUID_VALUE, List.of(alreadyDone, remaining));

        final ArgumentCaptor<CaseDocument> saved = ArgumentCaptor.forClass(CaseDocument.class);
        verify(caseDocumentRepository, times(1)).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getMaterialId()).isEqualTo(UUID.fromString(remaining.materialId()));
        assertThat(capturedRetrieveJobs(1)).extracting(j -> j.getString(CTX_MATERIAL_ID_KEY))
                .containsExactly(remaining.materialId());
        assertThat(created).isEqualTo(1);
    }

    // ----- helpers -----

    private IdpcHandOverService service(final NightlyEntryTaskPlanner planner) {
        return new IdpcHandOverService(documentIdResolver, caseDocumentRepository, planner, retrievalJobDataService,
                jobManagerService);
    }

    private void stubPlannerImmediate() {
        when(mockPlanner.planForCases(any(LocalDate.class), anyMap())).thenAnswer(inv -> {
            final Map<UUID, LocalDate> byCase = inv.getArgument(1);
            return byCase.keySet().stream()
                    .map(id -> new CaseDispatch(id, ZonedDateTime.now(), JobPriority.DEFAULT)).toList();
        });
    }

    private List<JsonObject> capturedRetrieveJobs(final int expected) {
        final ArgumentCaptor<JsonObject> jobs = ArgumentCaptor.forClass(JsonObject.class);
        verify(jobManagerService, times(expected)).dispatchRetrieveMaterialAndUpload(jobs.capture(), any(), anyInt());
        return jobs.getAllValues();
    }

    private static IdpcDocumentSummary summary(final UUID caseId, final String defendantSeed, final String materialSeed,
                                               final LocalDate hearingDate, final ZonedDateTime uploaded) {
        return new IdpcDocumentSummary(caseId.toString(), uuid(defendantSeed).toString(),
                uuid("court-doc-" + materialSeed).toString(), uuid(materialSeed).toString(), "IDPC",
                uploaded, hearingDate);
    }

    private static UUID uuid(final String seed) {
        return UUID.nameUUIDFromBytes(("dd43978-" + seed).getBytes(StandardCharsets.UTF_8));
    }
}
