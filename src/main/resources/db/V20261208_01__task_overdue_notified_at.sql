-- Marks when the "task overdue" reminder was sent for a task
-- (DeadlineEnforcementService), so each overdue task is reminded once instead of
-- on every daily run.

ALTER TABLE mas_db.t_task_management
    ADD COLUMN IF NOT EXISTS overdue_notified_at TIMESTAMP;
