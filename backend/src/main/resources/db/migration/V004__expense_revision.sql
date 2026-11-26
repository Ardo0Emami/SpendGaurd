SET XACT_ABORT ON;

CREATE TABLE expense (
    id                         UNIQUEIDENTIFIER NOT NULL,
    tenant_id                  UNIQUEIDENTIFIER NOT NULL,
    employee_membership_id     UNIQUEIDENTIFIER NOT NULL,
    status                     VARCHAR(24)      NOT NULL,
    current_revision_no        INT              NOT NULL,
    last_submitted_revision_no INT              NULL,
    last_submitted_at          DATETIME2(3)     NULL,
    finalized_at               DATETIME2(3)     NULL,
    created_at                 DATETIME2(3)     NOT NULL CONSTRAINT DF_expense_created DEFAULT SYSUTCDATETIME(),
    updated_at                 DATETIME2(3)     NOT NULL CONSTRAINT DF_expense_updated DEFAULT SYSUTCDATETIME(),
    row_version                ROWVERSION       NOT NULL,
    CONSTRAINT PK_expense PRIMARY KEY (id),
    CONSTRAINT UQ_expense_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT UQ_expense_tenant_id_owner UNIQUE (tenant_id, id, employee_membership_id),
    CONSTRAINT FK_expense_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_expense_owner FOREIGN KEY (tenant_id, employee_membership_id) REFERENCES membership (tenant_id, id),
    CONSTRAINT CK_expense_status CHECK (status IN ('DRAFT', 'SUBMITTED', 'NEEDS_CLARIFICATION', 'APPROVED', 'REJECTED')),
    CONSTRAINT CK_expense_draft CHECK (
        (CASE WHEN status = 'DRAFT' THEN 1 ELSE 0 END) = (CASE WHEN last_submitted_revision_no IS NULL THEN 1 ELSE 0 END)),
    CONSTRAINT CK_expense_final CHECK (
        (CASE WHEN status IN ('APPROVED', 'REJECTED') THEN 1 ELSE 0 END) = (CASE WHEN finalized_at IS NOT NULL THEN 1 ELSE 0 END))
);
CREATE INDEX IX_expense_tenant_status ON expense (tenant_id, status, last_submitted_at DESC)
    INCLUDE (employee_membership_id, current_revision_no, last_submitted_revision_no);
CREATE INDEX IX_expense_owner ON expense (tenant_id, employee_membership_id, status, updated_at DESC);

CREATE TABLE expense_revision (
    id                     UNIQUEIDENTIFIER NOT NULL,
    tenant_id              UNIQUEIDENTIFIER NOT NULL,
    expense_id             UNIQUEIDENTIFIER NOT NULL,
    employee_membership_id UNIQUEIDENTIFIER NOT NULL,
    revision_no            INT              NOT NULL,
    transaction_date       DATE             NULL,
    category_code          VARCHAR(32)      NULL,
    merchant               NVARCHAR(200)    NULL,
    merchant_normalized    NVARCHAR(400) COLLATE Latin1_General_100_BIN2 NULL,
    amount                 DECIMAL(19,4)    NULL,
    currency               CHAR(3)          NULL,
    country                CHAR(2)          NULL,
    description            NVARCHAR(2000)   NULL,
    receipt_ref            NVARCHAR(500)    NULL,
    org_unit_id            UNIQUEIDENTIFIER NULL,
    employee_role_code     VARCHAR(32)      NULL,
    submitted_at           DATETIME2(3)     NULL,
    created_at             DATETIME2(3)     NOT NULL CONSTRAINT DF_expense_revision_created DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)     NOT NULL CONSTRAINT DF_expense_revision_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_expense_revision PRIMARY KEY (id),
    CONSTRAINT UQ_expense_revision_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT UQ_expense_revision_no UNIQUE (expense_id, revision_no),
    CONSTRAINT FK_expense_revision_expense FOREIGN KEY (tenant_id, expense_id, employee_membership_id)
        REFERENCES expense (tenant_id, id, employee_membership_id),
    CONSTRAINT FK_expense_revision_category FOREIGN KEY (tenant_id, category_code) REFERENCES expense_category (tenant_id, code),
    CONSTRAINT FK_expense_revision_currency FOREIGN KEY (currency) REFERENCES currency (code),
    CONSTRAINT FK_expense_revision_country FOREIGN KEY (country) REFERENCES country (code),
    CONSTRAINT FK_expense_revision_org_unit FOREIGN KEY (tenant_id, org_unit_id) REFERENCES org_unit (tenant_id, id),
    CONSTRAINT FK_expense_revision_role FOREIGN KEY (tenant_id, employee_role_code) REFERENCES employee_role (tenant_id, code),
    CONSTRAINT CK_expense_revision_frozen CHECK (submitted_at IS NULL OR (
        transaction_date IS NOT NULL AND category_code IS NOT NULL AND merchant IS NOT NULL
        AND merchant_normalized IS NOT NULL AND LEN(merchant_normalized) > 0 AND amount IS NOT NULL
        AND currency IS NOT NULL AND country IS NOT NULL AND description IS NOT NULL AND employee_role_code IS NOT NULL)),
    CONSTRAINT CK_expense_revision_amount CHECK (amount IS NULL OR amount > 0)
);
CREATE UNIQUE INDEX UX_expense_revision_one_open ON expense_revision (expense_id) WHERE submitted_at IS NULL;
CREATE INDEX IX_expense_revision_match ON expense_revision
    (tenant_id, employee_membership_id, transaction_date, currency, amount, category_code)
    INCLUDE (merchant_normalized, expense_id, revision_no, id, submitted_at) WHERE submitted_at IS NOT NULL;
CREATE INDEX IX_expense_revision_category ON expense_revision (tenant_id, category_code, transaction_date)
    INCLUDE (amount, currency, employee_membership_id, expense_id, revision_no, submitted_at) WHERE submitted_at IS NOT NULL;
CREATE INDEX IX_expense_revision_list ON expense_revision (tenant_id, transaction_date DESC)
    INCLUDE (expense_id, revision_no, category_code, amount, currency);
