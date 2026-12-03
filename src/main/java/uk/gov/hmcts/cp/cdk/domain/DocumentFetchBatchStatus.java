package uk.gov.hmcts.cp.cdk.domain;

/** Status of one {@code document_fetch_batch} row (DD-43978). */
public enum DocumentFetchBatchStatus {
    PENDING,
    COMPLETED,
    FAILED
}
