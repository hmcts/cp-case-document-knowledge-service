package uk.gov.hmcts.cp.cdk.domain;

import java.time.LocalDate;
import java.time.ZonedDateTime;

/**
 * One new IDPC, per (case, defendant), found by a {@code FETCH_DOCUMENTS_BATCH} task
 * ({@code document_fetch_batch.idpc_documents} item, design §7.5). IDs plus the material file label only.
 */
public record IdpcDocumentSummary(
        String caseId,
        String defendantId,
        String courtDocumentId,
        String materialId,
        String materialName,
        ZonedDateTime uploadDateTime,
        LocalDate hearingDate
) {
}
