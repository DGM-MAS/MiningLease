-- Date a suspension was lifted (ImmediateSuspensionService.reviewApplicationRCME, "Lifting").
-- approved_at keeps the date the suspension took effect, so the report can count
-- approved_at -> lifted_at as the suspension duration. NULL = still suspended.
-- Run BEFORE deploying: both MiningLease (ddl-auto: validate) and the report service read it.

ALTER TABLE mas_db.t_immediate_suspension_application
    ADD COLUMN IF NOT EXISTS lifted_at TIMESTAMP;

-- Backfill: lifting is the final write to an application and it stamps
-- promoter_reviewed_at, so on SUSPENSION LIFTED rows that column is the lift date.
UPDATE mas_db.t_immediate_suspension_application
SET lifted_at = promoter_reviewed_at
WHERE current_status = 'SUSPENSION LIFTED'
  AND lifted_at IS NULL
  AND promoter_reviewed_at IS NOT NULL;
