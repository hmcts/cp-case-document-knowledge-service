package uk.gov.hmcts.cp.cdk.domain;

import java.time.LocalDate;
import java.util.UUID;

/** One case of a batch, with its nearest hearing date ({@code document_fetch_batch.cases} item). */
public record DocumentFetchBatchCase(UUID caseId, LocalDate hearingDate) {
}
