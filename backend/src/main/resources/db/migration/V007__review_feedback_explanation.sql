SET XACT_ABORT ON;

CREATE TABLE review_decision (
    id                        UNIQUEIDENTIFIER NOT NULL,
    tenant_id                 UNIQUEIDENTIFIER NOT NULL,
    expense_id                UNIQUEIDENTIFIER NOT NULL,
    revision_id               UNIQUEIDENTIFIER NOT NULL,
    revision_no               INT              NOT NULL,
    decision                  VARCHAR(24)      NOT NULL,
    reason                    NVARCHAR(2000)   NOT NULL,
    required_signals_json     NVARCHAR(MAX)    NOT NULL,
    acknowledged_signals_json NVARCHAR(MAX)    NOT NULL,
    observed_evidence_json    NVARCHAR(MAX)    NOT NULL,
    policy_assessment_id      UNIQUEIDENTIFIER NOT NULL,
    duplicate_assessment_id   UNIQUEIDENTIFIER NOT NULL,
    ml_assessment_id          UNIQUEIDENTIFIER NULL,
    reviewer_membership_id    UNIQUEIDENTIFIER NOT NULL,
    decided_at                DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_review_decision PRIMARY KEY (id),
    CONSTRAINT FK_review_decision_expense FOREIGN KEY (tenant_id, expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_review_decision_revision FOREIGN KEY (tenant_id, revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT FK_review_decision_policy FOREIGN KEY (tenant_id, policy_assessment_id) REFERENCES policy_assessment (tenant_id, id),
    CONSTRAINT FK_review_decision_duplicate FOREIGN KEY (tenant_id, duplicate_assessment_id) REFERENCES duplicate_assessment (tenant_id, id),
    CONSTRAINT FK_review_decision_ml FOREIGN KEY (tenant_id, ml_assessment_id) REFERENCES ml_assessment (tenant_id, id),
    CONSTRAINT FK_review_decision_reviewer FOREIGN KEY (tenant_id, reviewer_membership_id) REFERENCES membership (tenant_id, id),
    CONSTRAINT CK_review_decision_decision CHECK (decision IN ('APPROVE', 'REJECT', 'REQUEST_CLARIFICATION')),
    CONSTRAINT CK_review_decision_reason CHECK (LEN(LTRIM(RTRIM(reason))) > 0),
    CONSTRAINT CK_review_decision_ack CHECK (ISJSON(acknowledged_signals_json, ARRAY) = 1
        AND ISJSON(required_signals_json, ARRAY) = 1 AND ISJSON(observed_evidence_json, OBJECT) = 1)
);
-- At most one decision per revision (AC-06.3), independent of rowversion and the revision lock.
CREATE UNIQUE INDEX UX_review_decision_revision ON review_decision (revision_id);
CREATE INDEX IX_review_decision_expense ON review_decision (tenant_id, expense_id, decided_at);
CREATE INDEX IX_review_decision_reviewer ON review_decision (tenant_id, reviewer_membership_id, decided_at);

CREATE TABLE review_feedback (
    id                      UNIQUEIDENTIFIER NOT NULL,
    tenant_id               UNIQUEIDENTIFIER NOT NULL,
    expense_id              UNIQUEIDENTIFIER NOT NULL,
    revision_id             UNIQUEIDENTIFIER NOT NULL,
    signal_type             VARCHAR(12)      NOT NULL,
    usefulness              VARCHAR(14)      NOT NULL,
    comment                 NVARCHAR(1000)   NULL,
    policy_assessment_id    UNIQUEIDENTIFIER NULL,
    duplicate_assessment_id UNIQUEIDENTIFIER NULL,
    ml_assessment_id        UNIQUEIDENTIFIER NULL,
    model_version_id        UNIQUEIDENTIFIER NULL,
    reviewer_membership_id  UNIQUEIDENTIFIER NOT NULL,
    created_at              DATETIME2(3)     NOT NULL CONSTRAINT DF_review_feedback_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_review_feedback PRIMARY KEY (id),
    CONSTRAINT FK_review_feedback_expense FOREIGN KEY (tenant_id, expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_review_feedback_revision FOREIGN KEY (tenant_id, revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT FK_review_feedback_policy FOREIGN KEY (tenant_id, policy_assessment_id) REFERENCES policy_assessment (tenant_id, id),
    CONSTRAINT FK_review_feedback_duplicate FOREIGN KEY (tenant_id, duplicate_assessment_id) REFERENCES duplicate_assessment (tenant_id, id),
    CONSTRAINT FK_review_feedback_ml FOREIGN KEY (tenant_id, ml_assessment_id) REFERENCES ml_assessment (tenant_id, id),
    CONSTRAINT FK_review_feedback_model FOREIGN KEY (model_version_id) REFERENCES model_version (id),
    CONSTRAINT FK_review_feedback_reviewer FOREIGN KEY (tenant_id, reviewer_membership_id) REFERENCES membership (tenant_id, id),
    CONSTRAINT CK_review_feedback_enum CHECK (signal_type IN ('POLICY', 'DUPLICATE', 'ML')
        AND usefulness IN ('USEFUL', 'NOT_USEFUL', 'INCONCLUSIVE')),
    CONSTRAINT CK_review_feedback_signal CHECK (
        (CASE WHEN signal_type = 'POLICY' THEN 1 ELSE 0 END) = (CASE WHEN policy_assessment_id IS NOT NULL THEN 1 ELSE 0 END)
        AND (CASE WHEN signal_type = 'DUPLICATE' THEN 1 ELSE 0 END) = (CASE WHEN duplicate_assessment_id IS NOT NULL THEN 1 ELSE 0 END)
        AND (CASE WHEN signal_type = 'ML' THEN 1 ELSE 0 END) = (CASE WHEN ml_assessment_id IS NOT NULL THEN 1 ELSE 0 END)
        AND (model_version_id IS NULL OR signal_type = 'ML'))
);
CREATE UNIQUE INDEX UX_review_feedback_policy ON review_feedback (policy_assessment_id, reviewer_membership_id)
    WHERE policy_assessment_id IS NOT NULL;
CREATE UNIQUE INDEX UX_review_feedback_duplicate ON review_feedback (duplicate_assessment_id, reviewer_membership_id)
    WHERE duplicate_assessment_id IS NOT NULL;
CREATE UNIQUE INDEX UX_review_feedback_ml ON review_feedback (ml_assessment_id, reviewer_membership_id)
    WHERE ml_assessment_id IS NOT NULL;
CREATE INDEX IX_review_feedback_signal ON review_feedback (tenant_id, signal_type, ml_assessment_id)
    INCLUDE (usefulness, model_version_id, created_at);

CREATE TABLE explanation (
    id                         UNIQUEIDENTIFIER NOT NULL,
    tenant_id                  UNIQUEIDENTIFIER NOT NULL,
    expense_id                 UNIQUEIDENTIFIER NOT NULL,
    revision_id                UNIQUEIDENTIFIER NOT NULL,
    revision_no                INT              NOT NULL,
    status                     VARCHAR(12)      NOT NULL,
    evidence_snapshot_json     NVARCHAR(MAX)    NOT NULL,
    evidence_snapshot_hash     CHAR(64)         NOT NULL,
    prompt_version             VARCHAR(32)      NOT NULL,
    template_version           VARCHAR(32)      NOT NULL,
    prompt_sha256              CHAR(64)         NOT NULL,
    provider                   VARCHAR(16)      NOT NULL,
    model_id                   VARCHAR(100)     NULL,
    output_json                NVARCHAR(MAX)    NULL,
    validation_report_json     NVARCHAR(MAX)    NULL,
    reasons_json               NVARCHAR(MAX)    NULL,
    error_code                 VARCHAR(64)      NULL,
    latency_ms                 INT              NULL,
    input_tokens               INT              NULL,
    output_tokens              INT              NULL,
    requested_by_membership_id UNIQUEIDENTIFIER NOT NULL,
    created_at                 DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_explanation PRIMARY KEY (id),
    CONSTRAINT UQ_explanation_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_explanation_expense FOREIGN KEY (tenant_id, expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_explanation_revision FOREIGN KEY (tenant_id, revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT FK_explanation_requester FOREIGN KEY (tenant_id, requested_by_membership_id) REFERENCES membership (tenant_id, id),
    CONSTRAINT CK_explanation_status CHECK (status IN ('GENERATED', 'WITHHELD', 'UNAVAILABLE')),
    CONSTRAINT CK_explanation_provider CHECK (provider IN ('claude', 'fake', 'disabled')),
    CONSTRAINT CK_explanation_output CHECK (
        (CASE WHEN status = 'GENERATED' THEN 1 ELSE 0 END) = (CASE WHEN output_json IS NOT NULL THEN 1 ELSE 0 END)),
    CONSTRAINT CK_explanation_error CHECK (
        (CASE WHEN status = 'GENERATED' THEN 1 ELSE 0 END) = (CASE WHEN error_code IS NULL THEN 1 ELSE 0 END)),
    CONSTRAINT CK_explanation_json CHECK (ISJSON(evidence_snapshot_json, OBJECT) = 1
        AND (output_json IS NULL OR ISJSON(output_json, OBJECT) = 1)
        AND (validation_report_json IS NULL OR ISJSON(validation_report_json, OBJECT) = 1)
        AND (reasons_json IS NULL OR ISJSON(reasons_json, ARRAY) = 1))
);
CREATE INDEX IX_explanation_revision ON explanation (tenant_id, revision_id, status, created_at DESC)
    INCLUDE (evidence_snapshot_hash);
