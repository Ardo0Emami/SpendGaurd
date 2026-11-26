SET XACT_ABORT ON;

CREATE TABLE model_version (
    id                     UNIQUEIDENTIFIER NOT NULL,
    version                NVARCHAR(100)    NOT NULL,
    algorithm              VARCHAR(40)      NOT NULL,
    sha256                 CHAR(64)         NOT NULL,
    artifact_uri           NVARCHAR(500)    NOT NULL,
    feature_schema_version VARCHAR(32)      NOT NULL,
    threshold              DECIMAL(9,6)     NOT NULL,
    metadata_json          NVARCHAR(MAX)    NOT NULL,
    status                 VARCHAR(12)      NOT NULL,
    registered_at          DATETIME2(3)     NOT NULL,
    registered_by_user_id  UNIQUEIDENTIFIER NULL,
    activated_at           DATETIME2(3)     NULL,
    retired_at             DATETIME2(3)     NULL,
    activated_by_user_id   UNIQUEIDENTIFIER NULL,
    CONSTRAINT PK_model_version PRIMARY KEY (id),
    CONSTRAINT UQ_model_version_version UNIQUE (version),
    CONSTRAINT UQ_model_version_sha UNIQUE (sha256),
    CONSTRAINT CK_model_version_status CHECK (status IN ('REGISTERED', 'ACTIVE', 'RETIRED')),
    CONSTRAINT CK_model_version_sha CHECK (LEN(sha256) = 64 AND sha256 NOT LIKE '%[^0-9a-f]%'),
    CONSTRAINT CK_model_version_json CHECK (ISJSON(metadata_json, OBJECT) = 1)
);
-- Constant-valued filtered unique index: at most one ACTIVE model.
CREATE UNIQUE INDEX UX_model_version_one_active ON model_version (status) WHERE status = 'ACTIVE';

CREATE TABLE ml_assessment (
    id                     UNIQUEIDENTIFIER NOT NULL,
    tenant_id              UNIQUEIDENTIFIER NOT NULL,
    expense_id             UNIQUEIDENTIFIER NOT NULL,
    revision_id            UNIQUEIDENTIFIER NOT NULL,
    model_version_id       UNIQUEIDENTIFIER NULL,
    status                 VARCHAR(16)      NOT NULL,
    is_active              BIT              NOT NULL CONSTRAINT DF_ml_assessment_active DEFAULT 1,
    superseded_by          UNIQUEIDENTIFIER NULL,
    generation             INT              NOT NULL CONSTRAINT DF_ml_assessment_generation DEFAULT 0,
    score                  DECIMAL(9,6)     NULL,
    threshold              DECIMAL(9,6)     NULL,
    risk_level             VARCHAR(10)      NULL,
    qualifiers_json        NVARCHAR(MAX)    NULL,
    features_json          NVARCHAR(MAX)    NULL,
    feature_schema_version VARCHAR(32)      NULL,
    signals_json           NVARCHAR(MAX)    NULL,
    evidence_hash          CHAR(64)         NULL,
    latency_ms             INT              NULL,
    error_code             VARCHAR(64)      NULL,
    created_at             DATETIME2(3)     NOT NULL CONSTRAINT DF_ml_assessment_created DEFAULT SYSUTCDATETIME(),
    completed_at           DATETIME2(3)     NULL,
    row_version            ROWVERSION       NOT NULL,
    CONSTRAINT PK_ml_assessment PRIMARY KEY (id),
    CONSTRAINT UQ_ml_assessment_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_ml_assessment_expense FOREIGN KEY (tenant_id, expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_ml_assessment_revision FOREIGN KEY (tenant_id, revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT FK_ml_assessment_model FOREIGN KEY (model_version_id) REFERENCES model_version (id),
    CONSTRAINT FK_ml_assessment_superseded FOREIGN KEY (tenant_id, superseded_by) REFERENCES ml_assessment (tenant_id, id),
    CONSTRAINT CK_ml_assessment_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'UNAVAILABLE')),
    CONSTRAINT CK_ml_assessment_success CHECK (
        (CASE WHEN status = 'SUCCEEDED' THEN 1 ELSE 0 END) =
        (CASE WHEN score IS NOT NULL AND risk_level IS NOT NULL AND threshold IS NOT NULL
                   AND completed_at IS NOT NULL AND model_version_id IS NOT NULL THEN 1 ELSE 0 END)),
    CONSTRAINT CK_ml_assessment_score CHECK (score IS NULL OR score BETWEEN 0 AND 1),
    CONSTRAINT CK_ml_assessment_risk CHECK (risk_level IS NULL OR risk_level IN ('LOW', 'ELEVATED')),
    CONSTRAINT CK_ml_assessment_error CHECK (
        (CASE WHEN status IN ('FAILED', 'UNAVAILABLE') THEN 1 ELSE 0 END) = (CASE WHEN error_code IS NOT NULL THEN 1 ELSE 0 END)),
    CONSTRAINT CK_ml_assessment_json CHECK (
        (qualifiers_json IS NULL OR ISJSON(qualifiers_json, ARRAY) = 1)
        AND (features_json IS NULL OR ISJSON(features_json, OBJECT) = 1)
        AND (signals_json IS NULL OR ISJSON(signals_json, OBJECT) = 1))
);
-- D14: exactly one active assessment per revision, regardless of model.
CREATE UNIQUE INDEX UX_ml_assessment_active ON ml_assessment (revision_id) WHERE is_active = 1;
CREATE INDEX IX_ml_assessment_revision ON ml_assessment (tenant_id, revision_id, is_active)
    INCLUDE (status, score, risk_level, model_version_id);
CREATE INDEX IX_ml_assessment_monitor ON ml_assessment (tenant_id, model_version_id, completed_at)
    INCLUDE (status, score, risk_level, is_active) WHERE status = 'SUCCEEDED';
CREATE INDEX IX_ml_assessment_pending ON ml_assessment (status, created_at) WHERE status = 'PENDING';

CREATE TABLE ml_inference_attempt (
    seq                BIGINT IDENTITY(1,1) NOT NULL,
    id                 UNIQUEIDENTIFIER NOT NULL,
    tenant_id          UNIQUEIDENTIFIER NOT NULL,
    ml_assessment_id   UNIQUEIDENTIFIER NOT NULL,
    attempt_no         INT              NOT NULL,
    model_version_id   UNIQUEIDENTIFIER NULL,
    outcome            VARCHAR(16)      NOT NULL,
    http_status        SMALLINT         NULL,
    error_code         VARCHAR(64)      NULL,
    latency_ms         INT              NULL,
    service_latency_ms INT              NULL,
    correlation_id     VARCHAR(64)      NOT NULL,
    started_at         DATETIME2(3)     NOT NULL,
    finished_at        DATETIME2(3)     NULL,
    CONSTRAINT PK_ml_inference_attempt PRIMARY KEY CLUSTERED (seq),
    CONSTRAINT UQ_ml_inference_attempt_id UNIQUE (id),
    CONSTRAINT UQ_ml_attempt_no UNIQUE (ml_assessment_id, attempt_no),
    CONSTRAINT FK_ml_attempt_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_ml_attempt_assessment FOREIGN KEY (tenant_id, ml_assessment_id) REFERENCES ml_assessment (tenant_id, id),
    CONSTRAINT FK_ml_attempt_model FOREIGN KEY (model_version_id) REFERENCES model_version (id),
    CONSTRAINT CK_ml_attempt_outcome CHECK (outcome IN ('SUCCEEDED', 'TIMEOUT', 'ERROR', 'REJECTED', 'UNAVAILABLE', 'BAD_ARTIFACT')),
    CONSTRAINT CK_ml_attempt_latency CHECK (latency_ms IS NULL OR latency_ms >= 0)
);
CREATE INDEX IX_ml_attempt_model_time ON ml_inference_attempt (model_version_id, started_at)
    INCLUDE (tenant_id, outcome, latency_ms);
CREATE INDEX IX_ml_attempt_tenant_time ON ml_inference_attempt (tenant_id, started_at)
    INCLUDE (outcome, latency_ms, model_version_id);
