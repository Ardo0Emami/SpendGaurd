SET XACT_ABORT ON;

CREATE TABLE policy (
    id                 UNIQUEIDENTIFIER NOT NULL,
    tenant_id          UNIQUEIDENTIFIER NOT NULL,
    name               NVARCHAR(150)    NOT NULL,
    description        NVARCHAR(1000)   NULL,
    created_by_user_id UNIQUEIDENTIFIER NOT NULL,
    created_at         DATETIME2(3)     NOT NULL CONSTRAINT DF_policy_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_policy PRIMARY KEY (id),
    CONSTRAINT UQ_policy_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT UQ_policy_tenant_name UNIQUE (tenant_id, name),
    CONSTRAINT FK_policy_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_policy_creator FOREIGN KEY (created_by_user_id) REFERENCES user_account (id)
);

CREATE TABLE policy_version (
    id                   UNIQUEIDENTIFIER NOT NULL,
    tenant_id            UNIQUEIDENTIFIER NOT NULL,
    policy_id            UNIQUEIDENTIFIER NOT NULL,
    version_no           INT              NOT NULL,
    status               VARCHAR(16)      NOT NULL,
    effective_from       DATE             NULL,
    change_note          NVARCHAR(500)    NULL,
    created_by_user_id   UNIQUEIDENTIFIER NOT NULL,
    created_at           DATETIME2(3)     NOT NULL CONSTRAINT DF_policy_version_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)     NOT NULL CONSTRAINT DF_policy_version_updated DEFAULT SYSUTCDATETIME(),
    published_at         DATETIME2(3)     NULL,
    published_by_user_id UNIQUEIDENTIFIER NULL,
    row_version          ROWVERSION       NOT NULL,
    CONSTRAINT PK_policy_version PRIMARY KEY (id),
    CONSTRAINT UQ_policy_version_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT UQ_policy_version_no UNIQUE (policy_id, version_no),
    CONSTRAINT FK_policy_version_policy FOREIGN KEY (tenant_id, policy_id) REFERENCES policy (tenant_id, id),
    CONSTRAINT FK_policy_version_creator FOREIGN KEY (created_by_user_id) REFERENCES user_account (id),
    CONSTRAINT FK_policy_version_publisher FOREIGN KEY (published_by_user_id) REFERENCES user_account (id),
    CONSTRAINT CK_policy_version_status CHECK (status IN ('DRAFT', 'PUBLISHED')),
    CONSTRAINT CK_policy_version_published CHECK (status = 'DRAFT' OR
        (effective_from IS NOT NULL AND published_at IS NOT NULL AND published_by_user_id IS NOT NULL))
);
CREATE UNIQUE INDEX UX_policy_version_effective ON policy_version (policy_id, effective_from) WHERE status = 'PUBLISHED';
CREATE UNIQUE INDEX UX_policy_version_one_draft ON policy_version (policy_id) WHERE status = 'DRAFT';
CREATE INDEX IX_policy_version_resolve ON policy_version (tenant_id, policy_id, effective_from DESC)
    INCLUDE (id, version_no) WHERE status = 'PUBLISHED';

CREATE TABLE policy_rule (
    id                 UNIQUEIDENTIFIER NOT NULL,
    tenant_id          UNIQUEIDENTIFIER NOT NULL,
    policy_version_id  UNIQUEIDENTIFIER NOT NULL,
    sort_order         INT              NOT NULL,
    name               NVARCHAR(150)    NULL,
    category_code      VARCHAR(32)      NULL,
    country_code       CHAR(2)          NULL,
    employee_role_code VARCHAR(32)      NULL,
    org_unit_id        UNIQUEIDENTIFIER NULL,
    limit_amount       DECIMAL(19,4)    NOT NULL,
    limit_currency     CHAR(3)          NOT NULL,
    created_at         DATETIME2(3)     NOT NULL CONSTRAINT DF_policy_rule_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_policy_rule PRIMARY KEY (id),
    CONSTRAINT UQ_policy_rule_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_policy_rule_version FOREIGN KEY (tenant_id, policy_version_id) REFERENCES policy_version (tenant_id, id),
    CONSTRAINT FK_policy_rule_category FOREIGN KEY (tenant_id, category_code) REFERENCES expense_category (tenant_id, code),
    CONSTRAINT FK_policy_rule_country FOREIGN KEY (country_code) REFERENCES country (code),
    CONSTRAINT FK_policy_rule_role FOREIGN KEY (tenant_id, employee_role_code) REFERENCES employee_role (tenant_id, code),
    CONSTRAINT FK_policy_rule_org_unit FOREIGN KEY (tenant_id, org_unit_id) REFERENCES org_unit (tenant_id, id),
    CONSTRAINT FK_policy_rule_currency FOREIGN KEY (limit_currency) REFERENCES currency (code),
    CONSTRAINT CK_policy_rule_limit CHECK (limit_amount > 0),
    -- NULLs compare equal in SQL Server unique constraints: identical scope + currency in one version is rejected.
    CONSTRAINT UQ_policy_rule_definition UNIQUE (policy_version_id, category_code, country_code, employee_role_code, org_unit_id, limit_currency)
);
CREATE INDEX IX_policy_rule_version ON policy_rule (policy_version_id)
    INCLUDE (tenant_id, sort_order, name, category_code, country_code, employee_role_code, org_unit_id, limit_amount, limit_currency);
CREATE INDEX IX_policy_rule_org_unit ON policy_rule (tenant_id, org_unit_id) WHERE org_unit_id IS NOT NULL;
