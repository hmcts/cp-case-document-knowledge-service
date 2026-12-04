package uk.gov.hmcts.cp.cdk.scheduler;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.configureFor;
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.cdk.stub.HearingQueryApiStub.stubGetHearingCasesForDayReturnsCases;
import static uk.gov.hmcts.cp.cdk.stub.ProgressionQueryApiStub.batchOf;
import static uk.gov.hmcts.cp.cdk.stub.ProgressionQueryApiStub.IDPC_DOCUMENT_TYPE_ID;
import static uk.gov.hmcts.cp.cdk.stub.ProgressionQueryApiStub.idpcIndex;
import static uk.gov.hmcts.cp.cdk.stub.ProgressionQueryApiStub.stubCourtDocumentsForBatch;
import static uk.gov.hmcts.cp.cdk.stub.ProgressionQueryApiStub.stubCourtDocumentsForBatchFailsOnceThen;
import static uk.gov.hmcts.cp.cdk.stub.ProgressionQueryApiStub.stubCourtDocumentsForBatchReturnsStatus;

import uk.gov.hmcts.cp.cdk.testsupport.AbstractHttpLiveTest;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * DD-43978 — nightly batch fetch + wait task, toggle on (04-test-specs §2, IT-01 … IT-03).
 * Runs in the main integration run ({@code CP_CDK_INGESTION_DOCUMENT_BATCH_DISPATCH_ENABLED=true},
 * batch size 2, retries 2 × 3 s and 20 × 3 s). Scheduler seam: a configuration row plus a hearing stub
 * listing four synthetic cases → two batches {A, B} and {C, D}. All IDs are random, synthetic UUIDs.
 */
@DisplayName("Nightly discovery – batch fetch + wait task (DD-43978, toggle on)")
class NightlyDiscoverySchedulerBatchDispatchLiveTest extends AbstractHttpLiveTest {

    private static final String COURT_DOCUMENT_SEARCH_PATH = "/progression-query-api/query/api/rest/progression/courtdocumentsearch";
    private static final String MATERIAL_CONTENT_PATH = "/progression-query-api/query/api/rest/progression/material/%s/content";
    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(150);
    private static final Duration POLL = Duration.ofSeconds(2);
    private static final String UPLOADED = "2026-11-30T10:00:00Z";
    private static final String COMPLETED = "COMPLETED";
    private static final String PENDING = "PENDING";

    private final String caseA = randomUUID().toString();
    private final String caseB = randomUUID().toString();
    private final String caseC = randomUUID().toString();
    private final String caseD = randomUUID().toString();
    private final String materialA = randomUUID().toString();
    private final String materialB = randomUUID().toString();
    private final String materialD = randomUUID().toString();
    private final UUID configurationId = randomUUID();
    private final List<StubMapping> stubs = new ArrayList<>();
    private boolean configurationActive;

    @BeforeEach
    void seedConfigurationAndHearing() throws SQLException {
        configureFor("localhost", 8089);
        final UUID courtCentreId = randomUUID();
        final UUID roomId = randomUUID();
        insertDiscoverySchedulerConfiguration(configurationId, courtCentreId, roomId);
        configurationActive = true;
        stubs.add(stubGetHearingCasesForDayReturnsCases(courtCentreId.toString(), roomId.toString(),
                List.of(caseA, caseB, caseC, caseD)));
    }

    @AfterEach
    void cleanUp() throws SQLException {
        stopFurtherRuns();
        stubs.forEach(WireMock::removeStub);
    }

    @Test
    @DisplayName("IT-01: two batches; placeholder + RETRIEVE only for IDPC cases (A, D), only after both batches are COMPLETED")
    void twoBatches_handOverOnlyIdpcCases_afterAllCompleted() throws SQLException {
        stubs.add(stubCourtDocumentsForBatch(batchOf(caseA, caseB), 0,
                // documentTypeId=IDPC is sent, so Progression returns nothing for B (it has no IDPC)
                idpcIndex(caseA, randomUUID().toString(), randomUUID().toString(), materialA, UPLOADED)));
        stubs.add(stubCourtDocumentsForBatch(batchOf(caseC, caseD), 10_000,
                idpcIndex(caseD, randomUUID().toString(), randomUUID().toString(), materialD, UPLOADED)));

        final UUID runId = awaitRun();
        stopFurtherRuns();
        assertThat(batchStatuses(runId)).hasSize(2);
        assertThat(batchCounts(runId)).containsOnly(2);

        // batch {A, B} finishes first; batch {C, D} is still held by the 10 s delay
        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(Duration.ofMillis(500))
                .until(() -> COMPLETED.equals(batchStatus(runId, batchNumberOf(runId, caseA))));
        if (PENDING.equals(batchStatus(runId, batchNumberOf(runId, caseD)))) {
            assertThat(caseDocumentCount(caseA)).as("no placeholder for A before every batch is COMPLETED").isZero();
            assertThat(materialRequests(materialA)).as("no RETRIEVE for A before hand-over").isZero();
        }
        assertThat(casesWithIdpc(runId, batchNumberOf(runId, caseA))).isEqualTo(1);

        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL)
                .until(() -> caseDocumentCount(caseA) == 1 && caseDocumentCount(caseD) == 1);
        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL)
                .until(() -> materialRequests(materialA) > 0 && materialRequests(materialD) > 0);

        assertThat(batchStatuses(runId)).containsOnly(COMPLETED);
        assertThat(caseDocumentCount(caseB)).isZero();
        assertThat(caseDocumentCount(caseC)).isZero();
        assertThat(materialRequests(materialB)).isZero();
        assertThat(findAll(getRequestedFor(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .withQueryParam("caseId", matching(batchOf(caseA, caseB) + "|" + batchOf(caseC, caseD)))))
                .isNotEmpty()
                .allSatisfy(r -> {
                    assertThat(r.getQueryParams()).doesNotContainKey("defendantId");
                    assertThat(r.queryParameter("documentTypeId").values()).containsExactly(IDPC_DOCUMENT_TYPE_ID);
                    assertThat(r.getHeader("CJSCPPUID")).isNotBlank();
                });
    }

    @Test
    @DisplayName("IT-02: one batch gets a 4xx → FAILED CLIENT_ERROR_4XX, no retry, nothing created for the whole run")
    void clientErrorInOneBatch_noRetrievalForWholeRun() throws SQLException {
        stubs.add(stubCourtDocumentsForBatch(batchOf(caseA, caseB), 0,
                idpcIndex(caseA, randomUUID().toString(), randomUUID().toString(), materialA, UPLOADED)));
        stubs.add(stubCourtDocumentsForBatchReturnsStatus(batchOf(caseC, caseD), 400));

        final UUID runId = awaitRun();
        stopFurtherRuns();

        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL)
                .until(() -> !batchStatuses(runId).contains(PENDING));
        final int failedBatch = batchNumberOf(runId, caseC);
        assertThat(batchStatus(runId, failedBatch)).isEqualTo("FAILED");
        assertThat(failureReason(runId, failedBatch)).isEqualTo("CLIENT_ERROR_4XX");
        assertThat(batchStatus(runId, batchNumberOf(runId, caseA))).isEqualTo(COMPLETED);

        // wait job finished: give it the hand-over window (it checks every 3 s in compose), then assert nothing happened
        Awaitility.await().pollDelay(Duration.ofSeconds(15)).atMost(Duration.ofSeconds(20)).until(() -> true);
        assertThat(batchSearchRequests(caseC, caseD)).as("4xx is not retried").isEqualTo(1);
        assertThat(caseDocumentCount(caseA)).as("whole run fails: no placeholder for A").isZero();
        assertThat(materialRequests(materialA)).as("whole run fails: no RETRIEVE for A").isZero();
    }

    @Test
    @DisplayName("IT-03: 500 then 200 → batch retried, both batches COMPLETED, RETRIEVE for A and D")
    void serverErrorThenOk_batchRetried_thenHandedOver() throws SQLException {
        stubs.add(stubCourtDocumentsForBatch(batchOf(caseA, caseB), 0,
                idpcIndex(caseA, randomUUID().toString(), randomUUID().toString(), materialA, UPLOADED)));
        stubs.addAll(List.of(stubCourtDocumentsForBatchFailsOnceThen("dd43978-it03-" + configurationId,
                batchOf(caseC, caseD), 500,
                idpcIndex(caseD, randomUUID().toString(), randomUUID().toString(), materialD, UPLOADED))));

        final UUID runId = awaitRun();
        stopFurtherRuns();

        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL)
                .until(() -> caseDocumentCount(caseA) == 1 && caseDocumentCount(caseD) == 1);
        assertThat(batchStatuses(runId)).containsOnly(COMPLETED);
        assertThat(batchSearchRequests(caseC, caseD)).as("one 500, then one 200").isEqualTo(2);
        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL)
                .until(() -> materialRequests(materialA) > 0 && materialRequests(materialD) > 0);
    }

    @Test
    @DisplayName("IT-04: a batch always gets a 500 → after max-attempts (2 in compose) FAILED RETRIES_EXHAUSTED; nothing created for the whole run")
    void serverErrorEveryAttempt_retriesExhausted_noRetrievalForWholeRun() throws SQLException {
        stubs.add(stubCourtDocumentsForBatch(batchOf(caseA, caseB), 0,
                idpcIndex(caseA, randomUUID().toString(), randomUUID().toString(), materialA, UPLOADED)));
        stubs.add(stubCourtDocumentsForBatchReturnsStatus(batchOf(caseC, caseD), 500));

        final UUID runId = awaitRun();
        stopFurtherRuns();

        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL)
                .until(() -> !batchStatuses(runId).contains(PENDING));
        final int failedBatch = batchNumberOf(runId, caseC);
        assertThat(batchStatus(runId, failedBatch)).isEqualTo("FAILED");
        assertThat(failureReason(runId, failedBatch)).isEqualTo("RETRIES_EXHAUSTED");
        assertThat(batchSearchRequests(caseC, caseD)).as("max-attempts=2: two calls, the second is the last").isEqualTo(2);

        Awaitility.await().pollDelay(Duration.ofSeconds(15)).atMost(Duration.ofSeconds(20)).until(() -> true);
        assertThat(caseDocumentCount(caseA)).as("whole run fails: no placeholder for A").isZero();
        assertThat(materialRequests(materialA)).as("whole run fails: no RETRIEVE for A").isZero();
    }

    // ----- helpers -----

    /** The first run whose batches hold case A (the cron fires every 30 s). */
    private UUID awaitRun() throws SQLException {
        Awaitility.await().atMost(RUN_TIMEOUT).pollInterval(POLL).until(() -> firstRunId() != null);
        return firstRunId();
    }

    private void stopFurtherRuns() throws SQLException {
        if (configurationActive) {
            deleteDiscoverySchedulerConfiguration(configurationId);
            configurationActive = false;
        }
    }

    private UUID firstRunId() throws SQLException {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT run_id FROM document_fetch_batch WHERE cases @> ?::jsonb ORDER BY run_started_at LIMIT 1")) {
            ps.setString(1, "[{\"caseId\":\"" + caseA + "\"}]");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    private int batchNumberOf(final UUID runId, final String caseId) throws SQLException {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT batch_number FROM document_fetch_batch WHERE run_id = ? AND cases @> ?::jsonb")) {
            ps.setObject(1, runId);
            ps.setString(2, "[{\"caseId\":\"" + caseId + "\"}]");
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AssertionError("case " + caseId + " is in no batch of run " + runId);
                }
                return rs.getInt(1);
            }
        }
    }

    private List<String> batchStatuses(final UUID runId) throws SQLException {
        return column(runId, "status");
    }

    private List<Integer> batchCounts(final UUID runId) throws SQLException {
        return column(runId, "batch_count").stream().map(Integer::valueOf).toList();
    }

    private List<String> column(final UUID runId, final String column) throws SQLException {
        final List<String> values = new ArrayList<>();
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT " + column + " FROM document_fetch_batch WHERE run_id = ? ORDER BY batch_number")) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    values.add(rs.getString(1));
                }
            }
        }
        return values;
    }

    private String batchStatus(final UUID runId, final int batchNumber) throws SQLException {
        return singleValue(runId, batchNumber, "status");
    }

    private String failureReason(final UUID runId, final int batchNumber) throws SQLException {
        return singleValue(runId, batchNumber, "failure_reason");
    }

    private int casesWithIdpc(final UUID runId, final int batchNumber) throws SQLException {
        return Integer.parseInt(singleValue(runId, batchNumber, "cases_with_idpc"));
    }

    private String singleValue(final UUID runId, final int batchNumber, final String column) throws SQLException {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT " + column + " FROM document_fetch_batch WHERE run_id = ? AND batch_number = ?")) {
            ps.setObject(1, runId);
            ps.setInt(2, batchNumber);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private int caseDocumentCount(final String caseId) throws SQLException {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM case_documents WHERE case_id = ?")) {
            ps.setObject(1, UUID.fromString(caseId));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private int materialRequests(final String materialId) {
        return findAll(getRequestedFor(urlPathMatching(MATERIAL_CONTENT_PATH.formatted(materialId)))).size();
    }

    private int batchSearchRequests(final String first, final String second) {
        return findAll(getRequestedFor(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .withQueryParam("caseId", matching(batchOf(first, second)))
                .withQueryParam("defendantId", absent())).size();
    }

    private void insertDiscoverySchedulerConfiguration(final UUID id, final UUID courtCentreId,
                                                        final UUID courtRoomId) throws SQLException {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO discovery_scheduler_configuration "
                     + "(id, court_centre_id, court_room_id, uploaded_date, version, is_active, created_at, updated_at) "
                     + "VALUES (?, ?, ?, ?, ?, ?, NOW(), NOW())")) {
            ps.setObject(1, id);
            ps.setObject(2, courtCentreId);
            ps.setObject(3, courtRoomId);
            ps.setDate(4, Date.valueOf(LocalDate.now()));
            ps.setInt(5, 1);
            ps.setBoolean(6, true);
            ps.executeUpdate();
        }
    }

    private void deleteDiscoverySchedulerConfiguration(final UUID id) throws SQLException {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM discovery_scheduler_configuration WHERE id = ?")) {
            ps.setObject(1, id);
            ps.executeUpdate();
        }
    }
}
