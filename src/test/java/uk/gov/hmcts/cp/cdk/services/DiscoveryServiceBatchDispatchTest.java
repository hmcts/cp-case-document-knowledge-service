package uk.gov.hmcts.cp.cdk.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_COUNT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_NUMBER;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_CASE_IDS_ARRAY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_RUN_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.CPPUID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;

import uk.gov.hmcts.cp.cdk.clients.hearing.HearingClient;
import uk.gov.hmcts.cp.cdk.clients.hearing.dto.HearingCaseForDay;
import uk.gov.hmcts.cp.cdk.dashboard.LogCapture;
import uk.gov.hmcts.cp.cdk.domain.DiscoverySchedulerConfiguration;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchCase;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.jobmanager.IngestionProperties;
import uk.gov.hmcts.cp.cdk.repo.DiscoverySchedulerConfigurationRepository;
import uk.gov.hmcts.cp.cdk.repo.DocumentFetchBatchRepository;
import uk.gov.hmcts.cp.cdk.repo.ScheduledIngestionRequestRepository;
import uk.gov.hmcts.cp.cdk.scheduler.SchedulerProperties;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import ch.qos.logback.classic.spi.ILoggingEvent;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.env.Environment;

/**
 * DD-43978 – nightly discovery batch dispatch (04-test-specs §3, UT-01, UT-02).
 * Kept beside {@link DiscoveryServiceTest} so the existing (toggle-off) tests stay untouched.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DiscoveryService – nightly batch dispatch (DD-43978)")
class DiscoveryServiceBatchDispatchTest {

    private static final int NIGHTLY_DISCOVERY_DAYS = 3;
    private static final String SYSTEM_USER_ID_ENV_KEY = "CASEDOCUMENTKNOWLEDGE_SYSTEM_USER_ID";
    private static final String SYSTEM_USER_ID = "00000000-0000-0000-0000-000000000001";

    @Mock
    private JobManagerService jobManagerService;
    @Mock
    private ScheduledIngestionRequestRepository scheduledIngestionRequestRepository;
    @Mock
    private DiscoverySchedulerConfigurationRepository discoverySchedulerConfigurationRepository;
    @Mock
    private HearingDaysCalculator hearingDaysCalculator;
    @Mock
    private HearingClient hearingClient;
    @Mock
    private HearingCaseWhitelistSelector hearingCaseWhitelistSelector;
    @Mock
    private Environment environment;
    @Mock
    private DocumentFetchBatchRepository documentFetchBatchRepository;

    private final LocalDate today = LocalDate.now();
    private LogCapture logs;

    @BeforeEach
    void openLogs() {
        logs = LogCapture.forClass(DiscoveryService.class);
    }

    @AfterEach
    void closeLogs() {
        logs.close();
    }

    @Test
    @DisplayName("UT-01: 120 unique cases (one listed twice), size 50 → 3 PENDING rows, 3 batch jobs (50/50/20) at one start time, then one wait job; no CHECK")
    void batchesReplacePerCaseCheck() {
        final List<UUID> caseIds = syntheticCaseIds(120);
        // the first case is listed again on a later date → still in exactly one batch
        stubNightly(List.of(hearingCaseOn(today, caseIds), hearingCaseOn(today.plusDays(1), List.of(caseIds.get(0)))));

        service(true, 50, true).runNightlyDiscovery();

        final ArgumentCaptor<List<DocumentFetchBatch>> rowsCaptor = listCaptor();
        verify(documentFetchBatchRepository, times(1)).insertPendingBatches(rowsCaptor.capture());
        final List<DocumentFetchBatch> rows = rowsCaptor.getValue();
        assertThat(rows).extracting(DocumentFetchBatch::batchNumber).containsExactly(1, 2, 3);
        assertThat(rows).extracting(DocumentFetchBatch::batchCount).containsOnly(3);
        assertThat(rows).extracting(DocumentFetchBatch::status).containsOnly(DocumentFetchBatchStatus.PENDING);
        assertThat(rows).extracting(DocumentFetchBatch::runId).doesNotContainNull().containsOnly(rows.get(0).runId());
        assertThat(rows).extracting(DocumentFetchBatch::casesInBatch).containsExactly(50, 50, 20);
        assertThat(rows.stream().flatMap(r -> r.cases().stream()).map(DocumentFetchBatchCase::caseId))
                .containsExactlyInAnyOrderElementsOf(caseIds);

        final ArgumentCaptor<JsonObject> batchJobs = ArgumentCaptor.forClass(JsonObject.class);
        final ArgumentCaptor<ZonedDateTime> batchStarts = ArgumentCaptor.forClass(ZonedDateTime.class);
        verify(jobManagerService, times(3)).dispatchFetchDocumentsBatch(batchJobs.capture(), batchStarts.capture(), anyInt());
        assertThat(batchJobs.getAllValues()).extracting(j -> j.getJsonArray(CTX_CASE_IDS_ARRAY).size())
                .containsExactly(50, 50, 20);
        assertThat(batchJobs.getAllValues()).allSatisfy(j -> assertThat(j.keySet())
                .containsExactlyInAnyOrder(REQUEST_ID, CPPUID, CTX_RUN_ID, CTX_BATCH_NUMBER, CTX_BATCH_COUNT, CTX_CASE_IDS_ARRAY));
        assertThat(batchStarts.getAllValues()).containsOnly(batchStarts.getAllValues().get(0));

        final ArgumentCaptor<JsonObject> waitJob = ArgumentCaptor.forClass(JsonObject.class);
        verify(jobManagerService).dispatchAwaitDocumentFetchBatches(waitJob.capture(), any(), anyInt());
        assertThat(waitJob.getValue().getInt(CTX_BATCH_COUNT)).isEqualTo(3);
        assertThat(waitJob.getValue().getString(CTX_RUN_ID)).isEqualTo(rows.get(0).runId().toString());

        final InOrder order = inOrder(documentFetchBatchRepository, jobManagerService);
        order.verify(documentFetchBatchRepository).insertPendingBatches(any());
        order.verify(jobManagerService, times(3)).dispatchFetchDocumentsBatch(any(), any(), anyInt());
        order.verify(jobManagerService).dispatchAwaitDocumentFetchBatches(any(), any(), anyInt());
        verify(jobManagerService, never())
                .dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(any(), any(ZonedDateTime.class), anyInt());
        final List<String> lines = logs.events().stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("batchesCreated=")).toList();
        assertThat(lines).singleElement().asString()
                .contains("casesListed=121", "casesAfterDedup=120", "batchSize=50", "batchesCreated=3");
    }

    @Test
    @DisplayName("M3: wait job dispatch fails → one ERROR 'run failed, no retrieval tasks created' with runId; discovery does not throw")
    void awaitDispatchFailureLogsRunFailed() {
        stubNightly(List.of(hearingCaseOn(today, syntheticCaseIds(3))));
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic")).when(jobManagerService)
                .dispatchAwaitDocumentFetchBatches(any(), any(), anyInt());

        service(true, 50, true).runNightlyDiscovery();

        final ArgumentCaptor<List<DocumentFetchBatch>> rowsCaptor = listCaptor();
        verify(documentFetchBatchRepository).insertPendingBatches(rowsCaptor.capture());
        assertThat(logs.events().stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList())
                .singleElement().asString()
                .contains("no retrieval tasks created", "runId=" + rowsCaptor.getValue().get(0).runId(),
                        "reason=AWAIT_DISPATCH_FAILED", "outcome=RUN_FAILED");
    }

    @Test
    @DisplayName("UT-02: zero matched cases → nothing created; discovery line shows casesListed=0, batchesCreated=0")
    void zeroCasesCreatesNothing() {
        stubNightly(List.of());

        service(true, 50, true).runNightlyDiscovery();

        verify(documentFetchBatchRepository, never()).insertPendingBatches(any());
        verify(jobManagerService, never()).dispatchFetchDocumentsBatch(any(), any(), anyInt());
        verify(jobManagerService, never()).dispatchAwaitDocumentFetchBatches(any(), any(), anyInt());
        final List<String> lines = logs.events().stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("batchesCreated=")).toList();
        assertThat(lines).singleElement().asString().contains("casesListed=0", "batchesCreated=0");
    }

    // ----- helpers -----

    private DiscoveryService service(final boolean batchDispatch, final int size, final boolean hearingForCases) {
        final SchedulerProperties schedulerProperties = schedulerProperties();
        final IngestionProperties ingestionProperties = new IngestionProperties();
        ingestionProperties.getDocumentBatchDispatch().setEnabled(batchDispatch);
        ingestionProperties.getDocumentBatch().setSize(size);
        return new DiscoveryService(
                jobManagerService, scheduledIngestionRequestRepository, discoverySchedulerConfigurationRepository,
                hearingDaysCalculator, hearingClient, hearingCaseWhitelistSelector,
                new NightlyEntryTaskPlanner(schedulerProperties), schedulerProperties, environment, hearingForCases,
                ingestionProperties, documentFetchBatchRepository);
    }

    private static SchedulerProperties schedulerProperties() {
        final SchedulerProperties props = new SchedulerProperties();
        props.getNightlyDiscovery().setDaysAhead(NIGHTLY_DISCOVERY_DAYS);
        return props;
    }

    private void stubNightly(final List<HearingCaseForDay> matched) {
        when(hearingDaysCalculator.calculate(today, NIGHTLY_DISCOVERY_DAYS)).thenReturn(List.of(today));
        when(discoverySchedulerConfigurationRepository.findLatestActiveConfigurations())
                .thenReturn(List.of(mock(DiscoverySchedulerConfiguration.class)));
        when(environment.getProperty(SYSTEM_USER_ID_ENV_KEY)).thenReturn(SYSTEM_USER_ID);
        when(hearingClient.getHearingCasesForDay(any(), any())).thenReturn(matched);
        when(hearingCaseWhitelistSelector.findMatchingCases(any(), any())).thenReturn(matched);
    }

    private static HearingCaseForDay hearingCaseOn(final LocalDate date, final List<UUID> caseIds) {
        return new HearingCaseForDay(uuid("court"), uuid("room"), date, uuid("hearing-" + date), List.copyOf(caseIds));
    }

    private static List<UUID> syntheticCaseIds(final int count) {
        return IntStream.range(0, count).mapToObj(i -> uuid("dd43978-case-" + i)).toList();
    }

    private static UUID uuid(final String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<DocumentFetchBatch>> listCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(List.class);
    }
}
