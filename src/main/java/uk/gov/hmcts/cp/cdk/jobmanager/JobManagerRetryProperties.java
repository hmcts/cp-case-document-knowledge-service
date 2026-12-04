package uk.gov.hmcts.cp.cdk.jobmanager;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "cdk.jobmanager.retry")
public class JobManagerRetryProperties implements InitializingBean {

    /** DD-43978: the batch and wait tasks need at least one retry; a job at 0 remaining is never picked up. */
    private static final int MIN_BATCH_MAX_ATTEMPTS = 2;

    private RetryConfig defaultRetry = new RetryConfig();
    private RetryConfig verifyDocumentStatus = new RetryConfig();
    private RetryConfig questionsRetry = new RetryConfig();
    private RetryConfig fetchDocumentsBatch = new RetryConfig();
    private RetryConfig fetchBatchesAwait = new RetryConfig();

    @Override
    public void afterPropertiesSet() {
        requireMinAttempts("cdk.jobmanager.retry.fetch-documents-batch", fetchDocumentsBatch);
        requireMinAttempts("cdk.jobmanager.retry.fetch-batches-await", fetchBatchesAwait);
    }

    private static void requireMinAttempts(final String key, final RetryConfig config) {
        if (config.getMaxAttempts() < MIN_BATCH_MAX_ATTEMPTS) {
            throw new IllegalStateException(key + ".max-attempts must be at least " + MIN_BATCH_MAX_ATTEMPTS
                    + " but was " + config.getMaxAttempts());
        }
    }

    public RetryConfig getDefaultRetry() {
        return defaultRetry;
    }

    public void setDefaultRetry(final RetryConfig defaultRetry) {
        this.defaultRetry = defaultRetry;
    }

    public RetryConfig getVerifyDocumentStatus() {
        return verifyDocumentStatus;
    }

    public void setVerifyDocumentStatus(final RetryConfig verifyDocumentStatus) {
        this.verifyDocumentStatus = verifyDocumentStatus;
    }

    public RetryConfig getQuestionsRetry() {
        return questionsRetry;
    }

    public void setQuestionsRetry(final RetryConfig questionsRetry) {
        this.questionsRetry = questionsRetry;
    }

    public RetryConfig getFetchDocumentsBatch() {
        return fetchDocumentsBatch;
    }

    public void setFetchDocumentsBatch(final RetryConfig fetchDocumentsBatch) {
        this.fetchDocumentsBatch = fetchDocumentsBatch;
    }

    public RetryConfig getFetchBatchesAwait() {
        return fetchBatchesAwait;
    }

    public void setFetchBatchesAwait(final RetryConfig fetchBatchesAwait) {
        this.fetchBatchesAwait = fetchBatchesAwait;
    }

    public static class RetryConfig {
        private int maxAttempts = 3;
        private long delaySeconds = 20;

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(final int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getDelaySeconds() {
            return delaySeconds;
        }

        public void setDelaySeconds(final long delaySeconds) {
            this.delaySeconds = delaySeconds;
        }
    }
}
