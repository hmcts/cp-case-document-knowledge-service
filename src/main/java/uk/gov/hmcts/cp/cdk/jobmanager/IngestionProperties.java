package uk.gov.hmcts.cp.cdk.jobmanager;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binds cdk.ingestion.* properties.
 */
@ConfigurationProperties(prefix = "cdk.ingestion")
public class IngestionProperties {

    private final Retry retry = new Retry();
    private final DocumentBatchDispatch documentBatchDispatch = new DocumentBatchDispatch();
    private final DocumentBatch documentBatch = new DocumentBatch();
    private int corePoolSize = 25;
    private int maxPoolSize = 30;
    private int queueCapacity = 128;

    public int getCorePoolSize() {
        return corePoolSize;
    }

    public void setCorePoolSize(final int corePoolSize) {
        this.corePoolSize = corePoolSize;
    }

    public int getMaxPoolSize() {
        return maxPoolSize;
    }

    public void setMaxPoolSize(final int maxPoolSize) {
        this.maxPoolSize = maxPoolSize;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(final int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public Retry getRetry() {
        return retry;
    }

    public DocumentBatchDispatch getDocumentBatchDispatch() {
        return documentBatchDispatch;
    }

    public DocumentBatch getDocumentBatch() {
        return documentBatch;
    }

    /** {@code cdk.ingestion.document-batch-dispatch.*} – DD-43978 nightly batch toggle. */
    public static class DocumentBatchDispatch {
        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(final boolean enabled) {
            this.enabled = enabled;
        }
    }

    /** {@code cdk.ingestion.document-batch.*} – DD-43978 batch size (case IDs per Progression call). */
    public static class DocumentBatch {
        private int size = 50;

        public int getSize() {
            return size;
        }

        public void setSize(final int size) {
            this.size = size;
        }
    }

    public static class Retry {
        private final Backoff backoff = new Backoff();
        private int maxAttempts = 10;

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(final int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public Backoff getBackoff() {
            return backoff;
        }

        public static class Backoff {
            private long initialMs = 1000;
            private long maxMs = 15_000;

            public long getInitialMs() {
                return initialMs;
            }

            public void setInitialMs(final long initialMs) {
                this.initialMs = initialMs;
            }

            public long getMaxMs() {
                return maxMs;
            }

            public void setMaxMs(final long maxMs) {
                this.maxMs = maxMs;
            }
        }
    }
}
