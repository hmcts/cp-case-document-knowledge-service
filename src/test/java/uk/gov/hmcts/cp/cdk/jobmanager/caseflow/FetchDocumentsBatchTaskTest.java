package uk.gov.hmcts.cp.cdk.jobmanager.caseflow;

import static jakarta.json.Json.createArrayBuilder;
import static jakarta.json.Json.createObjectBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.FETCH_DOCUMENTS_BATCH;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_COUNT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_NUMBER;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_CASE_IDS_ARRAY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_RUN_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.CPPUID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;

import uk.gov.hmcts.cp.cdk.clients.progression.ProgressionClient;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;
import uk.gov.hmcts.cp.cdk.dashboard.LogCapture;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchCase;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchFailureReason;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;
import uk.gov.hmcts.cp.cdk.jobmanager.JobManagerRetryProperties;
import uk.gov.hmcts.cp.cdk.repo.DocumentFetchBatchRepository;
import uk.gov.hmcts.cp.cdk.services.IdpcAvailabilityService;
import uk.gov.hmcts.cp.cdk.util.MaterialNameValidator;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionStatus;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * DD-43978 {@code FETCH_DOCUMENTS_BATCH} (04-test-specs §3, UT-05 … UT-09).
 * Synthetic IDs only.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FetchDocumentsBatchTask (DD-43978)")
class FetchDocumentsBatchTaskTest {

    private static final String CPPUID_VALUE = "00000000-0000-0000-0000-000000000001";
    private static final String REQUEST_ID_VALUE = "00000000-0000-0000-0000-0000000000ee";
    private static final int BATCH_NUMBER = 2;
    private static final int BATCH_COUNT = 3;

    private static final UUID RUN_ID = uuid("run");
    private static final UUID CASE_A = uuid("case-a");
    private static final UUID CASE_B = uuid("case-b");
    private static final UUID CASE_C = uuid("case-c");
    private static final LocalDate HEARING_A = LocalDate.of(2026, 12, 4);
    private static final LocalDate HEARING_B = LocalDate.of(2026, 12, 5);
    private static final LocalDate HEARING_C = LocalDate.of(2026, 12, 6);

    @Mock
    private ProgressionClient progressionClient;
    @Mock
    private IdpcAvailabilityService idpcAvailabilityService;
    @Mock
    private DocumentFetchBatchRepository documentFetchBatchRepository;

    private final JobManagerRetryProperties retryProperties = new JobManagerRetryProperties();
    private FetchDocumentsBatchTask task;
    private LogCapture logs;

    @BeforeEach
    void setUp() {
        final JobManagerRetryProperties.RetryConfig fetch = new JobManagerRetryProperties.RetryConfig();
        fetch.setMaxAttempts(5);
        fetch.setDelaySeconds(60);
        retryProperties.setFetchDocumentsBatch(fetch);
        task = new FetchDocumentsBatchTask(progressionClient, idpcAvailabilityService, documentFetchBatchRepository,
                retryProperties);

        // the row supplies the hearing date per case; nothing is held unless a test says so
        lenient().when(documentFetchBatchRepository.findBatch(RUN_ID, BATCH_NUMBER)).thenReturn(Optional.of(pendingRow()));
        lenient().when(idpcAvailabilityService.findNewIdpcDocuments(any(), anyList()))
                .thenAnswer(inv -> inv.getArgument(1));
        lenient().when(documentFetchBatchRepository.markCompleted(eq(RUN_ID), eq(BATCH_NUMBER), anyList(), anyInt()))
                .thenReturn(true);
        lenient().when(documentFetchBatchRepository.markFailed(eq(RUN_ID), eq(BATCH_NUMBER), any())).thenReturn(true);

        logs = LogCapture.forClass(FetchDocumentsBatchTask.class);
    }

    @AfterEach
    void tearDown() {
        logs.close();
    }

    @Test
    @DisplayName("UT-05: one call; row COMPLETED with A only (B/C no IDPC, out-of-batch case dropped); batch log line; no RETRIEVE")
    void successRecordsSummaryOnly() {
        final UUID outsider = uuid("case-outside-batch");
        final LatestMaterialInfo idpcA = material(CASE_A, "def-a1", "mat-a1", "SYNTHETIC-NAME.pdf");
        when(progressionClient.getCourtDocumentsForCases(List.of(CASE_A, CASE_B, CASE_C), CPPUID_VALUE))
                .thenReturn(List.of(idpcA, material(outsider, "def-x1", "mat-x1", "IDPC.pdf")));

        final ExecutionInfo result = task.execute(executionInfo(5));

        verify(progressionClient, times(1)).getCourtDocumentsForCases(anyList(), any());
        assertThat(capturedCompleted(1)).singleElement().isEqualTo(new IdpcDocumentSummary(
                CASE_A.toString(), idpcA.defendantId(), idpcA.courtDocumentId(), idpcA.materialId(),
                MaterialNameValidator.truncateMaterialName(idpcA.materialName()), idpcA.uploadDateTime(), HEARING_A));
        verify(idpcAvailabilityService, never()).findNewIdpcDocuments(eq(outsider), anyList());
        verify(documentFetchBatchRepository, never()).markFailed(any(), anyInt(), any());
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
        assertThat(batchLine()).contains(
                "requestId=" + REQUEST_ID_VALUE, "runId=" + RUN_ID, "batchNumber=" + BATCH_NUMBER,
                "batchCount=" + BATCH_COUNT, "casesInBatch=3", "casesWithIdpc=1", "status=COMPLETED",
                "droppedOutOfBatch=1")
                .doesNotContain("SYNTHETIC-NAME");
    }

    static Stream<RuntimeException> retryableErrors() {
        return Stream.of(
                new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE),
                new ResourceAccessException("read timed out"),
                new HttpClientErrorException(HttpStatus.TOO_MANY_REQUESTS),
                new DataAccessResourceFailureException("db unavailable"));
    }

    @ParameterizedTest(name = "UT-06: {0} with retries left → INPROGRESS + retry, row stays PENDING")
    @MethodSource("retryableErrors")
    void retryableWithRetriesLeft(final RuntimeException error) {
        when(progressionClient.getCourtDocumentsForCases(anyList(), any())).thenThrow(error);

        final ExecutionInfo result = task.execute(executionInfo(3));

        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.INPROGRESS);
        assertThat(result.isShouldRetry()).isTrue();
        verify(documentFetchBatchRepository, never()).markFailed(any(), anyInt(), any());
        verify(documentFetchBatchRepository, never()).markCompleted(any(), anyInt(), anyList(), anyInt());
        if (error instanceof HttpClientErrorException clientError && clientError.getStatusCode().value() == 429) {
            assertThat(logs.events()).filteredOn(e -> e.getFormattedMessage().contains("status=THROTTLED"))
                    .singleElement().extracting(ILoggingEvent::getLevel).isEqualTo(Level.WARN);
        }
    }

    @Test
    @DisplayName("UT-07: retryable error on the last attempt (1 remaining: the task manager never runs a job at 0) → FAILED RETRIES_EXHAUSTED, no retry, ERROR lists case IDs")
    void lastAttemptFails() {
        when(progressionClient.getCourtDocumentsForCases(anyList(), any()))
                .thenThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY));

        final ExecutionInfo result = task.execute(executionInfo(1));

        verify(documentFetchBatchRepository).markFailed(RUN_ID, BATCH_NUMBER, DocumentFetchFailureReason.RETRIES_EXHAUSTED);
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
        assertThat(errorLines()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .contains("runId=" + RUN_ID, "batchNumber=" + BATCH_NUMBER, "RETRIES_EXHAUSTED",
                        CASE_A.toString(), CASE_B.toString(), CASE_C.toString()));
    }

    @Test
    @DisplayName("UT-08: other 4xx → FAILED CLIENT_ERROR_4XX at once, no retry")
    void clientErrorFailsImmediately() {
        when(progressionClient.getCourtDocumentsForCases(anyList(), any()))
                .thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));

        final ExecutionInfo result = task.execute(executionInfo(5));

        verify(documentFetchBatchRepository).markFailed(RUN_ID, BATCH_NUMBER, DocumentFetchFailureReason.CLIENT_ERROR_4XX);
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
    }

    @Test
    @DisplayName("UT-09: row already final (conditional update hits 0 rows) → task completes, no error")
    void rowAlreadyFinal() {
        when(progressionClient.getCourtDocumentsForCases(anyList(), any())).thenReturn(List.of());
        when(documentFetchBatchRepository.markCompleted(eq(RUN_ID), eq(BATCH_NUMBER), anyList(), anyInt()))
                .thenReturn(false);

        final ExecutionInfo result = task.execute(executionInfo(5));

        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
        assertThat(errorLines()).isEmpty();
    }

    // ----- helpers -----

    private List<IdpcDocumentSummary> capturedCompleted(final int expectedCasesWithIdpc) {
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<IdpcDocumentSummary>> docs = ArgumentCaptor.forClass(List.class);
        verify(documentFetchBatchRepository).markCompleted(eq(RUN_ID), eq(BATCH_NUMBER), docs.capture(),
                eq(expectedCasesWithIdpc));
        return docs.getValue();
    }

    private List<ILoggingEvent> errorLines() {
        return logs.events().stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }

    private String batchLine() {
        final List<String> lines = logs.events().stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("casesInBatch=") && m.contains("status=")).toList();
        assertThat(lines).as("batch outcome log lines: %s",
                logs.events().stream().map(ILoggingEvent::getFormattedMessage).toList()).hasSize(1);
        return lines.get(0);
    }

    private static ExecutionInfo executionInfo(final int retryAttemptsRemaining) {
        final JsonArrayBuilder caseIds = createArrayBuilder()
                .add(CASE_A.toString()).add(CASE_B.toString()).add(CASE_C.toString());
        final JsonObject jobData = createObjectBuilder()
                .add(REQUEST_ID, REQUEST_ID_VALUE)
                .add(CPPUID, CPPUID_VALUE)
                .add(CTX_RUN_ID, RUN_ID.toString())
                .add(CTX_BATCH_NUMBER, BATCH_NUMBER)
                .add(CTX_BATCH_COUNT, BATCH_COUNT)
                .add(CTX_CASE_IDS_ARRAY, caseIds)
                .build();
        return ExecutionInfo.executionInfo()
                .withJobData(jobData)
                .withAssignedTaskName(FETCH_DOCUMENTS_BATCH)
                .withAssignedTaskStartTime(ZonedDateTime.now())
                .withExecutionStatus(ExecutionStatus.INPROGRESS)
                .withRetryAttemptsRemaining(retryAttemptsRemaining)
                .build();
    }

    private static DocumentFetchBatch pendingRow() {
        return new DocumentFetchBatch(RUN_ID, BATCH_NUMBER, BATCH_COUNT, OffsetDateTime.now(ZoneOffset.UTC),
                REQUEST_ID_VALUE, DocumentFetchBatchStatus.PENDING,
                List.of(new DocumentFetchBatchCase(CASE_A, HEARING_A),
                        new DocumentFetchBatchCase(CASE_B, HEARING_B),
                        new DocumentFetchBatchCase(CASE_C, HEARING_C)),
                0, Collections.emptyList(), null);
    }

    private static LatestMaterialInfo material(final UUID caseId, final String defendantSeed, final String materialSeed,
                                               final String materialName) {
        return new LatestMaterialInfo(List.of(caseId.toString()), "idpc-type", "IDPC",
                uuid(materialSeed).toString(), materialName, ZonedDateTime.now(ZoneOffset.UTC),
                uuid("court-doc-" + materialSeed).toString(), uuid(defendantSeed).toString());
    }

    private static UUID uuid(final String seed) {
        return UUID.nameUUIDFromBytes(("dd43978-" + seed).getBytes(StandardCharsets.UTF_8));
    }
}
