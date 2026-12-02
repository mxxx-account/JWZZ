CREATE TABLE report_ai_preference (
  user_id BIGINT NOT NULL PRIMARY KEY,
  enabled BOOLEAN NOT NULL,
  consent_version VARCHAR(40) NOT NULL,
  revision BIGINT NOT NULL,
  changed_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  CONSTRAINT fk_report_ai_preference_user FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE CASCADE
);

CREATE TABLE report_ai_analysis (
  report_id BIGINT NOT NULL PRIMARY KEY,
  user_id BIGINT NOT NULL,
  consent_revision BIGINT NOT NULL,
  status VARCHAR(16) NOT NULL,
  rule_version VARCHAR(64) NOT NULL,
  content VARCHAR(1200),
  model VARCHAR(200),
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  started_at DATETIME(6),
  finished_at DATETIME(6),
  INDEX idx_report_ai_pending (status, report_id),
  INDEX idx_report_ai_user (user_id),
  CONSTRAINT fk_report_ai_report FOREIGN KEY (report_id) REFERENCES assessment_report(id) ON DELETE CASCADE
);
