-- First-login password change: 1 = the user must set a new password before using the portal.
ALTER TABLE user ADD COLUMN must_change_password TINYINT NOT NULL DEFAULT 0;
UPDATE user SET must_change_password = 1 WHERE created_by = 'excel-import' AND is_deleted = 0;
