SET XACT_ABORT ON;
GO

-- Roles may already exist (created by deploy/db/bootstrap.sql together with the users); idempotent.
IF DATABASE_PRINCIPAL_ID('app_rw') IS NULL CREATE ROLE app_rw;
IF DATABASE_PRINCIPAL_ID('app_ro') IS NULL CREATE ROLE app_ro;
GO

GRANT SELECT, INSERT, UPDATE, DELETE ON SCHEMA::dbo TO app_rw;
GRANT SELECT ON SCHEMA::dbo TO app_ro;
GO

-- Append-only tables (04 section 4)
DENY UPDATE, DELETE ON dbo.audit_event TO app_rw;
DENY UPDATE, DELETE ON dbo.policy_assessment TO app_rw;
DENY UPDATE, DELETE ON dbo.policy_assessment_policy_version TO app_rw;
DENY UPDATE, DELETE ON dbo.policy_assessment_rule_result TO app_rw;
DENY UPDATE, DELETE ON dbo.duplicate_assessment TO app_rw;
DENY UPDATE, DELETE ON dbo.duplicate_match TO app_rw;
DENY UPDATE, DELETE ON dbo.ml_inference_attempt TO app_rw;
DENY UPDATE, DELETE ON dbo.review_decision TO app_rw;
DENY UPDATE, DELETE ON dbo.review_feedback TO app_rw;
DENY UPDATE, DELETE ON dbo.explanation TO app_rw;

-- Reference data: migrations only
DENY INSERT, UPDATE, DELETE ON dbo.currency TO app_rw;
DENY INSERT, UPDATE, DELETE ON dbo.country TO app_rw;

-- Mutable, never deleted
DENY DELETE ON dbo.expense TO app_rw;
DENY DELETE ON dbo.expense_revision TO app_rw;
DENY DELETE ON dbo.ml_assessment TO app_rw;
DENY DELETE ON dbo.model_version TO app_rw;
DENY DELETE ON dbo.tenant TO app_rw;
DENY DELETE ON dbo.user_account TO app_rw;
DENY DELETE ON dbo.membership TO app_rw;
DENY DELETE ON dbo.org_unit TO app_rw;
DENY DELETE ON dbo.policy TO app_rw;
DENY DELETE ON dbo.expense_category TO app_rw;
DENY DELETE ON dbo.employee_role TO app_rw;
-- policy_version / policy_rule: drafts may be deleted, published rows are protected by triggers.

-- Read-only role must never read credential hashes
DENY SELECT ON dbo.user_account (password_hash) TO app_ro;
DENY SELECT ON dbo.membership_invitation (token_hash) TO app_ro;
DENY SELECT ON dbo.platform_reset_token (token_hash) TO app_ro;
GO
