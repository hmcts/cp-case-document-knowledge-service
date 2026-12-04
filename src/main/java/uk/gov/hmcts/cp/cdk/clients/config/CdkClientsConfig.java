package uk.gov.hmcts.cp.cdk.clients.config;


import uk.gov.hmcts.cp.cdk.clients.common.CQRSClientProperties;
import uk.gov.hmcts.cp.cdk.clients.hearing.HearingClient;
import uk.gov.hmcts.cp.cdk.clients.hearing.HearingClientConfig;
import uk.gov.hmcts.cp.cdk.clients.hearing.HearingClientImpl;
import uk.gov.hmcts.cp.cdk.clients.hearing.mapper.HearingDtoMapper;
import uk.gov.hmcts.cp.cdk.clients.progression.ProgressionClient;
import uk.gov.hmcts.cp.cdk.clients.progression.ProgressionClientConfig;
import uk.gov.hmcts.cp.cdk.clients.progression.ProgressionClientImpl;
import uk.gov.hmcts.cp.cdk.clients.progression.mapper.ProgressionBatchDtoMapper;
import uk.gov.hmcts.cp.cdk.clients.progression.mapper.ProgressionDtoMapper;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;


@Configuration
@EnableConfigurationProperties({
        CQRSClientProperties.class,
        HearingClientConfig.class,
        ProgressionClientConfig.class
})
public class CdkClientsConfig {

    @Bean
    public HearingClient hearingClient(@Qualifier("cqrsRestClient") final RestClient restClient,
                                       final CQRSClientProperties cqrsClientProperties,
                                       final HearingClientConfig hearingProps,
                                       final HearingDtoMapper mapper) {
        return new HearingClientImpl(restClient, cqrsClientProperties, hearingProps, mapper);
    }


    @Bean
    public ProgressionClient progressionClient(@Qualifier("cqrsRestClient") final RestClient restClient,
                                               final CQRSClientProperties cqrsClientProperties,
                                               final ProgressionClientConfig props,
                                               final ProgressionDtoMapper mapper,
                                               final ProgressionBatchDtoMapper batchMapper) {
        return new ProgressionClientImpl(restClient, cqrsClientProperties, props, mapper, batchMapper);
    }
}