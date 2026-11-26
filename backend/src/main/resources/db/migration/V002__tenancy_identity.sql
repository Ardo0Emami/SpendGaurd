SET XACT_ABORT ON;

CREATE TABLE tenant (
    id                UNIQUEIDENTIFIER NOT NULL,
    slug              NVARCHAR(63)     NOT NULL,
    display_name      NVARCHAR(200)    NOT NULL,
    status            VARCHAR(16)      NOT NULL,
    default_currency  CHAR(3)          NOT NULL,
    time_zone         VARCHAR(64)      NOT NULL,
    status_changed_at DATETIME2(3)     NOT NULL,
    created_at        DATETIME2(3)     NOT NULL CONSTRAINT DF_tenant_created DEFAULT SYSUTCDATETIME(),
    updated_at        DATETIME2(3)     NOT NULL CONSTRAINT DF_tenant_updated DEFAULT SYSUTCDATETIME(),
    row_version       ROWVERSION       NOT NULL,
    CONSTRAINT PK_tenant PRIMARY KEY (id),
    CONSTRAINT UQ_tenant_slug UNIQUE (slug),
    CONSTRAINT CK_tenant_status CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    CONSTRAINT CK_tenant_slug CHECK (LEN(slug) BETWEEN 3 AND 63 AND slug = LOWER(slug) AND slug NOT LIKE '%[^a-z0-9-]%'),
    CONSTRAINT FK_tenant_currency FOREIGN KEY (default_currency) REFERENCES currency (code)
);

CREATE TABLE user_account (
    id                  UNIQUEIDENTIFIER NOT NULL,
    email               NVARCHAR(320)    NOT NULL,
    email_normalized    NVARCHAR(320)    NOT NULL,
    display_name        NVARCHAR(200)    NOT NULL,
    password_hash       VARCHAR(255)     NOT NULL,
    is_platform_admin   BIT              NOT NULL CONSTRAINT DF_user_platform_admin DEFAULT 0,
    is_enabled          BIT              NOT NULL CONSTRAINT DF_user_enabled DEFAULT 1,
    failed_login_count  INT              NOT NULL CONSTRAINT DF_user_failed DEFAULT 0,
    locked_until        DATETIME2(3)     NULL,
    password_changed_at DATETIME2(3)     NOT NULL,
    created_at          DATETIME2(3)     NOT NULL CONSTRAINT DF_user_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)     NOT NULL CONSTRAINT DF_user_updated DEFAULT SYSUTCDATETIME(),
    row_version         ROWVERSION       NOT NULL,
    CONSTRAINT PK_user_account PRIMARY KEY (id),
    CONSTRAINT UQ_user_account_email UNIQUE (email_normalized),
    CONSTRAINT CK_user_account_failed CHECK (failed_login_count >= 0)
);

CREATE TABLE org_unit (
    id          UNIQUEIDENTIFIER NOT NULL,
    tenant_id   UNIQUEIDENTIFIER NOT NULL,
    parent_id   UNIQUEIDENTIFIER NULL,
    name        NVARCHAR(150)    NOT NULL,
    is_active   BIT              NOT NULL CONSTRAINT DF_org_unit_active DEFAULT 1,
    created_at  DATETIME2(3)     NOT NULL CONSTRAINT DF_org_unit_created DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3)     NOT NULL CONSTRAINT DF_org_unit_updated DEFAULT SYSUTCDATETIME(),
    row_version ROWVERSION       NOT NULL,
    CONSTRAINT PK_org_unit PRIMARY KEY (id),
    CONSTRAINT UQ_org_unit_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_org_unit_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_org_unit_parent FOREIGN KEY (tenant_id, parent_id) REFERENCES org_unit (tenant_id, id),
    CONSTRAINT CK_org_unit_not_self CHECK (parent_id IS NULL OR parent_id <> id)
);
CREATE UNIQUE INDEX UX_org_unit_root_name ON org_unit (tenant_id, name) WHERE parent_id IS NULL;
CREATE UNIQUE INDEX UX_org_unit_child_name ON org_unit (tenant_id, parent_id, name) WHERE parent_id IS NOT NULL;
CREATE INDEX IX_org_unit_parent ON org_unit (tenant_id, parent_id);

CREATE TABLE employee_role (
    tenant_id    UNIQUEIDENTIFIER NOT NULL,
    code         VARCHAR(32)      NOT NULL,
    display_name NVARCHAR(100)    NOT NULL,
    sort_order   INT              NOT NULL,
    is_active    BIT              NOT NULL CONSTRAINT DF_employee_role_active DEFAULT 1,
    CONSTRAINT PK_employee_role PRIMARY KEY (tenant_id, code),
    CONSTRAINT FK_employee_role_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT CK_employee_role_code CHECK (code = UPPER(code) AND code NOT LIKE '%[^A-Z0-9_]%')
);

CREATE TABLE expense_category (
    tenant_id    UNIQUEIDENTIFIER NOT NULL,
    code         VARCHAR(32)      NOT NULL,
    display_name NVARCHAR(100)    NOT NULL,
    sort_order   INT              NOT NULL,
    is_active    BIT              NOT NULL CONSTRAINT DF_expense_category_active DEFAULT 1,
    CONSTRAINT PK_expense_category PRIMARY KEY (tenant_id, code),
    CONSTRAINT FK_expense_category_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT CK_expense_category_code CHECK (code = UPPER(code) AND code NOT LIKE '%[^A-Z0-9_]%')
);

CREATE TABLE membership (
    id                 UNIQUEIDENTIFIER NOT NULL,
    tenant_id          UNIQUEIDENTIFIER NOT NULL,
    user_id            UNIQUEIDENTIFIER NULL,
    org_unit_id        UNIQUEIDENTIFIER NULL,
    employee_role_code VARCHAR(32)      NOT NULL,
    status             VARCHAR(16)      NOT NULL,
    deactivated_at     DATETIME2(3)     NULL,
    version            BIGINT           NOT NULL CONSTRAINT DF_membership_version DEFAULT 0,
    created_at         DATETIME2(3)     NOT NULL CONSTRAINT DF_membership_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)     NOT NULL CONSTRAINT DF_membership_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_membership PRIMARY KEY (id),
    CONSTRAINT UQ_membership_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT FK_membership_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_membership_user FOREIGN KEY (user_id) REFERENCES user_account (id),
    CONSTRAINT FK_membership_org_unit FOREIGN KEY (tenant_id, org_unit_id) REFERENCES org_unit (tenant_id, id),
    CONSTRAINT FK_membership_employee_role FOREIGN KEY (tenant_id, employee_role_code) REFERENCES employee_role (tenant_id, code),
    CONSTRAINT CK_membership_status CHECK (status IN ('INVITED', 'ACTIVE', 'DEACTIVATED')),
    CONSTRAINT CK_membership_user CHECK (status = 'INVITED' OR user_id IS NOT NULL),
    CONSTRAINT CK_membership_deactivated CHECK (
        (CASE WHEN status = 'DEACTIVATED' THEN 1 ELSE 0 END) = (CASE WHEN deactivated_at IS NOT NULL THEN 1 ELSE 0 END))
);
CREATE UNIQUE INDEX UX_membership_tenant_user ON membership (tenant_id, user_id) WHERE user_id IS NOT NULL;
CREATE INDEX IX_membership_user ON membership (user_id) INCLUDE (tenant_id, status);
CREATE INDEX IX_membership_org_unit ON membership (tenant_id, org_unit_id);

CREATE TABLE membership_invitation (
    id                UNIQUEIDENTIFIER NOT NULL,
    tenant_id         UNIQUEIDENTIFIER NOT NULL,
    membership_id     UNIQUEIDENTIFIER NOT NULL,
    email_normalized  NVARCHAR(320)    NOT NULL,
    token_hash        CHAR(64)         NOT NULL,
    expires_at        DATETIME2(3)     NOT NULL,
    consumed_at       DATETIME2(3)     NULL,
    failed_attempts   INT              NOT NULL CONSTRAINT DF_invitation_failed DEFAULT 0,
    revoked_at        DATETIME2(3)     NULL,
    issued_by_user_id UNIQUEIDENTIFIER NOT NULL,
    created_at        DATETIME2(3)     NOT NULL CONSTRAINT DF_invitation_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_membership_invitation PRIMARY KEY (id),
    CONSTRAINT UQ_membership_invitation_token UNIQUE (token_hash),
    CONSTRAINT FK_invitation_tenant FOREIGN KEY (tenant_id) REFERENCES tenant (id),
    CONSTRAINT FK_invitation_membership FOREIGN KEY (tenant_id, membership_id) REFERENCES membership (tenant_id, id),
    CONSTRAINT FK_invitation_issuer FOREIGN KEY (issued_by_user_id) REFERENCES user_account (id),
    CONSTRAINT CK_membership_invitation_attempts CHECK (failed_attempts >= 0),
    CONSTRAINT CK_membership_invitation_expiry CHECK (expires_at > created_at)
);
CREATE UNIQUE INDEX UX_membership_invitation_open ON membership_invitation (membership_id)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

CREATE TABLE platform_reset_token (
    id                UNIQUEIDENTIFIER NOT NULL,
    user_id           UNIQUEIDENTIFIER NOT NULL,
    token_hash        CHAR(64)         NOT NULL,
    expires_at        DATETIME2(3)     NOT NULL,
    consumed_at       DATETIME2(3)     NULL,
    issued_by_user_id UNIQUEIDENTIFIER NOT NULL,
    created_at        DATETIME2(3)     NOT NULL CONSTRAINT DF_reset_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_platform_reset_token PRIMARY KEY (id),
    CONSTRAINT UQ_platform_reset_token_hash UNIQUE (token_hash),
    CONSTRAINT FK_reset_user FOREIGN KEY (user_id) REFERENCES user_account (id),
    CONSTRAINT FK_reset_issuer FOREIGN KEY (issued_by_user_id) REFERENCES user_account (id)
);
CREATE INDEX IX_platform_reset_user ON platform_reset_token (user_id);

CREATE TABLE membership_role (
    tenant_id          UNIQUEIDENTIFIER NOT NULL,
    membership_id      UNIQUEIDENTIFIER NOT NULL,
    role               VARCHAR(16)      NOT NULL,
    granted_at         DATETIME2(3)     NOT NULL,
    granted_by_user_id UNIQUEIDENTIFIER NOT NULL,
    CONSTRAINT PK_membership_role PRIMARY KEY (membership_id, role),
    CONSTRAINT FK_membership_role_membership FOREIGN KEY (tenant_id, membership_id) REFERENCES membership (tenant_id, id),
    CONSTRAINT FK_membership_role_granter FOREIGN KEY (granted_by_user_id) REFERENCES user_account (id),
    CONSTRAINT CK_membership_role_role CHECK (role IN ('TENANT_ADMIN', 'EMPLOYEE', 'REVIEWER', 'AUDITOR'))
);
CREATE INDEX IX_membership_role_tenant_role ON membership_role (tenant_id, role);
