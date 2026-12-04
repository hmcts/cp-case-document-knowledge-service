package uk.gov.hmcts.cp.cdk.jobmanager.caseflow;

import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.AWAIT_DOCUMENT_FETCH_BATCHES;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_COUNT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_RUN_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.CPPUID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;
import static uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo.executionInfo;

import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;
import uk.gov.hmcts.cp.cdk.jobmanager.JobManagerRetryProperties;
import uk.gov.hmcts.cp.cdk.repo.DocumentFetchBatchRepository;
import uk.gov.hmcts.cp.cdk.services.IdpcHandOverService;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionStatus;
import uk.gov.hmcts.cp.taskmanager.service.task.ExecutableTask;
import uk.gov.hmcts.cp.taskmanager.service.task.Task;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import jakarta.json.JsonObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * DD-43978 {@code AWAIT_DOCUMENT_FETCH_BATCHES} (design §7.7): waits until every batch of the run is
 * final; hands over when all are {@code COMPLETED}; fails the whole run (no retrieval tasks) when any
 * is {@code FAILED} or its retries are used up with a batch still {@code PENDING}. Rows are never
 * changed here.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Task(AWAIT_DOCUMENT_FETCH_BATCHES)
public class AwaitDocumentFetchBatchesTask implements ExecutableTask {

    private static final String RUN_FAILED = "Nightly document fetch run failed, no retrieval tasks created.";

    private final DocumentFetchBatchRepository documentFetchBatchRepository;
    private final IdpcHandOverService idpcHandOverService;
    private final JobManagerRetryProperties retryProperties;

    @Override
    public ExecutionInfo execute(final ExecutionInfo executionInfo) {
        final JsonObject jobData = executionInfo.getJobData();
        final String requestId = jobData.getString(REQUEST_ID, "unknown");
        final String cppuid = jobData.getString(CPPUID, null);
        final UUID runId = UUID.fromString(jobData.getString(CTX_RUN_ID));
        final int batchCount = jobData.getInt(CTX_BATCH_COUNT);

        final RunState run = RunState.fromRows(batchCount, documentFetchBatchRepository.findByRunId(runId));

        if (!run.failedBatches().isEmpty()) {
            logRunFailed(requestId, runId, run);
            return completed(executionInfo);
        }
        if (!run.pendingBatches().isEmpty()) {
            if (isLastAttempt(executionInfo)) {
                logRunFailed(requestId, runId, run);
                return completed(executionInfo);
            }
            log.debug("{} waiting. runId={} batchCount={} batchesPending={}", AWAIT_DOCUMENT_FETCH_BATCHES, runId,
                    batchCount, run.pendingBatches().size());
            return retry(executionInfo);
        }

        final List<IdpcDocumentSummary> documents = run.rows().values().stream()
                .map(DocumentFetchBatch::idpcDocuments)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .toList();
        final int created;
        try {
            // own transaction: a failure rolls back every placeholder and RETRIEVE job of this hand-over
            created = idpcHandOverService.handOver(requestId, cppuid, documents);
        } catch (RuntimeException handOverError) {
            return handOverFailed(executionInfo, requestId, runId, run, handOverError);
        }
        log.info("{} finished. requestId={} runId={} batchCount={} batchesCompleted={} batchesFailed=0 "
                        + "batchesPending=0 casesWithIdpc={} retrievalTasksCreated={} outcome=HANDED_OVER",
                AWAIT_DOCUMENT_FETCH_BATCHES, requestId, runId, batchCount, run.rows().size(), run.casesWithIdpc(),
                created);
        return completed(executionInfo);
    }

    /** Hand-over rolled back: retry it (rows are all COMPLETED, nothing is held yet); on the last attempt fail the run. */
    private static ExecutionInfo handOverFailed(final ExecutionInfo executionInfo, final String requestId,
                                                final UUID runId, final RunState run, final RuntimeException error) {
        if (isLastAttempt(executionInfo)) {
            log.error("{} {} requestId={} runId={} batchCount={} batchesCompleted={} handOverError={} "
                            + "outcome=RUN_FAILED", AWAIT_DOCUMENT_FETCH_BATCHES, RUN_FAILED, requestId, runId,
                    run.batchCount(), run.completedCount(), error.getClass().getSimpleName());
            return completed(executionInfo);
        }
        log.warn("{} hand-over failed and was rolled back, will retry. requestId={} runId={} handOverError={} "
                        + "retryAttemptsRemaining={}", AWAIT_DOCUMENT_FETCH_BATCHES, requestId, runId,
                error.getClass().getSimpleName(), executionInfo.getRetryAttemptsRemaining());
        return retry(executionInfo);
    }

    /** One ERROR line per failed run: IDs, batch numbers and reasons only. */
    private static void logRunFailed(final String requestId, final UUID runId, final RunState run) {
        log.error("{} {} requestId={} runId={} batchCount={} batchesCompleted={} batchesFailed={} batchesPending={} "
                        + "failedBatches={} pendingBatches={} outcome=RUN_FAILED", AWAIT_DOCUMENT_FETCH_BATCHES,
                RUN_FAILED, requestId, runId, run.batchCount(), run.completedCount(), run.failedBatches().size(),
                run.pendingBatches().size(), run.failedBatches(), run.pendingBatches());
    }

    /** Same rule as {@link FetchDocumentsBatchTask#isLastAttempt}: 1 remaining is the last attempt. */
    private static boolean isLastAttempt(final ExecutionInfo executionInfo) {
        return FetchDocumentsBatchTask.isLastAttempt(executionInfo);
    }

    private static ExecutionInfo retry(final ExecutionInfo executionInfo) {
        return executionInfo().from(executionInfo)
                .withExecutionStatus(ExecutionStatus.INPROGRESS)
                .withShouldRetry(true)
                .build();
    }

    private static ExecutionInfo completed(final ExecutionInfo executionInfo) {
        return executionInfo().from(executionInfo)
                .withExecutionStatus(ExecutionStatus.COMPLETED)
                .withShouldRetry(false)
                .build();
    }

    @Override
    public Optional<List<Long>> getRetryDurationsInSecs() {
        final JobManagerRetryProperties.RetryConfig retry = retryProperties.getFetchBatchesAwait();
        return Optional.of(IntStream.range(0, retry.getMaxAttempts())
                .mapToLong(i -> retry.getDelaySeconds())
                .boxed()
                .toList());
    }

    /** The run's rows by batch number; a batch with no row yet counts as pending. */
    private record RunState(int batchCount, Map<Integer, DocumentFetchBatch> rows, List<String> failedBatches,
                            List<Integer> pendingBatches) {

        private static RunState fromRows(final int batchCount, final List<DocumentFetchBatch> found) {
            final Map<Integer, DocumentFetchBatch> rows = new HashMap<>();
            found.forEach(row -> rows.put(row.batchNumber(), row));
            final List<String> failed = IntStream.rangeClosed(1, batchCount)
                    .mapToObj(rows::get)
                    .filter(row -> row != null && row.status() == DocumentFetchBatchStatus.FAILED)
                    .map(row -> row.batchNumber() + ":" + row.failureReason())
                    .toList();
            final List<Integer> pending = IntStream.rangeClosed(1, batchCount)
                    .filter(n -> rows.get(n) == null || rows.get(n).status() == DocumentFetchBatchStatus.PENDING)
                    .boxed()
                    .toList();
            return new RunState(batchCount, rows, failed, pending);
        }

        private long completedCount() {
            return rows.values().stream().filter(row -> row.status() == DocumentFetchBatchStatus.COMPLETED).count();
        }

        private int casesWithIdpc() {
            return rows.values().stream().mapToInt(DocumentFetchBatch::casesWithIdpc).sum();
        }
    }
}
