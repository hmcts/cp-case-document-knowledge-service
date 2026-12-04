package uk.gov.hmcts.cp.cdk.services;

import static uk.gov.hmcts.cp.cdk.jobmanager.TaskNames.AWAIT_DOCUMENT_FETCH_BATCHES;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_COUNT;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_BATCH_NUMBER;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_CASE_IDS_ARRAY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_CASE_ID_KEY;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.CTX_RUN_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.COURT_CENTRE_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.CPPUID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.DATE;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.REQUEST_ID;
import static uk.gov.hmcts.cp.cdk.jobmanager.support.JobManagerKeys.Params.ROOM_ID;
import static uk.gov.hmcts.cp.cdk.util.EnvironmentUtil.getSystemUserId;

import uk.gov.hmcts.cp.cdk.clients.hearing.HearingClient;
import uk.gov.hmcts.cp.cdk.clients.hearing.dto.HearingCaseForDay;
import uk.gov.hmcts.cp.cdk.correlation.CorrelationIds;
import uk.gov.hmcts.cp.cdk.domain.DiscoverySchedulerConfiguration;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchCase;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.domain.ScheduledIngestionRequest;
import uk.gov.hmcts.cp.cdk.jobmanager.IngestionProperties;
import uk.gov.hmcts.cp.cdk.jobmanager.support.JobPriority;
import uk.gov.hmcts.cp.cdk.repo.DocumentFetchBatchRepository;
import uk.gov.hmcts.cp.cdk.repo.DiscoverySchedulerConfigurationRepository;
import uk.gov.hmcts.cp.cdk.repo.ScheduledIngestionRequestRepository;
import uk.gov.hmcts.cp.cdk.scheduler.SchedulerProperties;
import uk.gov.hmcts.cp.cdk.services.NightlyEntryTaskPlanner.CaseDispatch;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class DiscoveryService {

    private final JobManagerService jobManagerService;
    private final ScheduledIngestionRequestRepository scheduledIngestionRequestRepository;
    private final DiscoverySchedulerConfigurationRepository discoverySchedulerConfigurationRepository;
    private final HearingDaysCalculator hearingDaysCalculator;
    private final HearingClient hearingClient;
    private final HearingCaseWhitelistSelector hearingCaseWhitelistSelector;
    private final NightlyEntryTaskPlanner nightlyEntryTaskPlanner;
    private final SchedulerProperties schedulerProperties;
    private final Environment environment;
    private final boolean isHearingForCasesEnabled;
    private final IngestionProperties ingestionProperties;
    private final DocumentFetchBatchRepository documentFetchBatchRepository;

    public DiscoveryService(final JobManagerService jobManagerService,
                            final ScheduledIngestionRequestRepository scheduledIngestionRequestRepository,
                            final DiscoverySchedulerConfigurationRepository discoverySchedulerConfigurationRepository,
                            final HearingDaysCalculator hearingDaysCalculator,
                            final HearingClient hearingClient,
                            final HearingCaseWhitelistSelector hearingCaseWhitelistSelector,
                            final NightlyEntryTaskPlanner nightlyEntryTaskPlanner,
                            final SchedulerProperties schedulerProperties,
                            final Environment environment,
                            @Value("${cqrs.client.hearing.is-hearing-for-cases-enabled:false}") final boolean isHearingForCasesEnabled,
                            final IngestionProperties ingestionProperties,
                            final DocumentFetchBatchRepository documentFetchBatchRepository) {
        this.jobManagerService = jobManagerService;
        this.scheduledIngestionRequestRepository = scheduledIngestionRequestRepository;
        this.discoverySchedulerConfigurationRepository = discoverySchedulerConfigurationRepository;
        this.hearingDaysCalculator = hearingDaysCalculator;
        this.hearingClient = hearingClient;
        this.hearingCaseWhitelistSelector = hearingCaseWhitelistSelector;
        this.nightlyEntryTaskPlanner = nightlyEntryTaskPlanner;
        this.schedulerProperties = schedulerProperties;
        this.environment = environment;
        this.isHearingForCasesEnabled = isHearingForCasesEnabled;
        this.ingestionProperties = ingestionProperties;
        this.documentFetchBatchRepository = documentFetchBatchRepository;
    }

    /**
     * Intraday discovery: targets late-arriving IDPCs, schedule changes, and late list additions.
     * find all ingestion requests for the current date and initiate the Discovery
     */
    public void runIntradayDiscovery() {
        final LocalDate hearingDate = LocalDate.now();
        final List<ScheduledIngestionRequest> ingestionRequestList = scheduledIngestionRequestRepository.findAllByHearingDate(hearingDate);
        ingestionRequestList
                .stream()
                .map(ir -> toJobDataForGetCaseHearings(ir.getCppuid().toString(), ir.getCourtCentreId().toString(),
                        ir.getCourtRoomId().toString(), hearingDate.toString()))
                .forEach(jobData -> {
                    try {
                        jobManagerService.dispatchCaseDocumentIngestionTasksGetCasesForHearing(jobData);
                    } catch (Exception e) {
                        log.error("Intraday Discovery - Failed to dispatch case ingestion tasks for the jobData={}", jobData, e);
                    }
                });
    }

    /**
     * Nightly discovery: pre-loads hearing dates calculated from today before court opens.
     * Uses HearingDatesCalculator to determine the relevant date window based on the start day.
     */
    public void runNightlyDiscovery() {
        final LocalDate today = LocalDate.now();
        final List<LocalDate> hearingDates = hearingDaysCalculator.calculate(today, schedulerProperties.getNightlyDiscovery().getDaysAhead());
        log.info("Nightly discovery hearing dates={}", hearingDates);

        final List<DiscoverySchedulerConfiguration> activeCourtCentreConfigurations = discoverySchedulerConfigurationRepository.findLatestActiveConfigurations();
        final UUID cpSystemUserId = getSystemUserId(environment);
        log.info("Nightly discovery for active courtCentre configurations={} is made using the CPP SystemUser={}",
                activeCourtCentreConfigurations.size(), cpSystemUserId);

        if (isHearingForCasesEnabled) {
            final List<HearingCaseForDay> matchedHearingCases = hearingDates.stream()
                    .flatMap(hearingDate -> matchHearingCasesForDate(hearingDate, cpSystemUserId, activeCourtCentreConfigurations).stream())
                    .toList();

            final List<CaseDispatch> plan = nightlyEntryTaskPlanner.plan(today, matchedHearingCases);

            if (ingestionProperties.getDocumentBatchDispatch().isEnabled()) {
                dispatchDocumentFetchBatches(plan, NightlyEntryTaskPlanner.nearestHearingByCase(matchedHearingCases),
                        listedCaseCount(matchedHearingCases), cpSystemUserId);
                return;
            }

            log.info("Nightly discovery dispatching case eligibility checks for uniqueCaseIds={} out of matchedHearingCases={}",
                    plan.size(), matchedHearingCases.size());

            plan.forEach(caseDispatch -> dispatchCaseEligibilityCheck(
                    caseDispatch.caseId(), cpSystemUserId, caseDispatch.startTime(), caseDispatch.priority()));
        } else {
            activeCourtCentreConfigurations.forEach(acc -> {
                hearingDates.stream()
                        .map(hd -> toJobDataForGetCaseHearings(cpSystemUserId.toString(), acc.getCourtCentreId().toString(),
                                acc.getCourtRoomId().toString(), hd.toString()))
                        .forEach(jobData -> {
                            try {
                                jobManagerService.dispatchCaseDocumentIngestionTasksGetCasesForHearing(jobData);
                            } catch (Exception e) {
                                log.error("Nightly Discovery - Failed to dispatch case ingestion tasks for the jobData={}", jobData, e);
                            }
                        });
            });
        }
    }

    /**
     * DD-43978 (design §7.4): the planned cases, in the planner's order, split into batches; one
     * {@code PENDING} row per batch (same run), all batch jobs at one start time, then one wait job.
     */
    private void dispatchDocumentFetchBatches(final List<CaseDispatch> plan, final Map<UUID, LocalDate> hearingByCase,
                                              final int casesListed, final UUID cpSystemUserId) {
        final int size = ingestionProperties.getDocumentBatch().getSize();
        final int batchCount = (plan.size() + size - 1) / size;
        final UUID runId = UUID.randomUUID();
        final String requestId = CorrelationIds.currentOrGenerate();
        log.info("Nightly discovery batch dispatch requestId={} runId={} casesListed={} casesAfterDedup={} batchSize={} "
                + "batchesCreated={}", requestId, runId, casesListed, plan.size(), size, batchCount);
        if (batchCount == 0) {
            return;
        }

        final OffsetDateTime runStartedAt = OffsetDateTime.now(ZoneOffset.UTC);
        final List<DocumentFetchBatch> batches = IntStream.range(0, batchCount)
                .mapToObj(i -> new DocumentFetchBatch(runId, i + 1, batchCount, runStartedAt, requestId,
                        DocumentFetchBatchStatus.PENDING,
                        batchCases(plan.subList(i * size, Math.min(plan.size(), (i + 1) * size)), hearingByCase),
                        0, null, null))
                .toList();
        documentFetchBatchRepository.insertPendingBatches(batches);

        final ZonedDateTime startTime = ZonedDateTime.now();
        for (final DocumentFetchBatch batch : batches) {
            final JsonArrayBuilder caseIds = Json.createArrayBuilder();
            batch.cases().forEach(c -> caseIds.add(c.caseId().toString()));
            final JsonObject jobData = runJobData(requestId, cpSystemUserId, runId, batchCount)
                    .add(CTX_BATCH_NUMBER, batch.batchNumber())
                    .add(CTX_CASE_IDS_ARRAY, caseIds)
                    .build();
            try {
                jobManagerService.dispatchFetchDocumentsBatch(jobData, startTime, JobPriority.DEFAULT);
            } catch (Exception e) {
                // the row stays PENDING; the wait task then fails the run (no retrieval tasks)
                log.error("Nightly Discovery - Failed to dispatch batch. runId={} batchNumber={} batchCount={}",
                        runId, batch.batchNumber(), batchCount, e);
            }
        }
        try {
            jobManagerService.dispatchAwaitDocumentFetchBatches(
                    runJobData(requestId, cpSystemUserId, runId, batchCount).build(), startTime, JobPriority.DEFAULT);
        } catch (Exception e) {
            // no wait task means no hand-over: close the run off with the standard run-failed line
            log.error("{} Nightly document fetch run failed, no retrieval tasks created. requestId={} runId={} "
                            + "batchCount={} reason=AWAIT_DISPATCH_FAILED outcome=RUN_FAILED",
                    AWAIT_DOCUMENT_FETCH_BATCHES, requestId, runId, batchCount, e);
        }
    }

    /** Case references across the matched hearings, before duplicates are removed (AC16 {@code casesListed}). */
    private static int listedCaseCount(final List<HearingCaseForDay> matchedHearingCases) {
        return matchedHearingCases.stream()
                .mapToInt(hearing -> hearing.prosecutionCases() == null ? 0 : hearing.prosecutionCases().size())
                .sum();
    }

    private static List<DocumentFetchBatchCase> batchCases(final List<CaseDispatch> dispatches,
                                                           final Map<UUID, LocalDate> hearingByCase) {
        return dispatches.stream()
                .map(dispatch -> new DocumentFetchBatchCase(dispatch.caseId(), hearingByCase.get(dispatch.caseId())))
                .toList();
    }

    private static JsonObjectBuilder runJobData(final String requestId, final UUID cpSystemUserId, final UUID runId,
                                                final int batchCount) {
        return Json.createObjectBuilder()
                .add(REQUEST_ID, requestId)
                .add(CPPUID, cpSystemUserId.toString())
                .add(CTX_RUN_ID, runId.toString())
                .add(CTX_BATCH_COUNT, batchCount);
    }

    private List<HearingCaseForDay> matchHearingCasesForDate(final LocalDate hearingDate, final UUID cpSystemUserId,
                                                              final List<DiscoverySchedulerConfiguration> activeCourtCentreConfigurations) {
        final List<HearingCaseForDay> hearingCases = hearingClient.getHearingCasesForDay(hearingDate, cpSystemUserId.toString());
        final List<HearingCaseForDay> matchedHearingCases = hearingCaseWhitelistSelector.findMatchingCases(hearingCases, activeCourtCentreConfigurations);
        log.info("Nightly discovery matched hearingCases={} out of retrieved={} for hearingDate={}",
                matchedHearingCases.size(), hearingCases.size(), hearingDate);
        return matchedHearingCases;
    }

    private void dispatchCaseEligibilityCheck(final UUID caseId, final UUID cpSystemUserId,
                                              final ZonedDateTime startTime, final int priority) {
        final JsonObject jobData = toJobDataForCaseEligibility(caseId, cpSystemUserId);
        try {
            jobManagerService.dispatchCaseDocumentIngestionTasksCheckIdpcAvailability(jobData, startTime, priority);
        } catch (Exception e) {
            log.error("Nightly Discovery - Failed to dispatch case ingestion tasks for the jobData={}", jobData, e);
        }
    }

    private JsonObject toJobDataForCaseEligibility(final UUID caseId, final UUID cpSystemUserId) {
        return Json.createObjectBuilder()
                .add(REQUEST_ID, CorrelationIds.currentOrGenerate())
                .add(CPPUID, cpSystemUserId.toString())
                .add(CTX_CASE_ID_KEY, caseId.toString())
                .build();
    }

    private JsonObject toJobDataForGetCaseHearings(final String cppUid, final String courtCentreId,
                                                   final String roomId, final String date) {
        return Json.createObjectBuilder()
                .add(CPPUID, cppUid)
                .add(REQUEST_ID, CorrelationIds.currentOrGenerate())
                .add(COURT_CENTRE_ID, courtCentreId)
                .add(ROOM_ID, roomId)
                .add(DATE, date)
                .build();
    }
}
