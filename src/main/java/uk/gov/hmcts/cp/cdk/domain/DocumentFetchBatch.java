package uk.gov.hmcts.cp.cdk.domain;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * One {@code document_fetch_batch} row (design §7.5). All batches of one nightly run share
 * {@code runId}, {@code batchCount} and {@code runStartedAt}.
 */
public record DocumentFetchBatch(
        UUID runId,
        int batchNumber,
        int batchCount,
        OffsetDateTime runStartedAt,
        String requestId,
        DocumentFetchBatchStatus status,
        List<DocumentFetchBatchCase> cases,
        int casesWithIdpc,
        List<IdpcDocumentSummary> idpcDocuments,
        DocumentFetchFailureReason failureReason
) {
    public int casesInBatch() {
        return cases == null ? 0 : cases.size();
    }
}
