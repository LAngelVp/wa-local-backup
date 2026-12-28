CREATE TABLE devices (
    device_id uuid PRIMARY KEY,
    token_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(token_sha256) = 32),
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE backups (
    backup_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id uuid NOT NULL REFERENCES devices(device_id) ON DELETE RESTRICT,
    sha256 text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    size_bytes bigint NOT NULL CHECK (size_bytes BETWEEN 1 AND 8589934592),
    filename text NOT NULL CHECK (octet_length(filename) <= 160 AND
      filename ~ '^msgstore.*[.]crypt(14|15)$' AND filename !~ '[[:cntrl:]]' AND
      position('/' in filename) = 0 AND position(chr(92) in filename) = 0),
    storage_relpath text NOT NULL UNIQUE,
    received_at timestamptz(3) NOT NULL,
    mail_state text NOT NULL DEFAULT 'pending'
        CHECK (mail_state IN ('pending', 'sending', 'sent', 'failed')),
    mail_attempts integer NOT NULL DEFAULT 0 CHECK (mail_attempts >= 0),
    mail_due_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (device_id, sha256)
);

CREATE TABLE telemetry_events (
    device_id uuid NOT NULL REFERENCES devices(device_id) ON DELETE RESTRICT,
    event_id uuid NOT NULL,
    occurred_at timestamptz(3) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    app_version_code integer NOT NULL CHECK (app_version_code BETWEEN 1 AND 2100000000),
    state text NOT NULL,
    reason text NOT NULL,
    PRIMARY KEY (device_id, event_id),
    CHECK ((state = 'OK' AND reason = 'CONFIRMED') OR
           (state = 'NO_CHANGES' AND reason IN ('UNCHANGED', 'EMPTY', 'UNSTABLE')) OR
           (state = 'PERMISSION_REVOKED' AND reason = 'TREE_ACCESS_LOST') OR
           (state = 'UPLOAD_ERROR' AND reason IN
               ('LOCAL_IO', 'NETWORK', 'AUTH', 'INTEGRITY', 'SERVER', 'FGS_RESTRICTED', 'REJECTED')))
);

CREATE INDEX telemetry_device_time ON telemetry_events (device_id, received_at DESC);
CREATE INDEX backups_mail_due ON backups (mail_due_at) WHERE mail_state IN ('pending', 'sending');