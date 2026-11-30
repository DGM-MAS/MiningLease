-- approved_at on t_immediate_suspension_application is the date the suspension took effect
-- (set by ImmediateSuspensionService.reviewApplicationRCME on "Suspended"). It was never
-- written before, so the report service's "days since suspension" and its date filter
-- came back empty. Backfill it from the task created at the moment of suspension.
-- MAX matches the service, which overwrites approved_at on every "Suspended" action.

UPDATE mas_db.t_immediate_suspension_application s
SET approved_at = t.suspended_at
FROM (
    SELECT application_number, MAX(assigned_at) AS suspended_at
    FROM mas_db.t_task_management
    WHERE service_code = 'IMMEDIATE_SUSPENSION'
      AND task_status = 'SUSPENDED'
      AND assigned_at IS NOT NULL
    GROUP BY application_number
) t
WHERE s.application_number = t.application_number
  AND s.approved_at IS NULL
  AND s.current_status IN ('SUSPENDED', 'SUSPENSION LIFTED');

-- Check afterwards: rows the report shows that still have no suspension date.
-- SELECT id, application_number, current_status, promoter_reviewed_at
-- FROM mas_db.t_immediate_suspension_application
-- WHERE current_status IN ('SUSPENDED', 'SUSPENSION LIFTED') AND approved_at IS NULL;
