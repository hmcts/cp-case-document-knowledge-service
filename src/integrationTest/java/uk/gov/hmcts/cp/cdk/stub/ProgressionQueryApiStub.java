package uk.gov.hmcts.cp.cdk.stub;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.apache.http.HttpStatus.SC_OK;

import java.util.Arrays;
import java.util.stream.Collectors;

import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;

public class ProgressionQueryApiStub {

    private static final String COURT_DOCUMENT_SEARCH_PATH = "/progression-query-api/query/api/rest/progression/courtdocumentsearch";
    public static final String APPLICATION_JSON = "application/json";
    /** Same IDPC type id as {@code application-clients.yml} {@code doc-type-id}. */
    public static final String IDPC_DOCUMENT_TYPE_ID = "41be14e8-9df5-4b08-80b0-1e670bc80a5b";
    private static final String CASE_ID = "caseId";
    private static final String DOCUMENT_TYPE_ID = "documentTypeId";
    private static final String CONTENT_TYPE = "Content-Type";

    public static void stubGetCourtDocumentsForAllDefendantsReturnsEmpty(final String caseId) {
        stubFor(get(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .withQueryParam("caseId", equalTo(caseId))
                .willReturn(aResponse()
                        .withStatus(SC_OK)
                        .withHeader("Content-Type", APPLICATION_JSON)
                        .withBody("{\"documentIndices\":[]}")
                ));
    }

    // ----- DD-43978: batched court-document search (comma-joined caseId + documentTypeId=IDPC), priority 1 -----
    // The stubs match only when CDKS sends the IDPC documentTypeId; Progression then returns only IDPC documents.

    /** Matches a batch of exactly these two case IDs, in either order. */
    public static String batchOf(final String first, final String second) {
        return "(" + first + "," + second + "|" + second + "," + first + ")";
    }

    public static StubMapping stubCourtDocumentsForBatch(final String caseIdPattern, final int fixedDelayMs,
                                                         final String... documentIndices) {
        return stubFor(get(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .atPriority(1)
                .withQueryParam(CASE_ID, matching(caseIdPattern))
                .withQueryParam(DOCUMENT_TYPE_ID, equalTo(IDPC_DOCUMENT_TYPE_ID))
                .willReturn(aResponse()
                        .withStatus(SC_OK)
                        .withHeader(CONTENT_TYPE, APPLICATION_JSON)
                        .withFixedDelay(fixedDelayMs)
                        .withBody(searchResponse(documentIndices))));
    }

    public static StubMapping stubCourtDocumentsForBatchReturnsStatus(final String caseIdPattern, final int status) {
        return stubFor(get(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .atPriority(1)
                .withQueryParam(CASE_ID, matching(caseIdPattern))
                .withQueryParam(DOCUMENT_TYPE_ID, equalTo(IDPC_DOCUMENT_TYPE_ID))
                .willReturn(aResponse().withStatus(status)));
    }

    /** First call returns {@code firstStatus}; every later call returns the documents. */
    public static StubMapping[] stubCourtDocumentsForBatchFailsOnceThen(final String scenario, final String caseIdPattern,
                                                                        final int firstStatus, final String... documentIndices) {
        final StubMapping first = stubFor(get(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .atPriority(1)
                .inScenario(scenario)
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("recovered")
                .withQueryParam(CASE_ID, matching(caseIdPattern))
                .withQueryParam(DOCUMENT_TYPE_ID, equalTo(IDPC_DOCUMENT_TYPE_ID))
                .willReturn(aResponse().withStatus(firstStatus)));
        final StubMapping then = stubFor(get(urlPathEqualTo(COURT_DOCUMENT_SEARCH_PATH))
                .atPriority(1)
                .inScenario(scenario)
                .whenScenarioStateIs("recovered")
                .withQueryParam(CASE_ID, matching(caseIdPattern))
                .withQueryParam(DOCUMENT_TYPE_ID, equalTo(IDPC_DOCUMENT_TYPE_ID))
                .willReturn(aResponse()
                        .withStatus(SC_OK)
                        .withHeader(CONTENT_TYPE, APPLICATION_JSON)
                        .withBody(searchResponse(documentIndices))));
        return new StubMapping[]{first, then};
    }

    public static String idpcIndex(final String caseId, final String defendantId, final String courtDocumentId,
                                   final String materialId, final String uploadDateTime) {
        return documentIndex(caseId, defendantId, IDPC_DOCUMENT_TYPE_ID, courtDocumentId, materialId, uploadDateTime);
    }

    private static String documentIndex(final String caseId, final String defendantId, final String typeId,
                                        final String courtDocumentId, final String materialId, final String uploadDateTime) {
        return """
                {"caseIds":["%s"],"defendantIds":["%s"],
                 "document":{"documentTypeId":"%s","documentTypeDescription":"synthetic","name":"IDPC",
                   "courtDocumentId":"%s","materials":[{"id":"%s","uploadDateTime":"%s"}]}}"""
                .formatted(caseId, defendantId, typeId, courtDocumentId, materialId, uploadDateTime);
    }

    private static String searchResponse(final String... documentIndices) {
        return "{\"documentIndices\":[" + Arrays.stream(documentIndices).collect(Collectors.joining(",")) + "]}";
    }
}
