-- ----------------------------------------------------------------------------
-- DD-43978: nightly batch document fetch.
-- One row per FETCH_DOCUMENTS_BATCH job; all batches of one nightly run share
-- run_id and repeat batch_count / run_started_at, so a run is visible in one
-- query (batches triggered, completed, failed, cases with an IDPC).
-- Rows hold IDs, dates and the IDPC file label only: no names, URNs or content.
-- No purge in DD-43978 (retention open with information assurance).
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS document_fetch_batch (
    run_id          UUID        NOT NULL,
    batch_number    INTEGER     NOT NULL,
    batch_count     INTEGER     NOT NULL,
    run_started_at  TIMESTAMPTZ NOT NULL,
    request_id      VARCHAR(64),
    status          VARCHAR(16) NOT NULL,
    cases           JSONB       NOT NULL,
    cases_in_batch  INTEGER     NOT NULL,
    cases_with_idpc INTEGER     NOT NULL DEFAULT 0,
    idpc_documents  JSONB,
    failure_reason  VARCHAR(32),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_document_fetch_batch PRIMARY KEY (run_id, batch_number),
    CONSTRAINT chk_dfb_status CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED')),
    CONSTRAINT chk_dfb_failure_reason
        CHECK (failure_reason IS NULL OR failure_reason IN ('RETRIES_EXHAUSTED', 'CLIENT_ERROR_4XX'))
);

CREATE INDEX IF NOT EXISTS idx_dfb_run_status
    ON document_fetch_batch (run_id, status);

COMMENT ON TABLE document_fetch_batch IS
'DD-43978: one row per nightly FETCH_DOCUMENTS_BATCH job; all rows of a run share run_id. Read by AWAIT_DOCUMENT_FETCH_BATCHES.';
COMMENT ON COLUMN document_fetch_batch.cases IS
'The cases of the batch: [{"caseId": uuid, "hearingDate": date}].';
COMMENT ON COLUMN document_fetch_batch.idpc_documents IS
'New IDPCs found, one item per (case, defendant); empty array if none; null while PENDING or if FAILED.';
COMMENT ON COLUMN document_fetch_batch.failure_reason IS
'RETRIES_EXHAUSTED or CLIENT_ERROR_4XX; never the response body.';
