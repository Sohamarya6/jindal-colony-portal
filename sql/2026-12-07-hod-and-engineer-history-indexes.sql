-- Speeds up the HOD "team" view and the complaint list. Adds indexes only; no data changes.
-- Run once as an administrator (root): the portal's own DB user has no ALTER right.
-- Undo: DROP INDEX idx_engineer_history_complaint ON engineer_history; DROP INDEX idx_user_hod_email ON user;
-- engineer_history: "latest engineer of a complaint" was a full table scan for every listed complaint.
CREATE INDEX idx_engineer_history_complaint ON engineer_history (complaint_id, eng_history_pk_id);
-- user: the HOD's team (user.hod_emailId = the HOD's login id) was a full scan of user.
CREATE INDEX idx_user_hod_email ON user (hod_emailId);
