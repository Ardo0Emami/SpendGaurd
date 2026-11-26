SET XACT_ABORT ON;

-- 09 section 6.2: a WITHHELD row persists the raw model output for the AUDITOR diagnostic view. The V007 check allowed output_json only
-- on GENERATED rows; widen it so GENERATED and WITHHELD carry the output and UNAVAILABLE never does.
ALTER TABLE explanation DROP CONSTRAINT CK_explanation_output;
ALTER TABLE explanation ADD CONSTRAINT CK_explanation_output CHECK (
    (status = 'GENERATED' AND output_json IS NOT NULL)
    OR (status = 'WITHHELD')
    OR (status = 'UNAVAILABLE' AND output_json IS NULL));
