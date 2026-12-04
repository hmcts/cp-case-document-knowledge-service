package uk.gov.hmcts.cp.cdk.clients.progression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import uk.gov.hmcts.cp.cdk.clients.common.CQRSClientProperties;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.CourtDocumentSearchResponse;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.UrlResponse;
import uk.gov.hmcts.cp.cdk.clients.progression.mapper.ProgressionBatchDtoMapper;
import uk.gov.hmcts.cp.cdk.clients.progression.mapper.ProgressionDtoMapper;

import java.net.URI;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class ProgressionClientImplTest {
    @Mock
    private RestClient restClient;
    @Mock
    private ProgressionDtoMapper mapper;
    @Mock
    private ProgressionBatchDtoMapper batchMapper;
    @Mock
    private CQRSClientProperties rootProps;
    @Mock
    private CQRSClientProperties.Headers headers;
    @Mock
    private ProgressionClientConfig props;

    @Mock
    private RestClient.RequestHeadersUriSpec uriSpec;
    @Mock
    private RestClient.RequestHeadersSpec headersSpec;
    @Mock
    private RestClient.ResponseSpec responseSpec;

    private ProgressionClientImpl client;

    private final String cppuidHeader = "cppuid";
    private final String courtDocsPath = "/court-docs";
    private final String materialPath = "/materials/{materialId}";
    private final String idpcTypeId = "00000000-0000-0000-0000-0000000001dc";

    @BeforeEach
    void setUp() {
        when(rootProps.headers()).thenReturn(headers);
        when(headers.cjsCppuid()).thenReturn(cppuidHeader);

        when(props.courtDocsPath()).thenReturn(courtDocsPath);
        when(props.materialContentPath()).thenReturn(materialPath);
        when(props.docTypeId()).thenReturn(idpcTypeId);

        when(props.acceptForCourtDocSearch()).thenReturn("json");
        when(props.acceptForMaterialContent()).thenReturn("json");

        client = new ProgressionClientImpl(restClient, rootProps, props, mapper, batchMapper);
    }

    @Test
    void shouldReturnEmpty_whenNoDocuments() {
        final CourtDocumentSearchResponse response = mock(CourtDocumentSearchResponse.class);
        when(response.documentIndices()).thenReturn(List.of());
        mockRestClient();
        when(responseSpec.body(CourtDocumentSearchResponse.class)).thenReturn(response);

        final Optional<LatestMaterialInfo> result = client.getCourtDocuments(UUID.randomUUID(), "user");

        assertThat(result.isEmpty()).isTrue();
    }

    @Test
    void shouldReturnLatestDocument_whenMultipleExist() {
        final UUID caseId = UUID.randomUUID();
        final CourtDocumentSearchResponse response = mock(CourtDocumentSearchResponse.class);

        final CourtDocumentSearchResponse.Document document = mock(CourtDocumentSearchResponse.Document.class);
        final CourtDocumentSearchResponse.Document document2 = mock(CourtDocumentSearchResponse.Document.class);
        final CourtDocumentSearchResponse.DocumentIndex documentIndex1 = new CourtDocumentSearchResponse.DocumentIndex(List.of(), document, List.of());
        final CourtDocumentSearchResponse.DocumentIndex documentIndex2 = new CourtDocumentSearchResponse.DocumentIndex(List.of(), document2, List.of());
        when(response.documentIndices()).thenReturn(List.of(documentIndex1, documentIndex2));

        final LatestMaterialInfo older = mock(LatestMaterialInfo.class);
        final LatestMaterialInfo newer = mock(LatestMaterialInfo.class);

        when(older.uploadDateTime()).thenReturn(ZonedDateTime.now(ZoneId.of("UTC")).minusDays(1));
        when(newer.uploadDateTime()).thenReturn(ZonedDateTime.now(ZoneId.of("UTC")));
        when(mapper.mapToLatestMaterialInfo(documentIndex1)).thenReturn(Optional.of(older));
        when(mapper.mapToLatestMaterialInfo(documentIndex2)).thenReturn(Optional.of(newer));

        mockRestClient();
        when(responseSpec.body(CourtDocumentSearchResponse.class)).thenReturn(response);

        final Optional<LatestMaterialInfo> result = client.getCourtDocuments(caseId, "user");

        assertThat(result.isPresent()).isTrue();
        assertThat(result.get()).isEqualTo(newer);
    }

    @Test
    void shouldReturnEmpty_whenResponseNull() {
        mockRestClient();
        when(responseSpec.body(CourtDocumentSearchResponse.class)).thenReturn(null);

        final Optional<LatestMaterialInfo> result = client.getCourtDocuments(UUID.randomUUID(), "user");

        assertThat(result.isEmpty()).isTrue();
    }

    @Test
    void shouldReturnUrl_whenValidResponse() {
        final UrlResponse response = mock(UrlResponse.class);
        when(response.url()).thenReturn("http://download");
        mockRestClient();
        when(responseSpec.body(UrlResponse.class)).thenReturn(response);

        final Optional<String> result = client.getMaterialDownloadUrl(UUID.randomUUID(), "user");

        assertThat(result.isPresent()).isTrue();
        assertThat(result.get()).isEqualTo("http://download");
    }

    @Test
    void shouldReturnEmpty_whenUrlBlank() {
        final UrlResponse response = mock(UrlResponse.class);
        when(response.url()).thenReturn("   ");
        mockRestClient();
        when(responseSpec.body(UrlResponse.class)).thenReturn(response);

        final Optional<String> result =
                client.getMaterialDownloadUrl(UUID.randomUUID(), "user");

        assertThat(result.isEmpty()).isTrue();
    }

    @Test
    void shouldReturnEmptyList_whenNoDocs() {
        final CourtDocumentSearchResponse response = mock(CourtDocumentSearchResponse.class);
        when(response.documentIndices()).thenReturn(List.of());
        mockRestClient();
        when(responseSpec.body(CourtDocumentSearchResponse.class)).thenReturn(response);

        final List<LatestMaterialInfo> result = client.getCourtDocumentsForAllDefendants(UUID.randomUUID(), "user");

        assertThat(result.isEmpty()).isTrue();
    }

    @Test
    void shouldReturnOnePerDefendant_withLatestUpload() {
        final CourtDocumentSearchResponse response = mock(CourtDocumentSearchResponse.class);
        final CourtDocumentSearchResponse.Document document = mock(CourtDocumentSearchResponse.Document.class);
        final CourtDocumentSearchResponse.Document document2 = mock(CourtDocumentSearchResponse.Document.class);
        final CourtDocumentSearchResponse.DocumentIndex documentIndex1 = new CourtDocumentSearchResponse.DocumentIndex(List.of(), document, List.of());
        final CourtDocumentSearchResponse.DocumentIndex documentIndex2 = new CourtDocumentSearchResponse.DocumentIndex(List.of(), document2, List.of());
        when(response.documentIndices()).thenReturn(List.of(documentIndex1, documentIndex2));

        final LatestMaterialInfo d1_old = mock(LatestMaterialInfo.class);
        final LatestMaterialInfo d1_new = mock(LatestMaterialInfo.class);

        when(d1_old.defendantId()).thenReturn("D1");
        when(d1_new.defendantId()).thenReturn("D1");

        when(d1_old.uploadDateTime()).thenReturn(ZonedDateTime.now().minusDays(1));
        when(d1_new.uploadDateTime()).thenReturn(ZonedDateTime.now());
        when(mapper.mapToLatestMaterialInfo(documentIndex1)).thenReturn(Optional.of(d1_old));
        when(mapper.mapToLatestMaterialInfo(documentIndex2)).thenReturn(Optional.of(d1_new));

        mockRestClient();
        when(responseSpec.body(CourtDocumentSearchResponse.class)).thenReturn(response);

        final List<LatestMaterialInfo> result = client.getCourtDocumentsForAllDefendants(UUID.randomUUID(), "user");

        assertThat(result.size()).isEqualTo(1);
        assertThat(result.get(0)).isEqualTo(d1_new);
    }

    // ----- DD-43978: getCourtDocumentsForCases (04-test-specs §3, UT-03) -----

    @Test
    void getCourtDocumentsForCases_oneCommaJoinedCallWithIdpcTypeFilter_keepsLatestPerCaseAndDefendant() {
        final String caseA = "00000000-0000-0000-0000-00000000000a";
        final String caseB = "00000000-0000-0000-0000-00000000000b";
        final ZonedDateTime now = ZonedDateTime.now(ZoneId.of("UTC"));

        final LatestMaterialInfo aD1Old = material(caseA, "D1", "m-a-d1-old", now.minusDays(1));
        final LatestMaterialInfo aD1New = material(caseA, "D1", "m-a-d1-new", now);
        final LatestMaterialInfo aD2 = material(caseA, "D2", "m-a-d2", now);
        final LatestMaterialInfo bD1 = material(caseB, "D1", "m-b-d1", now.minusDays(2)); // same defendant ID, other case

        final List<CourtDocumentSearchResponse.DocumentIndex> indices = Stream.generate(() ->
                new CourtDocumentSearchResponse.DocumentIndex(List.of(), mock(CourtDocumentSearchResponse.Document.class), List.of()))
                .limit(5).toList();
        when(batchMapper.mapToLatestMaterialInfo(indices.get(0))).thenReturn(Optional.of(aD1Old));
        when(batchMapper.mapToLatestMaterialInfo(indices.get(1))).thenReturn(Optional.of(aD1New));
        when(batchMapper.mapToLatestMaterialInfo(indices.get(2))).thenReturn(Optional.of(aD2));
        when(batchMapper.mapToLatestMaterialInfo(indices.get(3))).thenReturn(Optional.of(bD1));
        when(batchMapper.mapToLatestMaterialInfo(indices.get(4))).thenReturn(Optional.empty()); // no material
        final CourtDocumentSearchResponse response = mock(CourtDocumentSearchResponse.class);
        when(response.documentIndices()).thenReturn(indices);
        mockRestClient();
        when(responseSpec.body(CourtDocumentSearchResponse.class)).thenReturn(response);

        final List<LatestMaterialInfo> result =
                client.getCourtDocumentsForCases(List.of(UUID.fromString(caseA), UUID.fromString(caseB)), "user");

        final ArgumentCaptor<URI> uri = ArgumentCaptor.forClass(URI.class);
        verify(uriSpec, times(1)).uri(uri.capture());
        assertThat(uri.getValue().getPath()).isEqualTo(courtDocsPath);
        assertThat(uri.getValue().getRawQuery()).isEqualTo("caseId=" + caseA + "," + caseB + "&documentTypeId=" + idpcTypeId);
        assertThat(uri.getValue().toString()).doesNotContain("%20", "%2C", "defendantId");
        verify(uriSpec).header(cppuidHeader, "user");
        verify(uriSpec).header(HttpHeaders.ACCEPT, "json");
        assertThat(result).containsExactlyInAnyOrder(aD1New, aD2, bD1);
        verifyNoInteractions(mapper);
    }

    private static LatestMaterialInfo material(final String caseId, final String defendantId, final String materialId,
                                               final ZonedDateTime uploaded) {
        return new LatestMaterialInfo(List.of(caseId), "idpc-type", "IDPC", materialId, "IDPC", uploaded,
                "court-doc-" + materialId, defendantId);
    }

    private void mockRestClient() {
        doReturn(uriSpec).when(restClient).get();
        when(uriSpec.uri(any(URI.class))).thenReturn(uriSpec);
        when(uriSpec.header(any(), any())).thenReturn(uriSpec);
        when(uriSpec.header(any(), any())).thenReturn(uriSpec);
        when(uriSpec.retrieve()).thenReturn(responseSpec);
    }

}
