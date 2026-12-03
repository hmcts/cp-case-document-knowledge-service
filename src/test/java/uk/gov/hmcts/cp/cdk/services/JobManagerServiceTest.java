package uk.gov.hmcts.cp.cdk.services;

import static java.time.LocalDate.now;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.openapi.model.cdk.IngestionProcessPhase.FAILED;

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

import jakarta.json.Json;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class JobManagerServiceTest {

    private static final String cppuid = "a085e359-6069-4694-8820-7810e7dfe762";
    @Mock
    private ExecutionService executor;
    @Mock
    private ScheduledIngestionRequestRepository scheduledIngestionRequestRepository;
    @InjectMocks
    private JobManagerService jobManagerService;
    private IngestionProcessRequest request;
    @Captor
    private ArgumentCaptor<ExecutionInfo> captor;

    @BeforeEach
    void setUp() {
        request = new IngestionProcessRequest();
        request.setCourtCentreId(randomUUID());
        request.setRoomId(randomUUID());
        request.setDate(now());
    }

    @Test
    void shouldStartIngestionProcessSuccessfully() {

        // when
        final IngestionProcessResponse response = jobManagerService.startIngestionProcess(cppuid, request);

        // then
        assertThat(response).isNotNull();
        assertThat(response.getPhase()).isEqualTo(IngestionProcessPhase.STARTED);
        assertThat(response.getLastUpdated()).isNotNull();
        assertThat(response.getMessage().contains("requestId=")).isTrue();
        verify(executor).executeWith(any(ExecutionInfo.class));
    }

    @Test
    void shouldPopulateExecutionInfoCorrectly() {

        // when
        jobManagerService.startIngestionProcess(cppuid, request);

        // then
        verify(executor).executeWith(captor.capture());
        ExecutionInfo executionInfo = captor.getValue();
        assertThat(executionInfo.getExecutionStatus()).isEqualTo(ExecutionStatus.STARTED);
        assertThat(executionInfo.getAssignedTaskStartTime()).isNotNull();
        assertThat(executionInfo.getJobData()).isNotNull();

        final String jobDataString = executionInfo.getJobData().toString();
        assertThat(jobDataString.contains("cppuid")).isTrue();
        assertThat(jobDataString.contains("courtCentreId")).isTrue();
        assertThat(jobDataString.contains("roomId")).isTrue();
        assertThat(jobDataString.contains("date")).isTrue();
    }

    @Test
    void shouldReturnFailedResponseWhenExecutorThrowsException() {

        doThrow(new RuntimeException("boom")).when(executor).executeWith(any(ExecutionInfo.class));

        // when
        final IngestionProcessResponse response = jobManagerService.startIngestionProcess(cppuid, request);

        // then
        assertThat(response).isNotNull();
        assertThat(response.getPhase()).isEqualTo(FAILED);
        assertThat(response.getMessage().contains("Failed to submit ingestion workflow")).isTrue();
        assertThat(response.getMessage().contains("boom")).isTrue();
        verify(executor).executeWith(any());
    }

    @Test
    void shouldThrowExceptionWhenRequestIsNull() {
        // expect
        final NullPointerException exception = assertThrows(NullPointerException.class,
                () -> jobManagerService.startIngestionProcess("cppuid", null));

        assertThat(exception.getMessage()).isEqualTo("request must not be null");
        verifyNoInteractions(executor);
    }

    @Test
    void shouldSetLastUpdatedTimestamp() {

        // when
        final IngestionProcessResponse response = jobManagerService.startIngestionProcess(cppuid, request);

        // then
        assertThat(response.getLastUpdated()).isNotNull();
        assertThat(response.getLastUpdated().isBefore(OffsetDateTime.now().plusSeconds(1))).isTrue();
    }

    @Test
    void shouldPersistCorrectScheduledIngestionRequestData() {

        when(scheduledIngestionRequestRepository
                .existsByCourtCentreIdAndCourtRoomIdAndHearingDate(
                        any(), any(), any()
                )
        ).thenReturn(false);

        ArgumentCaptor<ScheduledIngestionRequest> captor =
                ArgumentCaptor.forClass(ScheduledIngestionRequest.class);

        jobManagerService.startIngestionProcess(cppuid, request);

        verify(scheduledIngestionRequestRepository).save(captor.capture());

        ScheduledIngestionRequest saved = captor.getValue();

        assertThat(saved.getCourtCentreId()).isEqualTo(request.getCourtCentreId());
        assertThat(saved.getCourtRoomId()).isEqualTo(request.getRoomId());
        assertThat(saved.getHearingDate()).isEqualTo(request.getDate());
    }

    @Test
    void dispatchCheckIdpcAvailability_withExplicitStartTime_stampsThatStartTime() {
        // given
        final ZonedDateTime startTime = ZonedDateTime.now().plusMinutes(5);
        final JsonObject jobData = Json.createObjectBuilder().add("caseId", randomUUID().toString()).build();

        // when
        jobManagerService.dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData, startTime);

        // then
        verify(executor).executeWith(captor.capture());
        final ExecutionInfo info = captor.getValue();
        assertThat(info.getAssignedTaskName()).isEqualTo("CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS");
        assertThat(info.getAssignedTaskStartTime()).isEqualTo(startTime);
        assertThat(info.getExecutionStatus()).isEqualTo(ExecutionStatus.STARTED);
        assertThat(info.getJobData()).isEqualTo(jobData);
    }

    @Test
    void dispatchCheckIdpcAvailability_withoutStartTime_defaultsToNow() {
        // given
        final JsonObject jobData = Json.createObjectBuilder().add("caseId", randomUUID().toString()).build();
        final ZonedDateTime before = ZonedDateTime.now();

        // when
        jobManagerService.dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData);
        final ZonedDateTime after = ZonedDateTime.now();

        // then — the no-arg overload is unchanged behaviour: immediate start
        verify(executor).executeWith(captor.capture());
        assertThat(captor.getValue().getAssignedTaskStartTime()).isBetween(before, after);
    }

    @Test
    void dispatchCheckIdpcAvailability_withExplicitPriority_stampsThatPriority() {
        // given
        final JsonObject jobData = Json.createObjectBuilder().add("caseId", randomUUID().toString()).build();

        // when
        jobManagerService.dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData, ZonedDateTime.now(), 3);

        // then
        verify(executor).executeWith(captor.capture());
        assertThat(captor.getValue().getPriority()).isEqualTo(3);
    }

    @Test
    void dispatchCheckIdpcAvailability_withoutPriority_defaultsToJobPriorityDefault() {
        // given
        final JsonObject jobData = Json.createObjectBuilder().add("caseId", randomUUID().toString()).build();

        // when
        jobManagerService.dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData, ZonedDateTime.now());

        // then — the 2-arg overload stamps the default priority explicitly
        verify(executor).executeWith(captor.capture());
        assertThat(captor.getValue().getPriority()).isEqualTo(JobPriority.DEFAULT);
    }

    // ----- DD-43978 dispatch methods (UT-51) -----

    @ParameterizedTest
    @ValueSource(strings = {"FETCH_DOCUMENTS_BATCH", "AWAIT_DOCUMENT_FETCH_BATCHES", "RETRIEVE_MATERIAL_AND_UPLOAD"})
    void dd43978Dispatch_stampsTaskNameStartTimePriorityAndJobData(final String taskName) {
        final ZonedDateTime startTime = ZonedDateTime.now().plusMinutes(3);
        final JsonObject jobData = Json.createObjectBuilder().add("runId", randomUUID().toString()).build();

        switch (taskName) {
            case "FETCH_DOCUMENTS_BATCH" -> jobManagerService.dispatchFetchDocumentsBatch(jobData, startTime, 7);
            case "AWAIT_DOCUMENT_FETCH_BATCHES" -> jobManagerService.dispatchAwaitDocumentFetchBatches(jobData, startTime, 7);
            default -> jobManagerService.dispatchRetrieveMaterialAndUpload(jobData, startTime, 7);
        }

        verify(executor).executeWith(captor.capture());
        final ExecutionInfo info = captor.getValue();
        assertThat(info.getAssignedTaskName()).isEqualTo(taskName);
        assertThat(info.getAssignedTaskStartTime()).isEqualTo(startTime);
        assertThat(info.getPriority()).isEqualTo(7);
        assertThat(info.getJobData()).isEqualTo(jobData);
        assertThat(info.getExecutionStatus()).isEqualTo(ExecutionStatus.STARTED);
    }
}
