package uk.gov.hmcts.cp.cdk.jobmanager;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * DD-43978 configuration binding (04-test-specs §3, UT-15), against the shipped
 * {@code application-cdk.yml}, as in {@code SchedulerPropertiesBindingTest}.
 */
@DisplayName("JobManagerRetryProperties / IngestionProperties binding (DD-43978)")
class JobManagerRetryPropertiesBindingTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(BindingConfig.class)
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues("spring.config.location=classpath:/application-cdk.yml");

    @Test
    @DisplayName("UT-15: shipped defaults – fetch-documents-batch 5/60, fetch-batches-await 400/30, batch dispatch off, size 50")
    void shippedDefaults() {
        contextRunner.run(context -> {
            final JobManagerRetryProperties retry = context.getBean(JobManagerRetryProperties.class);
            assertRetry(retry.getFetchDocumentsBatch(), 5, 60);
            assertRetry(retry.getFetchBatchesAwait(), 400, 30);
            final IngestionProperties ingestion = context.getBean(IngestionProperties.class);
            assertThat(ingestion.getDocumentBatchDispatch().isEnabled()).isFalse();
            assertThat(ingestion.getDocumentBatch().getSize()).isEqualTo(50);
        });
    }

    @Test
    @DisplayName("N3: max-attempts below 2 for the batch or wait task → startup fails (a job at 0 remaining is never picked up)")
    void rejectsMaxAttemptsBelowTwo() {
        contextRunner.withPropertyValues("cdk.jobmanager.retry.fetch-documents-batch.max-attempts=1")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("cdk.jobmanager.retry.fetch-documents-batch.max-attempts must be at least 2 but was 1"));
        contextRunner.withPropertyValues("cdk.jobmanager.retry.fetch-batches-await.max-attempts=0")
                .run(context -> assertThat(context).hasFailed());
    }

    private static void assertRetry(final JobManagerRetryProperties.RetryConfig config, final int maxAttempts,
                                    final long delaySeconds) {
        assertThat(config.getMaxAttempts()).isEqualTo(maxAttempts);
        assertThat(config.getDelaySeconds()).isEqualTo(delaySeconds);
    }

    @Configuration
    @EnableConfigurationProperties({JobManagerRetryProperties.class, IngestionProperties.class})
    static class BindingConfig {
    }
}
