package uk.gov.hmcts.cp.cdk.services;

import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.AWAIT_DOCUMENT_FETCH_BATCHES;
import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS;
import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.FETCH_DOCUMENTS_BATCH;
import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.GET_CASES_FOR_HEARING;
import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.RETRIEVE_MATERIAL_AND_UPLOAD;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;
import static uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo.executionInfo;

import uk.gov.hmcts.cp.cdk.correlation.CorrelationIds;
import uk.gov.hmcts.cp.cdk.domain.ScheduledIngestionRequest;
import uk.gov.hmcts.cp.cdk.jobmanager.support.JobPriority;
import uk.gov.hmcts.cp.cdk.repo.ScheduledIngestionRequestRepository;
import uk.gov.hmcts.cp.openapi.model.cdk.IngestionProcessPhase;
import uk.gov.hmcts.cp.openapi.model.cdk.IngestionProcessRequest;
import uk.gov.hmcts.cp.openapi.model.cdk.IngestionProcessResponse;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionStatus;
import uk.gov.hmcts.cp.taskmanager.service.ExecutionService;

import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.UUID;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class JobManagerService implements IngestionProcessor {

    private final ExecutionService executor;
    private final ScheduledIngestionRequestRepository scheduledIngestionRequestRepository;

    private static String sanitizeForLog(final String value) {
        if (value == null) {
            return null;
        }
        final StringBuilder sanitized = new StringBuilder(value.length());
        value.codePoints().forEach(cp -> {
            if (Character.isISOControl(cp)) {
                sanitized.append('?');
            } else {
                sanitized.appendCodePoint(cp);
            }
        });
        return sanitized.toString();
    }

    @Override
    public IngestionProcessResponse startIngestionProcess(final String cppuid,
                                                          final IngestionProcessRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        final String requestId = CorrelationIds.currentOrGenerate();

        final JsonObject jobData = Json.createObjectBuilder()
                .add("cppuid", cppuid)
                .add(REQUEST_ID, requestId)
                .add("courtCentreId", request.getCourtCentreId().toString())
                .add("roomId", request.getRoomId().toString())
                .add("date", request.getDate().toString())
                .build();

        final IngestionProcessResponse response = new IngestionProcessResponse();
        response.setLastUpdated(OffsetDateTime.now());
        final String safeCppuid = sanitizeForLog(cppuid);

        // Only persist if not already exists
        final boolean alreadyExists =
                scheduledIngestionRequestRepository
                        .existsByCourtCentreIdAndCourtRoomIdAndHearingDate(
                                request.getCourtCentreId(),
                                request.getRoomId(),
                                request.getDate()
                        );

        if (alreadyExists) {
            log.info("ScheduledIngestionRequest already exists for courtCentreId={}, roomId={}, hearingDate={}",
                    request.getCourtCentreId(), request.getRoomId(), request.getDate());
        } else {
            final ScheduledIngestionRequest entity = new ScheduledIngestionRequest();
            entity.setId(UUID.randomUUID());
            entity.setCourtCentreId(request.getCourtCentreId());
            entity.setCourtRoomId(request.getRoomId());
            entity.setHearingDate(request.getDate());
            entity.setCppuid(UUID.fromString(cppuid));
            entity.setCreatedAt(OffsetDateTime.now());

            scheduledIngestionRequestRepository.save(entity);
            log.info("Persisted ScheduledIngestionRequest for courtCentreId={}, roomId={}, hearingDate ={}", request.getCourtCentreId(), request.getRoomId(), request.getDate());
        }

        try {
            dispatchCaseDocumentIngestionTasksGetCasesForHearing(jobData);
            log.info("Case ingestion process started via JobManager. requestId={}, cppuid={}", requestId, safeCppuid);

            response.setPhase(IngestionProcessPhase.STARTED);
            response.setMessage(
                    "Ingestion workflow request accepted; task submitted via JobManager (requestId=%s)".formatted(requestId)
            );

        } catch (Exception e) {
            log.error("Failed to start case ingestion workflow via JobManager. requestId={}, cppuid={}", requestId, safeCppuid, e);
            response.setPhase(IngestionProcessPhase.FAILED);
            response.setMessage(
                    "Failed to submit ingestion workflow via JobManager (requestId=%s): %s"
                            .formatted(requestId, e.getMessage())
            );
        }


        return response;
    }

    /* package */
    void dispatchCaseDocumentIngestionTasksGetCasesForHearing(final JsonObject jobData) {
        final ExecutionInfo executionInfo = executionInfo()
                .withAssignedTaskName(GET_CASES_FOR_HEARING)
                .withAssignedTaskStartTime(ZonedDateTime.now())
                .withJobData(jobData)
                .withExecutionStatus(ExecutionStatus.STARTED)
                .build();

        executor.executeWith(executionInfo);
    }

    /* package */
    void dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(final JsonObject jobData) {
        dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData, ZonedDateTime.now());
    }

    /* package */
    void dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(final JsonObject jobData,
                                                                 final ZonedDateTime assignedTaskStartTime) {
        dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData, assignedTaskStartTime, JobPriority.DEFAULT);
    }

    /* package */
    void dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(final JsonObject jobData,
                                                                 final ZonedDateTime assignedTaskStartTime,
                                                                 final int priority) {
        final ExecutionInfo executionInfo = executionInfo()
                .withAssignedTaskName(CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS)
                .withAssignedTaskStartTime(assignedTaskStartTime)
                .withPriority(priority)
                .withJobData(jobData)
                .withExecutionStatus(ExecutionStatus.STARTED)
                .build();

        executor.executeWith(executionInfo);
    }

    /* package */
    void dispatchFetchDocumentsBatch(final JsonObject jobData, final ZonedDateTime assignedTaskStartTime,
                                     final int priority) {
        dispatch(FETCH_DOCUMENTS_BATCH, jobData, assignedTaskStartTime, priority);
    }

    /* package */
    void dispatchAwaitDocumentFetchBatches(final JsonObject jobData, final ZonedDateTime assignedTaskStartTime,
                                           final int priority) {
        dispatch(AWAIT_DOCUMENT_FETCH_BATCHES, jobData, assignedTaskStartTime, priority);
    }

    /** DD-43978: RETRIEVE_MATERIAL_AND_UPLOAD with the planner's start time and priority (hand-over). */
    public void dispatchRetrieveMaterialAndUpload(final JsonObject jobData, final ZonedDateTime assignedTaskStartTime,
                                                  final int priority) {
        dispatch(RETRIEVE_MATERIAL_AND_UPLOAD, jobData, assignedTaskStartTime, priority);
    }

    private void dispatch(final String taskName, final JsonObject jobData, final ZonedDateTime assignedTaskStartTime,
                          final int priority) {
        final ExecutionInfo executionInfo = executionInfo()
                .withAssignedTaskName(taskName)
                .withAssignedTaskStartTime(assignedTaskStartTime)
                .withPriority(priority)
                .withJobData(jobData)
                .withExecutionStatus(ExecutionStatus.STARTED)
                .build();

        executor.executeWith(executionInfo);
    }
}
