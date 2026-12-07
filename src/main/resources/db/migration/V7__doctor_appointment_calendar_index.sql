CREATE INDEX planned_visits_doctor_calendar ON planned_visits(doctor_id, scheduled_at, id)
    WHERE status = 'SCHEDULED';
