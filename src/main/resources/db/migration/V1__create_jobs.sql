CREATE TABLE jobs (
    id                UUID PRIMARY KEY,
    type              VARCHAR(100)  NOT NULL,
    payload           JSONB         NOT NULL,
    status            VARCHAR(20)   NOT NULL,
    created_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    retry_count       INTEGER       NOT NULL DEFAULT 0,
    error_message     TEXT,
    next_retry_at     TIMESTAMPTZ,
    locked_by         VARCHAR(100),
    locked_at         TIMESTAMPTZ,
    version           BIGINT        NOT NULL DEFAULT 0
);

-- Supports GET /api/jobs?status=X ordered/paginated by recency.
CREATE INDEX idx_jobs_status_created_at ON jobs (status, created_at);

-- Supports the claim query: only rows that are actually eligible to be claimed.
CREATE INDEX idx_jobs_pending_claim ON jobs (created_at)
    WHERE status = 'PENDING';
