SET XACT_ABORT ON;

CREATE TABLE audit_event (
    seq            BIGINT IDENTITY(1,1) NOT NULL,
    id             UNIQUEIDENTIFIER NOT NULL,
    tenant_id      UNIQUEIDENTIFIER NULL,
    actor_type     VARCHAR(8)       NOT NULL,
    actor_id       UNIQUEIDENTIFIER NULL, -- no FK: audit outlives any reference
    resource_type  VARCHAR(40)      NOT NULL,
    resource_id    UNIQUEIDENTIFIER NOT NULL,
    expense_id     UNIQUEIDENTIFIER NULL,
    revision_no    INT              NULL,
    action         VARCHAR(60)      NOT NULL,
    outcome        VARCHAR(10)      NOT NULL,
    before_json    NVARCHAR(MAX)    NULL,
    after_json     NVARCHAR(MAX)    NULL,
    details_json   NVARCHAR(MAX)    NULL,
    correlation_id VARCHAR(64)      NOT NULL,
    occurred_at    DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_audit_event PRIMARY KEY CLUSTERED (seq),
    CONSTRAINT UQ_audit_event_id UNIQUE NONCLUSTERED (id),
    CONSTRAINT FK_audit_event_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT CK_audit_event_actor CHECK (actor_type = 'SYSTEM' OR actor_id IS NOT NULL),
    CONSTRAINT CK_audit_event_enum CHECK (actor_type IN ('USER', 'SYSTEM') AND outcome IN ('SUCCESS', 'DENIED', 'CONFLICT', 'FAILURE')),
    CONSTRAINT CK_audit_event_json CHECK (
        (before_json IS NULL OR ISJSON(before_json) = 1) AND (after_json IS NULL OR ISJSON(after_json) = 1)
        AND (details_json IS NULL OR ISJSON(details_json) = 1))
);
CREATE INDEX IX_audit_resource ON audit_event (tenant_id, resource_type, resource_id, seq);
CREATE INDEX IX_audit_expense ON audit_event (tenant_id, expense_id, seq) WHERE expense_id IS NOT NULL;
CREATE INDEX IX_audit_tenant_time ON audit_event (tenant_id, occurred_at DESC) INCLUDE (action, outcome, actor_id);
CREATE INDEX IX_audit_correlation ON audit_event (correlation_id);

-- No triggers may ever be added to outbox_task: the claim statement uses UPDATE ... OUTPUT (03 section 8.2).
CREATE TABLE outbox_task (
    id              UNIQUEIDENTIFIER NOT NULL,
    tenant_id       UNIQUEIDENTIFIER NOT NULL,
    type            VARCHAR(16)      NOT NULL,
    payload_ref     UNIQUEIDENTIFIER NOT NULL, -- logical reference (ml_assessment.id for ML_SCORE), no FK
    status          VARCHAR(12)      NOT NULL,
    attempts        INT              NOT NULL CONSTRAINT DF_outbox_attempts DEFAULT 0,
    max_attempts    INT              NOT NULL CONSTRAINT DF_outbox_max_attempts DEFAULT 5,
    next_attempt_at DATETIME2(3)     NOT NULL,
    locked_until    DATETIME2(3)     NULL,
    locked_by       VARCHAR(64)      NULL,
    last_error_code VARCHAR(64)      NULL,
    idempotency_key NVARCHAR(200)    NOT NULL,
    correlation_id  VARCHAR(64)      NULL, -- originating request, restored into MDC by the worker (12 section 8.2)
    created_at      DATETIME2(3)     NOT NULL CONSTRAINT DF_outbox_created DEFAULT SYSUTCDATETIME(),
    completed_at    DATETIME2(3)     NULL,
    row_version     ROWVERSION       NOT NULL,
    CONSTRAINT PK_outbox_task PRIMARY KEY (id),
    CONSTRAINT UQ_outbox_idempotency UNIQUE (idempotency_key),
    CONSTRAINT FK_outbox_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT CK_outbox_status CHECK (status IN ('PENDING', 'IN_PROGRESS', 'DONE', 'DEAD')),
    CONSTRAINT CK_outbox_type CHECK (type IN ('ML_SCORE')),
    CONSTRAINT CK_outbox_attempts CHECK (attempts BETWEEN 0 AND max_attempts + 1)
);
CREATE INDEX IX_outbox_due ON outbox_task (status, next_attempt_at) INCLUDE (type, tenant_id, locked_until)
    WHERE status IN ('PENDING', 'IN_PROGRESS');

CREATE TABLE idempotency_record (
    id              UNIQUEIDENTIFIER NOT NULL,
    tenant_id       UNIQUEIDENTIFIER NOT NULL,
    actor_user_id   UNIQUEIDENTIFIER NOT NULL,
    operation       VARCHAR(40)      NOT NULL,
    idempotency_key NVARCHAR(128)    NOT NULL,
    request_hash    CHAR(64)         NOT NULL,
    response_status SMALLINT         NULL,
    response_body   NVARCHAR(MAX)    NULL,
    resource_type   VARCHAR(40)      NULL,
    resource_id     UNIQUEIDENTIFIER NULL,
    created_at      DATETIME2(3)     NOT NULL,
    expires_at      DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_idempotency_record PRIMARY KEY (id),
    CONSTRAINT UQ_idempotency UNIQUE (tenant_id, actor_user_id, operation, idempotency_key),
    CONSTRAINT FK_idempotency_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_idempotency_actor FOREIGN KEY (actor_user_id) REFERENCES user_account (id),
    CONSTRAINT CK_idempotency_operation CHECK (operation IN ('SUBMIT', 'ML_RETRY', 'ML_REASSESS', 'CREATE_EXPENSE')),
    CONSTRAINT CK_idempotency_expiry CHECK (expires_at > created_at),
    CONSTRAINT CK_idempotency_body CHECK (response_body IS NULL OR ISJSON(response_body, OBJECT) = 1)
);
CREATE INDEX IX_idempotency_expiry ON idempotency_record (expires_at);
