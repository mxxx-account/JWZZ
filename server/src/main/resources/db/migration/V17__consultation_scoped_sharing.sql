ALTER TABLE consultation_request
  ADD COLUMN submission_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN share_revoked_at DATETIME(6) NULL,
  ADD UNIQUE KEY uq_consultation_submission (user_id, submission_key),
  ADD KEY idx_consultation_report_share (report_id, target_doctor_id, share_revoked_at);

-- Legacy grants apply only to consultations created by the old workflow.
CREATE VIEW active_consultation_share AS
SELECT c.id AS consultation_id, c.report_id, c.target_doctor_id AS doctor_id
FROM consultation_request c
WHERE c.submission_key IS NOT NULL AND c.share_revoked_at IS NULL AND c.target_doctor_id IS NOT NULL
UNION ALL
SELECT c.id AS consultation_id, c.report_id, g.doctor_id
FROM consultation_request c JOIN report_access_grant g ON g.report_id=c.report_id AND g.revoked_at IS NULL
WHERE c.submission_key IS NULL AND (
  c.target_doctor_id=g.doctor_id OR
  (c.target_doctor_id IS NULL AND (c.claimed_doctor_id IS NULL OR c.claimed_doctor_id=g.doctor_id))
);
