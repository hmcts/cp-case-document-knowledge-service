package uk.gov.hmcts.cp.cdk.domain;

/** Why a {@code document_fetch_batch} row ended {@link DocumentFetchBatchStatus#FAILED} (DD-43978). */
public enum DocumentFetchFailureReason {
    /** 5xx, timeout, 429 or any other retryable error after the last retry. */
    RETRIES_EXHAUSTED,
    /** A 4xx other than 429: not retried. */
    CLIENT_ERROR_4XX
}
