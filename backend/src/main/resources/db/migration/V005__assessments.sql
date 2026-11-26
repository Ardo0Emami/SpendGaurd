SET XACT_ABORT ON;

CREATE TABLE policy_assessment (
    id             UNIQUEIDENTIFIER NOT NULL,
    tenant_id      UNIQUEIDENTIFIER NOT NULL,
    expense_id     UNIQUEIDENTIFIER NOT NULL,
    revision_id    UNIQUEIDENTIFIER NOT NULL,
    revision_no    INT              NOT NULL,
    overall_result VARCHAR(16)      NOT NULL,
    incomplete     BIT              NOT NULL,
    reasons_json   NVARCHAR(MAX)    NOT NULL,
    context_json   NVARCHAR(MAX)    NOT NULL,
    input_hash     CHAR(64)         NOT NULL,
    result_hash    CHAR(64)         NOT NULL,
    engine_version VARCHAR(32)      NOT NULL,
    evaluated_at   DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_policy_assessment PRIMARY KEY (id),
    CONSTRAINT UQ_policy_assessment_revision UNIQUE (revision_id),
    CONSTRAINT UQ_policy_assessment_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_policy_assessment_expense FOREIGN KEY (tenant_id, expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_policy_assessment_revision FOREIGN KEY (tenant_id, revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT CK_policy_assessment_result CHECK (overall_result IN ('COMPLIANT', 'VIOLATION', 'NOT_EVALUATED')),
    CONSTRAINT CK_policy_assessment_flags CHECK (
        (overall_result <> 'NOT_EVALUATED' OR incomplete = 1) AND (overall_result <> 'COMPLIANT' OR incomplete = 0)),
    CONSTRAINT CK_policy_assessment_reasons CHECK (ISJSON(reasons_json, ARRAY) = 1 AND ISJSON(context_json, OBJECT) = 1),
    CONSTRAINT CK_policy_assessment_ne_reason CHECK (overall_result <> 'NOT_EVALUATED' OR reasons_json <> '[]')
);
CREATE INDEX IX_policy_assessment_expense ON policy_assessment (tenant_id, expense_id, revision_no);
CREATE INDEX IX_policy_assessment_result ON policy_assessment (tenant_id, overall_result, evaluated_at);

CREATE TABLE policy_assessment_policy_version (
    tenant_id         UNIQUEIDENTIFIER NOT NULL,
    assessment_id     UNIQUEIDENTIFIER NOT NULL,
    policy_id         UNIQUEIDENTIFIER NOT NULL,
    policy_version_id UNIQUEIDENTIFIER NOT NULL,
    CONSTRAINT PK_policy_assessment_policy_version PRIMARY KEY (assessment_id, policy_id),
    CONSTRAINT FK_pa_pv_assessment FOREIGN KEY (tenant_id, assessment_id) REFERENCES policy_assessment (tenant_id, id),
    CONSTRAINT FK_pa_pv_policy FOREIGN KEY (tenant_id, policy_id) REFERENCES policy (tenant_id, id),
    CONSTRAINT FK_pa_pv_version FOREIGN KEY (tenant_id, policy_version_id) REFERENCES policy_version (tenant_id, id)
);
CREATE INDEX IX_pa_policy_version ON policy_assessment_policy_version (tenant_id, policy_version_id);

CREATE TABLE policy_assessment_rule_result (
    id                 UNIQUEIDENTIFIER NOT NULL,
    tenant_id          UNIQUEIDENTIFIER NOT NULL,
    assessment_id      UNIQUEIDENTIFIER NOT NULL,
    policy_version_id  UNIQUEIDENTIFIER NOT NULL,
    rule_id            UNIQUEIDENTIFIER NOT NULL,
    outcome            VARCHAR(20)      NOT NULL,
    evaluated_amount   DECIMAL(19,4)    NOT NULL,
    expense_currency   CHAR(3)          NOT NULL,
    limit_amount       DECIMAL(19,4)    NOT NULL,
    limit_currency     CHAR(3)          NOT NULL,
    excess_amount      DECIMAL(19,4)    NULL,
    rule_snapshot_json NVARCHAR(MAX)    NOT NULL,
    CONSTRAINT PK_policy_assessment_rule_result PRIMARY KEY (id),
    CONSTRAINT UQ_pa_rule_result UNIQUE (assessment_id, rule_id),
    CONSTRAINT FK_pa_rr_assessment FOREIGN KEY (tenant_id, assessment_id) REFERENCES policy_assessment (tenant_id, id),
    CONSTRAINT FK_pa_rr_version FOREIGN KEY (tenant_id, policy_version_id) REFERENCES policy_version (tenant_id, id),
    CONSTRAINT FK_pa_rr_rule FOREIGN KEY (tenant_id, rule_id) REFERENCES policy_rule (tenant_id, id),
    CONSTRAINT CK_pa_rule_result_outcome CHECK (outcome IN ('WITHIN_LIMIT', 'EXCEEDS_LIMIT', 'CURRENCY_MISMATCH')),
    CONSTRAINT CK_pa_rule_result_excess CHECK (
        (outcome = 'EXCEEDS_LIMIT' AND excess_amount > 0 AND excess_amount = evaluated_amount - limit_amount)
        OR (outcome <> 'EXCEEDS_LIMIT' AND excess_amount IS NULL)),
    CONSTRAINT CK_pa_rule_result_ccy CHECK (
        (CASE WHEN outcome = 'CURRENCY_MISMATCH' THEN 1 ELSE 0 END) = (CASE WHEN expense_currency <> limit_currency THEN 1 ELSE 0 END)),
    CONSTRAINT CK_pa_rule_result_json CHECK (ISJSON(rule_snapshot_json, OBJECT) = 1)
);
CREATE INDEX IX_pa_rule_result_assessment ON policy_assessment_rule_result (assessment_id);

CREATE TABLE duplicate_assessment (
    id                    UNIQUEIDENTIFIER NOT NULL,
    tenant_id             UNIQUEIDENTIFIER NOT NULL,
    expense_id            UNIQUEIDENTIFIER NOT NULL,
    revision_id           UNIQUEIDENTIFIER NOT NULL,
    status                VARCHAR(20)      NOT NULL,
    match_count           INT              NOT NULL,
    normalization_version SMALLINT         NOT NULL,
    match_key_hash        CHAR(64)         NOT NULL,
    evaluated_at          DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_duplicate_assessment PRIMARY KEY (id),
    CONSTRAINT UQ_duplicate_assessment_revision UNIQUE (revision_id),
    CONSTRAINT UQ_duplicate_assessment_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_duplicate_assessment_expense FOREIGN KEY (tenant_id, expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_duplicate_assessment_revision FOREIGN KEY (tenant_id, revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT CK_duplicate_assessment_status CHECK (status IN ('NO_MATCH', 'POSSIBLE_DUPLICATE')),
    CONSTRAINT CK_duplicate_assessment_count CHECK (
        (CASE WHEN status = 'NO_MATCH' THEN 1 ELSE 0 END) = (CASE WHEN match_count = 0 THEN 1 ELSE 0 END))
);
CREATE INDEX IX_duplicate_assessment_status ON duplicate_assessment (tenant_id, status, evaluated_at);

CREATE TABLE duplicate_match (
    id                  UNIQUEIDENTIFIER NOT NULL,
    tenant_id           UNIQUEIDENTIFIER NOT NULL,
    assessment_id       UNIQUEIDENTIFIER NOT NULL,
    expense_id          UNIQUEIDENTIFIER NOT NULL,
    matched_expense_id  UNIQUEIDENTIFIER NOT NULL,
    matched_revision_id UNIQUEIDENTIFIER NOT NULL,
    match_type          VARCHAR(16)      NOT NULL,
    similarity_score    DECIMAL(5,4)     NULL,
    CONSTRAINT PK_duplicate_match PRIMARY KEY (id),
    CONSTRAINT UQ_duplicate_match UNIQUE (assessment_id, matched_revision_id, match_type),
    CONSTRAINT FK_duplicate_match_assessment FOREIGN KEY (tenant_id, assessment_id) REFERENCES duplicate_assessment (tenant_id, id),
    CONSTRAINT FK_duplicate_match_expense FOREIGN KEY (tenant_id, matched_expense_id) REFERENCES expense (tenant_id, id),
    CONSTRAINT FK_duplicate_match_revision FOREIGN KEY (tenant_id, matched_revision_id) REFERENCES expense_revision (tenant_id, id),
    CONSTRAINT CK_duplicate_match_other CHECK (expense_id <> matched_expense_id),
    CONSTRAINT CK_duplicate_match_type CHECK (match_type IN ('EXACT_BASELINE', 'FUZZY') AND
        (CASE WHEN match_type = 'EXACT_BASELINE' THEN 1 ELSE 0 END) = (CASE WHEN similarity_score IS NULL THEN 1 ELSE 0 END))
);
CREATE INDEX IX_duplicate_match_matched ON duplicate_match (tenant_id, matched_expense_id);
