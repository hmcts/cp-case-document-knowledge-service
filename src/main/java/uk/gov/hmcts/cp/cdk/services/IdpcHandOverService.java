package uk.gov.hmcts.cp.cdk.services;

import static java.util.UUID.fromString;
import static java.util.UUID.randomUUID;

import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;
import uk.gov.hmcts.cp.cdk.domain.DocumentIngestionPhase;
import uk.gov.hmcts.cp.cdk.repo.CaseDocumentRepository;
import uk.gov.hmcts.cp.cdk.repo.DocumentIdResolver;
import uk.gov.hmcts.cp.cdk.services.NightlyEntryTaskPlanner.CaseDispatch;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import jakarta.json.JsonObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * DD-43978 hand-over (design §7.8): for the new IDPCs of a completed nightly run, re-check "already
 * held", save the {@code WAITING_FOR_UPLOAD} placeholder, set the latest-defendant flag as
 * {@link IdpcAvailabilityService} does today, and dispatch {@code RETRIEVE_MATERIAL_AND_UPLOAD} with
 * start time and priority from the existing {@link NightlyEntryTaskPlanner}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IdpcHandOverService {

    private final DocumentIdResolver documentIdResolver;
    private final CaseDocumentRepository caseDocumentRepository;
    private final NightlyEntryTaskPlanner nightlyEntryTaskPlanner;
    private final RetrieveMaterialAndUploadJobDataService retrievalJobDataService;
    private final JobManagerService jobManagerService;

    /**
     * Hands over the run's new IDPCs in its <b>own transaction</b>: if anything fails, every placeholder
     * and RETRIEVE job of this hand-over is rolled back, so no placeholder is left without a RETRIEVE job
     * (the task manager would otherwise commit the work done before a non-database error).
     *
     * @return the number of {@code RETRIEVE_MATERIAL_AND_UPLOAD} tasks created
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int handOver(final String requestId, final String cppuid, final List<IdpcDocumentSummary> documents) {
        final Map<UUID, List<IdpcDocumentSummary>> notHeldByCase = notHeldByCase(documents);
        final Map<UUID, LocalDate> hearingDateByCase = new LinkedHashMap<>();
        notHeldByCase.forEach((caseId, docs) -> hearingDateByCase.put(caseId, nearestHearingDate(docs)));

        int created = 0;
        for (final CaseDispatch dispatch : nightlyEntryTaskPlanner.planForCases(LocalDate.now(), hearingDateByCase)) {
            final List<NewIdpcDocument> newDocuments = saveCasePlaceholders(dispatch.caseId(),
                    notHeldByCase.get(dispatch.caseId()));
            for (final JsonObject jobData : retrievalJobDataService.enrich(cppuid, requestId, dispatch.caseId(),
                    newDocuments)) {
                jobManagerService.dispatchRetrieveMaterialAndUpload(jobData, dispatch.startTime(), dispatch.priority());
                created++;
            }
        }
        log.info("Nightly IDPC hand-over requestId={} idpcItems={} casesHandedOver={} retrievalTasksCreated={}",
                requestId, documents.size(), hearingDateByCase.size(), created);
        return created;
    }

    /** Re-checks "already held" (a run can overlap a manual or intraday ingestion) and groups by case. */
    private Map<UUID, List<IdpcDocumentSummary>> notHeldByCase(final List<IdpcDocumentSummary> documents) {
        return documents.stream()
                .filter(this::notHeld)
                .collect(Collectors.groupingBy(doc -> fromString(doc.caseId()), LinkedHashMap::new,
                        Collectors.toList()));
    }

    private boolean notHeld(final IdpcDocumentSummary doc) {
        final boolean held = documentIdResolver.resolveExistingDocIdForDefendant(
                fromString(doc.caseId()), fromString(doc.materialId()), fromString(doc.defendantId())).isPresent();
        if (held) {
            log.info("Skipping defendantId={} as doc already exists", doc.defendantId());
        }
        return !held;
    }

    /** Placeholder per defendant, then the latest-defendant flag exactly as {@link IdpcAvailabilityService}. */
    private List<NewIdpcDocument> saveCasePlaceholders(final UUID caseId, final List<IdpcDocumentSummary> docs) {
        final String latestDefendantId = docs.stream()
                .filter(d -> d.uploadDateTime() != null)
                .max(Comparator.comparing(IdpcDocumentSummary::uploadDateTime))
                .map(IdpcDocumentSummary::defendantId)
                .orElse(null);

        final List<NewIdpcDocument> newDocuments = new ArrayList<>(docs.size());
        for (final IdpcDocumentSummary doc : docs) {
            final UUID docId = randomUUID();
            caseDocumentRepository.saveAndFlush(IdpcAvailabilityService.newPlaceholder(
                    docId, caseId, doc.materialId(), doc.defendantId(), doc.courtDocumentId()));
            log.info("Saved CaseDocument placeholder docId={}, caseId={}, materialId={}, ingestionPhase={}",
                    docId, caseId, doc.materialId(), DocumentIngestionPhase.WAITING_FOR_UPLOAD);
            newDocuments.add(new NewIdpcDocument(docId.toString(), doc.materialId(), doc.materialName(),
                    doc.defendantId(), doc.courtDocumentId(), doc.defendantId().equals(latestDefendantId)));
        }
        return newDocuments;
    }

    private static LocalDate nearestHearingDate(final List<IdpcDocumentSummary> docs) {
        return docs.stream().map(IdpcDocumentSummary::hearingDate)
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder())
                .orElse(null);
    }
}
