package uk.gov.hmcts.cp.cdk.repo;

import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchCase;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchFailureReason;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;

import java.io.StringReader;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Access to {@code document_fetch_batch} (DD-43978, design §7.5). The jsonb columns are written and
 * read with jakarta.json so dates stay ISO-8601 strings.
 */
@Component
@RequiredArgsConstructor
public class DocumentFetchBatchRepository {

    private static final String RUN_ID = "runId";
    private static final String BATCH_NUMBER = "batchNumber";
    private static final String CASE_ID = "caseId";
    private static final String HEARING_DATE = "hearingDate";
    private static final String DEFENDANT_ID = "defendantId";
    private static final String COURT_DOCUMENT_ID = "courtDocumentId";
    private static final String MATERIAL_ID = "materialId";
    private static final String MATERIAL_NAME = "materialName";
    private static final String UPLOAD_DATE_TIME = "uploadDateTime";

    private static final String SELECT_COLUMNS = """
            SELECT run_id, batch_number, batch_count, run_started_at, request_id, status,
                   cases::text AS cases, cases_with_idpc, idpc_documents::text AS idpc_documents, failure_reason
              FROM document_fetch_batch
            """;

    private static final String SQL_INSERT = """
            INSERT INTO document_fetch_batch (run_id, batch_number, batch_count, run_started_at, request_id, status,
                                              cases, cases_in_batch, cases_with_idpc)
            VALUES (:runId, :batchNumber, :batchCount, :runStartedAt, :requestId, 'PENDING',
                    CAST(:cases AS jsonb), :casesInBatch, 0)
            """;

    private static final String SQL_MARK_COMPLETED = """
            UPDATE document_fetch_batch
               SET status = 'COMPLETED', idpc_documents = CAST(:idpcDocuments AS jsonb),
                   cases_with_idpc = :casesWithIdpc, updated_at = now()
             WHERE run_id = :runId AND batch_number = :batchNumber AND status = 'PENDING'
            """;

    private static final String SQL_MARK_FAILED = """
            UPDATE document_fetch_batch
               SET status = 'FAILED', failure_reason = :failureReason, updated_at = now()
             WHERE run_id = :runId AND batch_number = :batchNumber AND status = 'PENDING'
            """;

    private final NamedParameterJdbcTemplate jdbc;

    /** Inserts all {@code PENDING} rows of one run in one transaction. */
    @Transactional
    public void insertPendingBatches(final List<DocumentFetchBatch> batches) {
        final MapSqlParameterSource[] params = batches.stream()
                .map(batch -> new MapSqlParameterSource()
                        .addValue(RUN_ID, batch.runId())
                        .addValue(BATCH_NUMBER, batch.batchNumber())
                        .addValue("batchCount", batch.batchCount())
                        .addValue("runStartedAt", batch.runStartedAt())
                        .addValue("requestId", batch.requestId())
                        .addValue("cases", casesJson(batch.cases()))
                        .addValue("casesInBatch", batch.casesInBatch()))
                .toArray(MapSqlParameterSource[]::new);
        jdbc.batchUpdate(SQL_INSERT, params);
    }

    /** One row of a run. */
    public Optional<DocumentFetchBatch> findBatch(final UUID runId, final int batchNumber) {
        return jdbc.query(SELECT_COLUMNS + " WHERE run_id = :runId AND batch_number = :batchNumber",
                        key(runId, batchNumber), (rs, rowNum) -> mapRow(rs))
                .stream().findFirst();
    }

    /** All rows of a run, by batch number. */
    public List<DocumentFetchBatch> findByRunId(final UUID runId) {
        return jdbc.query(SELECT_COLUMNS + " WHERE run_id = :runId ORDER BY batch_number",
                new MapSqlParameterSource(RUN_ID, runId), (rs, rowNum) -> mapRow(rs));
    }

    /**
     * {@code PENDING → COMPLETED} with the summary. Conditional on {@code status = 'PENDING'}.
     *
     * @return true if the row was updated, false if it was already final
     */
    public boolean markCompleted(final UUID runId, final int batchNumber,
                                 final List<IdpcDocumentSummary> idpcDocuments, final int casesWithIdpc) {
        return jdbc.update(SQL_MARK_COMPLETED, key(runId, batchNumber)
                .addValue("idpcDocuments", idpcDocumentsJson(idpcDocuments))
                .addValue("casesWithIdpc", casesWithIdpc)) == 1;
    }

    /**
     * {@code PENDING → FAILED} with the reason. Conditional on {@code status = 'PENDING'}.
     *
     * @return true if the row was updated, false if it was already final
     */
    public boolean markFailed(final UUID runId, final int batchNumber, final DocumentFetchFailureReason reason) {
        return jdbc.update(SQL_MARK_FAILED, key(runId, batchNumber)
                .addValue("failureReason", reason.name())) == 1;
    }

    private static MapSqlParameterSource key(final UUID runId, final int batchNumber) {
        return new MapSqlParameterSource(RUN_ID, runId).addValue(BATCH_NUMBER, batchNumber);
    }

    private static DocumentFetchBatch mapRow(final ResultSet rs) throws SQLException {
        final String failureReason = rs.getString("failure_reason");
        return new DocumentFetchBatch(
                rs.getObject("run_id", UUID.class),
                rs.getInt("batch_number"),
                rs.getInt("batch_count"),
                rs.getObject("run_started_at", OffsetDateTime.class),
                rs.getString("request_id"),
                DocumentFetchBatchStatus.valueOf(rs.getString("status")),
                parseArray(rs.getString("cases"), DocumentFetchBatchRepository::toCase),
                rs.getInt("cases_with_idpc"),
                idpcDocuments(rs.getString("idpc_documents")),
                failureReason == null ? null : DocumentFetchFailureReason.valueOf(failureReason));
    }

    private static String casesJson(final List<DocumentFetchBatchCase> cases) {
        final JsonArrayBuilder array = Json.createArrayBuilder();
        cases.forEach(c -> {
            final JsonObjectBuilder item = Json.createObjectBuilder().add(CASE_ID, c.caseId().toString());
            addNullable(item, HEARING_DATE, c.hearingDate());
            array.add(item);
        });
        return array.build().toString();
    }

    private static String idpcDocumentsJson(final List<IdpcDocumentSummary> documents) {
        final JsonArrayBuilder array = Json.createArrayBuilder();
        documents.forEach(d -> {
            final JsonObjectBuilder item = Json.createObjectBuilder();
            addNullable(item, CASE_ID, d.caseId());
            addNullable(item, DEFENDANT_ID, d.defendantId());
            addNullable(item, COURT_DOCUMENT_ID, d.courtDocumentId());
            addNullable(item, MATERIAL_ID, d.materialId());
            addNullable(item, MATERIAL_NAME, d.materialName());
            addNullable(item, UPLOAD_DATE_TIME, d.uploadDateTime());
            addNullable(item, HEARING_DATE, d.hearingDate());
            array.add(item);
        });
        return array.build().toString();
    }

    private static void addNullable(final JsonObjectBuilder builder, final String name, final Object value) {
        if (value == null) {
            builder.addNull(name);
        } else {
            builder.add(name, value.toString());
        }
    }

    /** Null while {@code PENDING} or if {@code FAILED} (design §7.5): kept distinct from an empty array. */
    @SuppressWarnings("PMD.ReturnEmptyCollectionRatherThanNull")
    private static List<IdpcDocumentSummary> idpcDocuments(final String json) {
        return json == null ? null : parseArray(json, DocumentFetchBatchRepository::toSummary);
    }

    private static <T> List<T> parseArray(final String json, final Function<JsonObject, T> mapper) {
        try (JsonReader reader = Json.createReader(new StringReader(json))) {
            final JsonArray array = reader.readArray();
            return array.stream().map(JsonValue::asJsonObject).map(mapper).toList();
        }
    }

    private static DocumentFetchBatchCase toCase(final JsonObject item) {
        final String hearingDate = text(item, HEARING_DATE);
        return new DocumentFetchBatchCase(UUID.fromString(item.getString(CASE_ID)),
                hearingDate == null ? null : LocalDate.parse(hearingDate));
    }

    private static IdpcDocumentSummary toSummary(final JsonObject item) {
        final String uploaded = text(item, UPLOAD_DATE_TIME);
        final String hearingDate = text(item, HEARING_DATE);
        return new IdpcDocumentSummary(text(item, CASE_ID), text(item, DEFENDANT_ID), text(item, COURT_DOCUMENT_ID),
                text(item, MATERIAL_ID), text(item, MATERIAL_NAME),
                uploaded == null ? null : ZonedDateTime.parse(uploaded),
                hearingDate == null ? null : LocalDate.parse(hearingDate));
    }

    private static String text(final JsonObject item, final String name) {
        return !item.containsKey(name) || item.isNull(name) ? null : item.getString(name);
    }
}
