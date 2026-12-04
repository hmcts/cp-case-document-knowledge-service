package uk.gov.hmcts.cp.cdk.jobmanager.caseflow;

import static jakarta.json.Json.createObjectBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus.COMPLETED;
import static uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus.FAILED;
import static uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus.PENDING;
import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.AWAIT_DOCUMENT_FETCH_BATCHES;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_COUNT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_RUN_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.CPPUID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;

import uk.gov.hmcts.cp.cdk.dashboard.LogCapture;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchCase;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchFailureReason;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;
import uk.gov.hmcts.cp.cdk.jobmanager.JobManagerRetryProperties;
import uk.gov.hmcts.cp.cdk.repo.DocumentFetchBatchRepository;
import uk.gov.hmcts.cp.cdk.services.IdpcHandOverService;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionStatus;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * DD-43978 {@code AWAIT_DOCUMENT_FETCH_BATCHES} (04-test-specs §3, UT-10 … UT-13).
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AwaitDocumentFetchBatchesTask (DD-43978)")
class AwaitDocumentFetchBatchesTaskTest {

    private static final String CPPUID_VALUE = "00000000-0000-0000-0000-000000000001";
    private static final String REQUEST_ID_VALUE = "00000000-0000-0000-0000-0000000000ee";
    private static final UUID RUN_ID = uuid("run");
    private static final int BATCH_COUNT = 3;
    private static final String RUN_FAILED_TEXT = "no retrieval tasks created";

    @Mock
    private DocumentFetchBatchRepository documentFetchBatchRepository;
    @Mock
    private IdpcHandOverService idpcHandOverService;

    private final JobManagerRetryProperties retryProperties = new JobManagerRetryProperties();
    private AwaitDocumentFetchBatchesTask task;
    private LogCapture logs;

    @BeforeEach
    void setUp() {
        final JobManagerRetryProperties.RetryConfig await = new JobManagerRetryProperties.RetryConfig();
        await.setMaxAttempts(400);
        await.setDelaySeconds(30);
        retryProperties.setFetchBatchesAwait(await);
        task = new AwaitDocumentFetchBatchesTask(documentFetchBatchRepository, idpcHandOverService, retryProperties);
        logs = LogCapture.forClass(AwaitDocumentFetchBatchesTask.class);
    }

    @AfterEach
    void tearDown() {
        logs.close();
    }

    @Test
    @DisplayName("UT-10: a batch still PENDING, none FAILED, retries left → INPROGRESS + retry; no hand-over, no ERROR")
    void pendingWaits() {
        stubRows(row(1, COMPLETED, 1), row(2, PENDING, 0), row(3, COMPLETED, 0));

        final ExecutionInfo result = task.execute(executionInfo(200));

        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.INPROGRESS);
        assertThat(result.isShouldRetry()).isTrue();
        verifyNoInteractions(idpcHandOverService);
        assertThat(errorLines()).isEmpty();
    }

    @Test
    @DisplayName("UT-11: all batchCount rows COMPLETED → hand-over once with the union of idpc_documents; end line outcome=HANDED_OVER")
    void allCompletedHandsOver() {
        final DocumentFetchBatch b1 = row(1, COMPLETED, 2);
        final DocumentFetchBatch b2 = row(2, COMPLETED, 0);
        final DocumentFetchBatch b3 = row(3, COMPLETED, 1);
        stubRows(b1, b2, b3);
        when(idpcHandOverService.handOver(eq(REQUEST_ID_VALUE), eq(CPPUID_VALUE), anyList())).thenReturn(3);

        final ExecutionInfo result = task.execute(executionInfo(200));

        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<IdpcDocumentSummary>> docs = ArgumentCaptor.forClass(List.class);
        verify(idpcHandOverService, times(1)).handOver(eq(REQUEST_ID_VALUE), eq(CPPUID_VALUE), docs.capture());
        final List<IdpcDocumentSummary> union = new ArrayList<>(b1.idpcDocuments());
        union.addAll(b3.idpcDocuments());
        assertThat(docs.getValue()).containsExactlyInAnyOrderElementsOf(union);
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
        assertThat(endLine()).contains("runId=" + RUN_ID, "batchCount=3", "batchesCompleted=3", "batchesFailed=0",
                "batchesPending=0", "retrievalTasksCreated=3", "outcome=HANDED_OVER");
    }

    @Test
    @DisplayName("UT-12: any row FAILED → no hand-over, no retry; one ERROR line with run, batches, reasons, 'no retrieval tasks created'")
    void anyFailedFailsRun() {
        final DocumentFetchBatch completed = row(1, COMPLETED, 1);
        stubRows(completed, failedRow(2, DocumentFetchFailureReason.RETRIES_EXHAUSTED), row(3, PENDING, 0));

        final ExecutionInfo result = task.execute(executionInfo(200));

        verifyNoInteractions(idpcHandOverService);
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
        assertThat(errorLines()).singleElement().satisfies(e -> {
            final String message = e.getFormattedMessage();
            assertThat(message).contains("runId=" + RUN_ID, "batchCount=" + BATCH_COUNT, RUN_FAILED_TEXT);
            assertThat(message).containsPattern("2\\D*RETRIES_EXHAUSTED");
            final IdpcDocumentSummary doc = completed.idpcDocuments().get(0);
            assertThat(message).doesNotContain(doc.caseId(), doc.materialId(), doc.materialName());
        });
        assertThat(endLine()).contains("outcome=RUN_FAILED");
    }

    @Test
    @DisplayName("UT-13: last attempt (1 remaining) with a row PENDING → run fails; ERROR lists pending batches; rows untouched")
    void retriesExhaustedWithPending() {
        stubRows(row(1, COMPLETED, 1), row(2, PENDING, 0), row(3, PENDING, 0));

        final ExecutionInfo result = task.execute(executionInfo(1));

        verifyNoInteractions(idpcHandOverService);
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(result.isShouldRetry()).isFalse();
        assertThat(errorLines()).singleElement().satisfies(e ->
                assertThat(e.getFormattedMessage()).contains(RUN_FAILED_TEXT).containsPattern("2.*3"));
        verify(documentFetchBatchRepository, never()).markFailed(any(), anyInt(), any());
        verify(documentFetchBatchRepository, never()).markCompleted(any(), anyInt(), anyList(), anyInt());
    }

    @Test
    @DisplayName("M1: hand-over throws (its transaction rolled back) → retried while attempts remain; on the last attempt the run fails with one ERROR")
    void handOverFailureRetriesThenFailsRun() {
        stubRows(row(1, COMPLETED, 1), row(2, COMPLETED, 0), row(3, COMPLETED, 0));
        when(idpcHandOverService.handOver(any(), any(), anyList())).thenThrow(new IllegalStateException("synthetic"));

        final ExecutionInfo retried = task.execute(executionInfo(200));
        assertThat(retried.getExecutionStatus()).isEqualTo(ExecutionStatus.INPROGRESS);
        assertThat(retried.isShouldRetry()).isTrue();
        assertThat(errorLines()).isEmpty();

        final ExecutionInfo last = task.execute(executionInfo(1));
        assertThat(last.getExecutionStatus()).isEqualTo(ExecutionStatus.COMPLETED);
        assertThat(last.isShouldRetry()).isFalse();
        assertThat(errorLines()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .contains(RUN_FAILED_TEXT, "runId=" + RUN_ID, "handOverError=IllegalStateException", "outcome=RUN_FAILED"));
    }

    // ----- helpers -----

    private void stubRows(final DocumentFetchBatch... rows) {
        when(documentFetchBatchRepository.findByRunId(RUN_ID)).thenReturn(List.of(rows));
    }

    private List<ILoggingEvent> errorLines() {
        return logs.events().stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }

    private String endLine() {
        final List<String> lines = logs.events().stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("outcome=")).toList();
        assertThat(lines).as("end log lines: %s",
                logs.events().stream().map(ILoggingEvent::getFormattedMessage).toList()).hasSize(1);
        return lines.get(0);
    }

    private static ExecutionInfo executionInfo(final int retryAttemptsRemaining) {
        return ExecutionInfo.executionInfo()
                .withJobData(createObjectBuilder()
                        .add(REQUEST_ID, REQUEST_ID_VALUE)
                        .add(CPPUID, CPPUID_VALUE)
                        .add(CTX_RUN_ID, RUN_ID.toString())
                        .add(CTX_BATCH_COUNT, BATCH_COUNT)
                        .build())
                .withAssignedTaskName(AWAIT_DOCUMENT_FETCH_BATCHES)
                .withAssignedTaskStartTime(ZonedDateTime.now())
                .withExecutionStatus(ExecutionStatus.INPROGRESS)
                .withRetryAttemptsRemaining(retryAttemptsRemaining)
                .build();
    }

    private static DocumentFetchBatch row(final int batchNumber, final DocumentFetchBatchStatus status,
                                          final int casesWithIdpc) {
        final List<DocumentFetchBatchCase> cases = IntStream.range(0, 2)
                .mapToObj(i -> new DocumentFetchBatchCase(uuid("case-" + batchNumber + "-" + i), LocalDate.of(2026, 12, 4)))
                .toList();
        final List<IdpcDocumentSummary> docs = status == COMPLETED
                ? IntStream.range(0, casesWithIdpc).mapToObj(i -> summary(cases.get(i % cases.size()).caseId(), batchNumber, i)).toList()
                : null;
        return new DocumentFetchBatch(RUN_ID, batchNumber, BATCH_COUNT, OffsetDateTime.now(ZoneOffset.UTC),
                REQUEST_ID_VALUE, status, cases, casesWithIdpc, docs, null);
    }

    private static DocumentFetchBatch failedRow(final int batchNumber, final DocumentFetchFailureReason reason) {
        final DocumentFetchBatch base = row(batchNumber, FAILED, 0);
        return new DocumentFetchBatch(RUN_ID, batchNumber, BATCH_COUNT, base.runStartedAt(), REQUEST_ID_VALUE,
                FAILED, base.cases(), 0, null, reason);
    }

    private static IdpcDocumentSummary summary(final UUID caseId, final int batchNumber, final int i) {
        final String seed = batchNumber + "-" + i;
        return new IdpcDocumentSummary(caseId.toString(), uuid("def-" + seed).toString(),
                uuid("court-doc-" + seed).toString(), uuid("mat-" + seed).toString(), "SYNTHETIC-NAME-" + seed + ".pdf",
                ZonedDateTime.now(ZoneOffset.UTC), LocalDate.of(2026, 12, 4));
    }

    private static UUID uuid(final String seed) {
        return UUID.nameUUIDFromBytes(("dd43978-" + seed).getBytes(StandardCharsets.UTF_8));
    }
}
