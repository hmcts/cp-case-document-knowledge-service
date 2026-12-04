package uk.gov.hmcts.cp.cdk.jobmanager.caseflow;

import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.FETCH_DOCUMENTS_BATCH;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_COUNT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_NUMBER;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_CASE_IDS_ARRAY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_RUN_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.CPPUID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;
import static uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo.executionInfo;

import uk.gov.hmcts.cp.cdk.clients.progression.ProgressionClient;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchFailureReason;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;
import uk.gov.hmcts.cp.cdk.jobmanager.JobManagerRetryProperties;
import uk.gov.hmcts.cp.cdk.repo.DocumentFetchBatchRepository;
import uk.gov.hmcts.cp.cdk.services.IdpcAvailabilityService;
import uk.gov.hmcts.cp.cdk.util.MaterialNameValidator;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionStatus;
import uk.gov.hmcts.cp.taskmanager.service.task.ExecutableTask;
import uk.gov.hmcts.cp.taskmanager.service.task.Task;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientResponseException;

/**
 * DD-43978 {@code FETCH_DOCUMENTS_BATCH} (design §7.6): one Progression call for up to N cases, keeps
 * the new IDPCs and records them on its {@code document_fetch_batch} row. No placeholder, no RETRIEVE.
 *
 * <p>Errors: a 4xx other than 429 fails the row at once ({@code CLIENT_ERROR_4XX}). Anything else
 * (5xx, timeout, 429, database) is retried; on the last attempt the row fails
 * ({@code RETRIES_EXHAUSTED}). The task manager (1.0.11) starts a job with {@code retryAttemptsRemaining}
 * equal to {@code max-attempts}, decrements it on each retry and never picks up a job at 0, so the attempts
 * run with N, N-1, …, 1 remaining: <b>1 is the last attempt</b> (as {@code CheckIngestionStatusForAllDefendantsTask}).
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Task(FETCH_DOCUMENTS_BATCH)
public class FetchDocumentsBatchTask implements ExecutableTask {

    /** Retries left on the last attempt the task manager runs (it never picks up a job at 0). */
    private static final int LAST_ATTEMPT_REMAINING = 1;

    private final ProgressionClient progressionClient;
    private final IdpcAvailabilityService idpcAvailabilityService;
    private final DocumentFetchBatchRepository documentFetchBatchRepository;
    private final JobManagerRetryProperties retryProperties;

    @Override
    public ExecutionInfo execute(final ExecutionInfo executionInfo) {
        final BatchJob job = BatchJob.from(executionInfo.getJobData());
        try {
            fetchAndRecord(job);
            return completed(executionInfo);
        } catch (HttpClientErrorException clientError) {
            if (clientError.getStatusCode().value() != HttpStatus.TOO_MANY_REQUESTS.value()) {
                fail(job, DocumentFetchFailureReason.CLIENT_ERROR_4XX, clientError.getStatusCode().value());
                return completed(executionInfo);
            }
            log.warn("{} throttled by Progression, will retry. requestId={} runId={} batchNumber={} batchCount={} "
                            + "status=THROTTLED retryAttemptsRemaining={}", FETCH_DOCUMENTS_BATCH, job.requestId(),
                    job.runId(), job.batchNumber(), job.batchCount(), executionInfo.getRetryAttemptsRemaining());
            return retryOrFail(executionInfo, job, clientError);
        } catch (RuntimeException retryable) {
            log.info("{} retryable failure. requestId={} runId={} batchNumber={} batchCount={} error={} "
                            + "retryAttemptsRemaining={}", FETCH_DOCUMENTS_BATCH, job.requestId(), job.runId(),
                    job.batchNumber(), job.batchCount(), retryable.getClass().getSimpleName(),
                    executionInfo.getRetryAttemptsRemaining());
            return retryOrFail(executionInfo, job, retryable);
        }
    }

    private void fetchAndRecord(final BatchJob job) {
        final List<LatestMaterialInfo> materials = progressionClient.getCourtDocumentsForCases(job.caseIds(), job.cppuid());
        final Map<UUID, LocalDate> hearingDateByCase = hearingDates(job);

        final Map<UUID, List<LatestMaterialInfo>> byCase = new LinkedHashMap<>();
        job.caseIds().forEach(caseId -> byCase.put(caseId, new ArrayList<>()));
        int droppedOutOfBatch = 0;
        for (final LatestMaterialInfo material : materials) {
            final List<LatestMaterialInfo> caseMaterials = byCase.get(caseIdOf(material));
            if (caseMaterials == null) {
                droppedOutOfBatch++;
            } else {
                caseMaterials.add(material);
            }
        }

        final List<IdpcDocumentSummary> summaries = new ArrayList<>();
        int casesWithIdpc = 0;
        for (final Map.Entry<UUID, List<LatestMaterialInfo>> entry : byCase.entrySet()) {
            if (entry.getValue().isEmpty()) {
                continue;
            }
            final List<LatestMaterialInfo> fresh =
                    idpcAvailabilityService.findNewIdpcDocuments(entry.getKey(), entry.getValue());
            if (!fresh.isEmpty()) {
                casesWithIdpc++;
                fresh.forEach(m -> summaries.add(summary(entry.getKey(), m, hearingDateByCase.get(entry.getKey()))));
            }
        }

        final boolean updated = documentFetchBatchRepository.markCompleted(job.runId(), job.batchNumber(), summaries,
                casesWithIdpc);
        log.info("{} finished. requestId={} runId={} batchNumber={} batchCount={} casesInBatch={} casesWithIdpc={} "
                        + "idpcDocuments={} droppedOutOfBatch={} status={}", FETCH_DOCUMENTS_BATCH, job.requestId(),
                job.runId(), job.batchNumber(), job.batchCount(), job.caseIds().size(), casesWithIdpc,
                summaries.size(), droppedOutOfBatch, updated ? "COMPLETED" : "ALREADY_FINAL");
    }

    private ExecutionInfo retryOrFail(final ExecutionInfo executionInfo, final BatchJob job, final RuntimeException error) {
        if (isLastAttempt(executionInfo)) {
            fail(job, DocumentFetchFailureReason.RETRIES_EXHAUSTED, statusOf(error));
            return completed(executionInfo);
        }
        return executionInfo().from(executionInfo)
                .withExecutionStatus(ExecutionStatus.INPROGRESS)
                .withShouldRetry(true)
                .build();
    }

    private void fail(final BatchJob job, final DocumentFetchFailureReason reason, final Object cause) {
        final boolean updated = documentFetchBatchRepository.markFailed(job.runId(), job.batchNumber(), reason);
        // IDs and status only: never the response body
        log.error("{} failed. requestId={} runId={} batchNumber={} batchCount={} failureReason={} cause={} "
                        + "rowUpdated={} caseIds={}", FETCH_DOCUMENTS_BATCH, job.requestId(), job.runId(),
                job.batchNumber(), job.batchCount(), reason, cause, updated, job.caseIds());
    }

    /** 1 remaining is the last attempt the task manager runs (see class doc); null counts as retries left. */
    public static boolean isLastAttempt(final ExecutionInfo executionInfo) {
        final Integer remaining = executionInfo.getRetryAttemptsRemaining();
        return remaining != null && remaining <= LAST_ATTEMPT_REMAINING;
    }

    private static Object statusOf(final RuntimeException error) {
        return error instanceof RestClientResponseException responseError
                ? responseError.getStatusCode().value()
                : error.getClass().getSimpleName();
    }

    private static ExecutionInfo completed(final ExecutionInfo executionInfo) {
        return executionInfo().from(executionInfo)
                .withExecutionStatus(ExecutionStatus.COMPLETED)
                .withShouldRetry(false)
                .build();
    }

    private Map<UUID, LocalDate> hearingDates(final BatchJob job) {
        final Map<UUID, LocalDate> byCase = new HashMap<>();
        documentFetchBatchRepository.findBatch(job.runId(), job.batchNumber())
                .map(DocumentFetchBatch::cases)
                .ifPresent(cases -> cases.forEach(c -> byCase.put(c.caseId(), c.hearingDate())));
        return byCase;
    }

    private static UUID caseIdOf(final LatestMaterialInfo material) {
        if (material.caseIds() == null || material.caseIds().isEmpty()) {
            return null;
        }
        try {
            return UUID.fromString(material.caseIds().get(0));
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }

    private static IdpcDocumentSummary summary(final UUID caseId, final LatestMaterialInfo material,
                                               final LocalDate hearingDate) {
        return new IdpcDocumentSummary(caseId.toString(), material.defendantId(), material.courtDocumentId(),
                material.materialId(), MaterialNameValidator.truncateMaterialName(material.materialName()),
                material.uploadDateTime(), hearingDate);
    }

    @Override
    public Optional<List<Long>> getRetryDurationsInSecs() {
        final JobManagerRetryProperties.RetryConfig retry = retryProperties.getFetchDocumentsBatch();
        return Optional.of(IntStream.range(0, retry.getMaxAttempts())
                .mapToLong(i -> retry.getDelaySeconds())
                .boxed()
                .toList());
    }

    /** The batch job data written by nightly discovery. */
    private record BatchJob(String requestId, String cppuid, UUID runId, int batchNumber, int batchCount,
                            List<UUID> caseIds) {

        private static BatchJob from(final JsonObject jobData) {
            return new BatchJob(
                    jobData.getString(REQUEST_ID, "unknown"),
                    jobData.getString(CPPUID, null),
                    UUID.fromString(jobData.getString(CTX_RUN_ID)),
                    jobData.getInt(CTX_BATCH_NUMBER),
                    jobData.getInt(CTX_BATCH_COUNT),
                    jobData.getJsonArray(CTX_CASE_IDS_ARRAY).getValuesAs(JsonString.class).stream()
                            .map(JsonString::getString)
                            .map(UUID::fromString)
                            .toList());
        }
    }
}
