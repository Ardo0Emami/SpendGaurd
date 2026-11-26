SET XACT_ABORT ON;
GO

-- Conventions (04 section 4): SET NOCOUNT ON, THROW 51000+ with the stable prefix IMMUTABLE_ROW:, set-based only.

CREATE TRIGGER TR_audit_event_immutable ON audit_event INSTEAD OF UPDATE, DELETE AS
BEGIN
    SET NOCOUNT ON;
    THROW 51001, 'IMMUTABLE_ROW: audit_event is append-only', 1;
END;
GO

CREATE TRIGGER TR_policy_assessment_immutable ON policy_assessment INSTEAD OF UPDATE, DELETE AS
BEGIN
    SET NOCOUNT ON;
    THROW 51002, 'IMMUTABLE_ROW: policy_assessment is append-only', 1;
END;
GO

CREATE TRIGGER TR_review_decision_immutable ON review_decision INSTEAD OF UPDATE, DELETE AS
BEGIN
    SET NOCOUNT ON;
    THROW 51003, 'IMMUTABLE_ROW: review_decision is append-only', 1;
END;
GO

CREATE TRIGGER TR_expense_revision_guard ON expense_revision AFTER UPDATE, DELETE AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM deleted WHERE submitted_at IS NOT NULL)
        THROW 51010, 'IMMUTABLE_ROW: a frozen expense_revision cannot be changed or deleted', 1;
    -- draft -> frozen: amount scale must not exceed the currency's minor units
    IF EXISTS (SELECT 1 FROM inserted i JOIN currency c ON c.code = i.currency
               WHERE i.submitted_at IS NOT NULL AND i.amount <> ROUND(i.amount, c.minor_units))
        THROW 51011, 'IMMUTABLE_ROW: amount scale exceeds currency minor units', 1;
END;
GO

CREATE TRIGGER TR_expense_terminal ON expense AFTER UPDATE AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM deleted WHERE status IN ('APPROVED', 'REJECTED'))
        THROW 51020, 'IMMUTABLE_ROW: a terminal expense cannot be changed', 1;
END;
GO

CREATE TRIGGER TR_policy_version_guard ON policy_version AFTER UPDATE, DELETE AS
BEGIN
    SET NOCOUNT ON;
    -- published versions are immutable and undeletable; DRAFT -> PUBLISHED is the only allowed transition
    IF EXISTS (SELECT 1 FROM deleted WHERE status = 'PUBLISHED')
        THROW 51030, 'IMMUTABLE_ROW: a published policy_version cannot be changed or deleted', 1;
    IF EXISTS (SELECT 1 FROM inserted i
               WHERE i.status = 'PUBLISHED'
                 AND EXISTS (SELECT 1 FROM policy_version o
                             WHERE o.policy_id = i.policy_id AND o.id <> i.id AND o.status = 'PUBLISHED'
                               AND o.effective_from >= i.effective_from))
        THROW 51031, 'IMMUTABLE_ROW: effective_from must be after every published version of the policy', 1;
    IF EXISTS (SELECT 1 FROM inserted i
               WHERE i.status = 'PUBLISHED'
                 AND NOT EXISTS (SELECT 1 FROM policy_rule r WHERE r.policy_version_id = i.id))
        THROW 51032, 'IMMUTABLE_ROW: a policy_version needs at least one rule to be published', 1;
END;
GO

CREATE TRIGGER TR_policy_rule_guard ON policy_rule AFTER INSERT, UPDATE, DELETE AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM inserted i JOIN policy_version v ON v.id = i.policy_version_id WHERE v.status = 'PUBLISHED')
        OR EXISTS (SELECT 1 FROM deleted d JOIN policy_version v ON v.id = d.policy_version_id WHERE v.status = 'PUBLISHED')
        THROW 51033, 'IMMUTABLE_ROW: rules of a published policy_version cannot be changed', 1;
END;
GO

CREATE TRIGGER TR_ml_assessment_guard ON ml_assessment AFTER UPDATE AS
BEGIN
    SET NOCOUNT ON;
    -- once SUCCEEDED the result is immutable; only is_active 1 -> 0 and superseded_by may change
    IF EXISTS (
        SELECT 1 FROM deleted d JOIN inserted i ON i.id = d.id
        WHERE d.status = 'SUCCEEDED'
          AND NOT EXISTS (
              SELECT i.status, i.score, i.threshold, i.risk_level, i.features_json, i.signals_json,
                     i.evidence_hash, i.model_version_id, i.revision_id
              INTERSECT
              SELECT d.status, d.score, d.threshold, d.risk_level, d.features_json, d.signals_json,
                     d.evidence_hash, d.model_version_id, d.revision_id))
        THROW 51040, 'IMMUTABLE_ROW: a SUCCEEDED ml_assessment result cannot be changed', 1;
END;
GO

CREATE TRIGGER TR_model_version_guard ON model_version AFTER UPDATE AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (
        SELECT 1 FROM deleted d JOIN inserted i ON i.id = d.id
        WHERE NOT EXISTS (
              SELECT i.version, i.algorithm, i.sha256, i.artifact_uri, i.feature_schema_version, i.threshold, i.metadata_json
              INTERSECT
              SELECT d.version, d.algorithm, d.sha256, d.artifact_uri, d.feature_schema_version, d.threshold, d.metadata_json))
        THROW 51050, 'IMMUTABLE_ROW: model_version identity columns cannot be changed', 1;
END;
GO

CREATE TRIGGER TR_review_decision_no_self ON review_decision AFTER INSERT AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM inserted i JOIN expense e ON e.tenant_id = i.tenant_id AND e.id = i.expense_id
               WHERE e.employee_membership_id = i.reviewer_membership_id)
        THROW 51060, 'SELF_REVIEW: a reviewer cannot decide their own expense', 1;
END;
GO
