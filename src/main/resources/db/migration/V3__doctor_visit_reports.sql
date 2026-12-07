ALTER TABLE patient_history ADD COLUMN note TEXT CHECK (char_length(note) <= 4000);
ALTER TABLE patient_history ALTER COLUMN medication_id DROP NOT NULL;

CREATE INDEX patient_history_latest ON patient_history(patient_id, issued_date DESC, id DESC);
CREATE INDEX patient_registrations_by_name ON patient_registrations(name, surname);

CREATE TABLE doctor_patient_access (
    token_digest TEXT NOT NULL REFERENCES sessions(token_digest) ON DELETE CASCADE,
    patient_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (token_digest, patient_id)
);

CREATE TABLE doctor_lookup_limits (
    doctor_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    window_start TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL
);

CREATE TABLE doctor_visit_requests (
    doctor_id BIGINT NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    request_id UUID NOT NULL,
    payload_hash BYTEA NOT NULL,
    response JSONB,
    PRIMARY KEY (doctor_id, request_id)
);
