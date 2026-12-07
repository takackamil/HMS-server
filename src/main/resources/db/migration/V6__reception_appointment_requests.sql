CREATE TABLE reception_appointment_requests (
    receptionist_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    request_key UUID NOT NULL,
    patient_kind TEXT NOT NULL CHECK (patient_kind IN ('registered', 'unregistered')),
    patient_id BIGINT NOT NULL,
    doctor_id BIGINT NOT NULL,
    requested_instant TEXT NOT NULL,
    visit_id BIGINT REFERENCES planned_visits(id) ON DELETE RESTRICT,
    PRIMARY KEY (receptionist_id, request_key)
);
