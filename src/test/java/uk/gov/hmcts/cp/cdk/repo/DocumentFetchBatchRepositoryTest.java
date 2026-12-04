package uk.gov.hmcts.cp.cdk.repo;

import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;

import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatch;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchCase;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchBatchStatus;
import uk.gov.hmcts.cp.cdk.domain.DocumentFetchFailureReason;
import uk.gov.hmcts.cp.cdk.domain.IdpcDocumentSummary;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * DD-43978 UT-20 (04-test-specs §3): migration applies; jsonb round-trip; conditional update hits the
 * row only while {@code PENDING}; per-run report query (design §7.5). Synthetic IDs only.
 */
@DataJpaTest
@Testcontainers
@Import(DocumentFetchBatchRepository.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DocumentFetchBatchRepositoryTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("cdk")
                    .withUsername("postgres")
                    .withPassword("postgres");

    @jakarta.annotation.Resource
    private DocumentFetchBatchRepository repository;

    @jakarta.annotation.Resource
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("UT-20: insert PENDING rows; COMPLETED/FAILED only from PENDING; jsonb round-trip; per-run report")
    void pendingRowsConditionalUpdatesAndReport() {
        final UUID runId = randomUUID();
        final OffsetDateTime startedAt = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        final UUID caseA = randomUUID();
        final UUID caseB = randomUUID();
        final UUID caseC = randomUUID();
        repository.insertPendingBatches(List.of(
                row(runId, 1, startedAt, List.of(new DocumentFetchBatchCase(caseA, LocalDate.of(2026, 12, 4)),
                        new DocumentFetchBatchCase(caseB, null))),
                row(runId, 2, startedAt, List.of(new DocumentFetchBatchCase(caseC, LocalDate.of(2026, 12, 5))))));

        final DocumentFetchBatch pending = repository.findBatch(runId, 1).orElseThrow();
        assertThat(pending.status()).isEqualTo(DocumentFetchBatchStatus.PENDING);
        assertThat(pending.batchCount()).isEqualTo(2);
        assertThat(pending.runStartedAt().toInstant()).isEqualTo(startedAt.toInstant());
        assertThat(pending.cases()).containsExactly(new DocumentFetchBatchCase(caseA, LocalDate.of(2026, 12, 4)),
                new DocumentFetchBatchCase(caseB, null));
        assertThat(pending.idpcDocuments()).isNull();

        final IdpcDocumentSummary doc = new IdpcDocumentSummary(caseA.toString(), randomUUID().toString(),
                randomUUID().toString(), randomUUID().toString(), "synthetic.pdf",
                ZonedDateTime.of(2026, 11, 4, 9, 15, 0, 0, ZoneOffset.UTC), LocalDate.of(2026, 12, 4));
        assertThat(repository.markCompleted(runId, 1, List.of(doc), 1)).isTrue();
        assertThat(repository.markCompleted(runId, 1, List.of(), 0)).as("already final").isFalse();
        assertThat(repository.markFailed(runId, 1, DocumentFetchFailureReason.CLIENT_ERROR_4XX)).isFalse();
        assertThat(repository.markFailed(runId, 2, DocumentFetchFailureReason.RETRIES_EXHAUSTED)).isTrue();

        final List<DocumentFetchBatch> rows = repository.findByRunId(runId);
        assertThat(rows).extracting(DocumentFetchBatch::batchNumber).containsExactly(1, 2);
        assertThat(rows.get(0).status()).isEqualTo(DocumentFetchBatchStatus.COMPLETED);
        assertThat(rows.get(0).casesWithIdpc()).isEqualTo(1);
        assertThat(rows.get(0).idpcDocuments()).containsExactly(doc);
        assertThat(rows.get(1).status()).isEqualTo(DocumentFetchBatchStatus.FAILED);
        assertThat(rows.get(1).failureReason()).isEqualTo(DocumentFetchFailureReason.RETRIES_EXHAUSTED);
        assertThat(rows.get(1).idpcDocuments()).isNull();

        final Map<String, Object> report = jdbc.queryForMap("""
                SELECT max(batch_count) AS batches_triggered,
                       count(*) FILTER (WHERE status = 'COMPLETED') AS completed,
                       count(*) FILTER (WHERE status = 'FAILED')    AS failed,
                       count(*) FILTER (WHERE status = 'PENDING')   AS pending,
                       sum(cases_in_batch) AS cases, sum(cases_with_idpc) AS cases_with_idpc
                  FROM document_fetch_batch WHERE run_id = ? GROUP BY run_id, run_started_at
                """, runId);
        assertThat(report).containsEntry("batches_triggered", 2).containsEntry("completed", 1L)
                .containsEntry("failed", 1L).containsEntry("pending", 0L)
                .containsEntry("cases", 3L).containsEntry("cases_with_idpc", 1L);
    }

    private static DocumentFetchBatch row(final UUID runId, final int batchNumber, final OffsetDateTime startedAt,
                                          final List<DocumentFetchBatchCase> cases) {
        return new DocumentFetchBatch(runId, batchNumber, 2, startedAt, "synthetic-request",
                DocumentFetchBatchStatus.PENDING, cases, 0, null, null);
    }
}
