SET XACT_ABORT ON;

-- Login throttling (05 section 3.6): one row per attempt, keyed by the SHA-256 of the normalized email and the client IP.
-- Counters apply identically to nonexistent emails, so the table carries no foreign key to user_account.
CREATE TABLE login_attempt (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    email_hash   CHAR(64)     NOT NULL,
    ip           VARCHAR(64)  NOT NULL,
    succeeded    BIT          NOT NULL,
    attempted_at DATETIME2(3) NOT NULL,
    CONSTRAINT PK_login_attempt PRIMARY KEY (id)
);
CREATE INDEX IX_login_attempt_email ON login_attempt (email_hash, attempted_at);
CREATE INDEX IX_login_attempt_ip ON login_attempt (ip, attempted_at);

-- Last 5 password hashes per user for the reuse rule (05 section 3.3).
CREATE TABLE password_history (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    user_id       UNIQUEIDENTIFIER NOT NULL,
    password_hash VARCHAR(255)     NOT NULL,
    created_at    DATETIME2(3)     NOT NULL,
    CONSTRAINT PK_password_history PRIMARY KEY (id),
    CONSTRAINT FK_password_history_user FOREIGN KEY (user_id) REFERENCES user_account (id)
);
CREATE INDEX IX_password_history_user ON password_history (user_id, id DESC);

-- The invitee's display name chosen by the admin (the membership itself carries no identity data before redemption).
ALTER TABLE membership_invitation ADD display_name NVARCHAR(200) NULL;
