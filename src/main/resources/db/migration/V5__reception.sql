ALTER TABLE user_roles DROP CONSTRAINT user_roles_role_check;
ALTER TABLE user_roles ADD CONSTRAINT user_roles_role_check
    CHECK (role IN ('ADMIN', 'PATIENT', 'DOCTOR', 'NME', 'RECEPTION'));

ALTER TABLE unregistered_patients ALTER COLUMN treating_doctor_id DROP NOT NULL;
ALTER TABLE doctor_lookup_limits RENAME TO patient_lookup_limits;
ALTER TABLE patient_lookup_limits RENAME COLUMN doctor_id TO actor_id;
