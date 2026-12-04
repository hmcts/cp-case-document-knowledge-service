package uk.gov.hmcts.cp.cdk.clients.progression.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import uk.gov.hmcts.cp.cdk.clients.progression.dto.CourtDocumentSearchResponse;
import uk.gov.hmcts.cp.cdk.clients.progression.dto.LatestMaterialInfo;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class ProgressionBatchDtoMapperTest {

    private final ProgressionBatchDtoMapper mapper = new ProgressionBatchDtoMapper();

    @Test
    void mapsAnyDocumentType_noTypeCheck_latestMaterialWins() {
        final ZonedDateTime now = ZonedDateTime.parse("2026-01-01T10:00:00Z");
        final CourtDocumentSearchResponse.DocumentIndex index = new CourtDocumentSearchResponse.DocumentIndex(
                List.of("case-1"),
                new CourtDocumentSearchResponse.Document("any-type", "desc", "", "court-doc-1", List.of(
                        new CourtDocumentSearchResponse.Material("m-old", now.minusDays(1)),
                        new CourtDocumentSearchResponse.Material("m-new", now))),
                List.of("def-1"));

        final Optional<LatestMaterialInfo> result = mapper.mapToLatestMaterialInfo(index);

        assertThat(result).contains(new LatestMaterialInfo(List.of("case-1"), "any-type", "desc", "m-new", "IDPC", now,
                "court-doc-1", "def-1"));
    }

    @Test
    void returnsEmpty_whenNoMaterialWithUploadDate() {
        final CourtDocumentSearchResponse.DocumentIndex index = new CourtDocumentSearchResponse.DocumentIndex(
                List.of("case-1"),
                new CourtDocumentSearchResponse.Document("any-type", "desc", "doc", "court-doc-1",
                        List.of(new CourtDocumentSearchResponse.Material("m-1", null))),
                List.of("def-1"));

        assertThat(mapper.mapToLatestMaterialInfo(index)).isEmpty();
        assertThat(mapper.mapToLatestMaterialInfo(null)).isEmpty();
    }
}
