package uk.gov.hmcts.cp.cdk.clients.progression.mapper;

import uk.gov.hmcts.cp.cdk.clients.progression.dto.CourtDocumentSearchResponse;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;

import java.util.Comparator;
import java.util.Optional;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * DD-43978: copy of {@link ProgressionDtoMapper} for the nightly batched search, without the IDPC
 * document-type check. The batched call sends {@code documentTypeId} to Progression, which returns only
 * documents of that type, so CDKS does not filter again. {@link ProgressionDtoMapper} is unchanged and
 * still used by intraday and "Process IDPC".
 */
@Slf4j
@Component
public class ProgressionBatchDtoMapper {

    private static final String DOC_NAME_DEFAULT = "IDPC";
    private static final int SINGLE_DEFENDANT_COUNT = 1;

    public Optional<LatestMaterialInfo> mapToLatestMaterialInfo(final CourtDocumentSearchResponse.DocumentIndex documentIndex) {
        if (documentIndex == null) {
            log.debug("DocumentIndex is null. Returning empty.");
            return Optional.empty();
        }

        final CourtDocumentSearchResponse.Document document = documentIndex.document();
        if (document == null) {
            log.debug("Document is null for caseIds={}. Returning empty.", documentIndex.caseIds());
            return Optional.empty();
        }

        final String documentTypeId = document.documentTypeId();
        final String resolvedDocumentName = (document.name() == null || document.name().isBlank())
                ? DOC_NAME_DEFAULT
                : document.name();

        if (document.materials() == null || document.materials().isEmpty()) {
            log.debug("No materials present for documentTypeId={} caseIds={}", documentTypeId, documentIndex.caseIds());
            return Optional.empty();
        }

        final Optional<CourtDocumentSearchResponse.Material> latestMaterialOptional = document.materials()
                .stream()
                .filter(material -> material.uploadDateTime() != null)
                .max(Comparator.comparing(CourtDocumentSearchResponse.Material::uploadDateTime));

        if (latestMaterialOptional.isEmpty()) {
            log.debug("No material with uploadDateTime found for documentTypeId={} caseIds={}", documentTypeId, documentIndex.caseIds());
            return Optional.empty();
        }

        final CourtDocumentSearchResponse.Material latestMaterial = latestMaterialOptional.get();
        final String courtDocumentId = document.courtDocumentId();

        if (courtDocumentId == null) {
            log.debug("courtDocumentId is null for documentTypeId={} caseIds={}",
                    documentTypeId, documentIndex.caseIds());
        }

        String defendantId = null;
        if (documentIndex.defendantIds() != null && !documentIndex.defendantIds().isEmpty()) {
            if (documentIndex.defendantIds().size() > SINGLE_DEFENDANT_COUNT) {
                log.warn("Multiple defendantIds found for caseIds={}: {}. Using first.",
                        documentIndex.caseIds(), documentIndex.defendantIds());
            }
            defendantId = documentIndex.defendantIds().get(0);
        }

        final LatestMaterialInfo latestMaterialInfo = new LatestMaterialInfo(
                documentIndex.caseIds(),
                documentTypeId,
                document.documentTypeDescription(),
                latestMaterial.id(),
                resolvedDocumentName,
                latestMaterial.uploadDateTime(),
                courtDocumentId,
                defendantId
        );

        log.info("Resolved latest material. caseIds={} documentTypeId={} materialId={} uploadedAt={}",
                documentIndex.caseIds(), documentTypeId, latestMaterial.id(), latestMaterial.uploadDateTime());

        return Optional.of(latestMaterialInfo);
    }
}
