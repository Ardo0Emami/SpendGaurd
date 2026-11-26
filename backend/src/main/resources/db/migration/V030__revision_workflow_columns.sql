SET XACT_ABORT ON;
-- Resubmission data of 07 section 2.1 / 7: stored on the (new) revision when it is frozen.
ALTER TABLE expense_revision ADD
    clarification_response NVARCHAR(2000) NULL,
    material_change        BIT           NULL,
    changed_fields_json    NVARCHAR(MAX) NULL;
