package uk.gov.hmcts.cp.cdk.clients.progression;


import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@SuppressWarnings("PMD.ImplicitFunctionalInterface")
public interface ProgressionClient {

    /**
     * Retrieves the latest court document material information for a given case.
     *
     * @param caseId The unique case identifier.
     * @return An Optional containing the latest material info, or empty if none found.
     */
    Optional<LatestMaterialInfo> getCourtDocuments(UUID caseId, String userId);

    /**
     * Retrieves the all court documents related to all defendants  material information for a given case.
     *
     * @param caseId The unique case identifier.
     * @return An List containing the  material info, or empty if none found.
     */
    List<LatestMaterialInfo> getCourtDocumentsForAllDefendants(UUID caseId, String userId);

    /**
     * DD-43978: one {@code courtdocumentsearch} call for up to N cases ({@code caseId} comma-joined, no
     * spaces, no {@code defendantId}) with {@code documentTypeId} set to the IDPC type, so Progression returns
     * only IDPC documents. Returns the latest IDPC material per (case, defendant).
     *
     * @param caseIds the batch's case IDs
     * @return latest material info per (caseIds[0], defendantId); empty if none
     */
    List<LatestMaterialInfo> getCourtDocumentsForCases(List<UUID> caseIds, String userId);

    /**
     * Retrieves a signed download URL for a given material ID.
     *
     * @param materialId The unique material identifier.
     * @return An Optional containing the download URL, or empty if not found.
     */
    Optional<String> getMaterialDownloadUrl(UUID materialId, String userId);
}
