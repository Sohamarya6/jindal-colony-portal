-- Jindal portal, 13 Nov 2026: two additive changes. NOT run on the live database by the build. Run on LIVE only after approval.
-- Both are optional-safe: the portal works without them (the expected date is then kept inside the comment text; e-mail history is simply not shown).
--
-- STEP 0 (stop the portal writes if you can, or do it at a quiet time).
-- STEP 1 BACKUP (command prompt, not in mysql):
--   mysqldump -u <user> -p --single-transaction cmpdb_anguldb complaint > complaint-backup-2026-11-13.sql
-- STEP 2 run the statements below in the live schema (cmpdb_anguldb).

-- 1) Promised completion date for "Under Observation", "Customer Not Available", "Material Not Available".
ALTER TABLE complaint ADD COLUMN expected_date DATE NULL;

-- 2) History of the status e-mails (shown on the complaint detail). Only needed once mail is switched on.
CREATE TABLE IF NOT EXISTS notification_log (
  id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  emp_code VARCHAR(50) NULL,
  to_email VARCHAR(255) NULL,
  ref VARCHAR(40) NULL,
  subject VARCHAR(255) NULL,
  status VARCHAR(10) NULL,
  error VARCHAR(255) NULL,
  KEY idx_notification_ref (ref),
  KEY idx_notification_emp (emp_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ROLLBACK (only if ever needed):
--   ALTER TABLE complaint DROP COLUMN expected_date;
--   DROP TABLE notification_log;
