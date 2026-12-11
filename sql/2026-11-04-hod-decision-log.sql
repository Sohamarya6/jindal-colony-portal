-- HOD decision log for accommodation requests (Task 5, approved by the project owner on 2026-11-04).
-- Three NULLABLE columns; no existing column or row is changed. Run once on cmpdb_anguldb as the database owner.
ALTER TABLE accom_request
  ADD COLUMN hod_decision_reason VARCHAR(255) NULL COMMENT 'reason given by the HOD when rejecting',
  ADD COLUMN hod_decided_by      VARCHAR(255) NULL COMMENT 'login id (user.user_id) of the HOD who decided',
  ADD COLUMN hod_decided_date    DATETIME     NULL COMMENT 'when the HOD decided';
-- Rollback: ALTER TABLE accom_request DROP COLUMN hod_decision_reason, DROP COLUMN hod_decided_by, DROP COLUMN hod_decided_date;
