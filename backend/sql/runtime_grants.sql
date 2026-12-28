GRANT SELECT, UPDATE (created_at) ON devices TO wa_api;
GRANT SELECT, INSERT, UPDATE (mail_state, mail_attempts, mail_due_at) ON backups TO wa_api;
GRANT SELECT, INSERT ON telemetry_events TO wa_api;