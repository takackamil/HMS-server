package hms;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
class Visits {
    private final JdbcTemplate jdbc;
    private final ZoneId timezone;

    Visits(JdbcTemplate jdbc, @Value("${hms.scheduling-timezone}") String timezone) {
        this.jdbc = jdbc;
        this.timezone = ZoneId.of(timezone);
    }

    record ScheduledVisit(long id, long patientId, long doctorId, String scheduledAt, String status) {}
    record ReceptionAppointment(long id, long patientId, String kind, long doctorId, String scheduledAt, String status) {}
    record Appointment(long id, String date, String scheduledAt, String counterpartDisplayName) {}
    record AppointmentCalendar(String schedulingTimezone, List<Appointment> appointments) {}
    record DoctorAvailability(String date, String schedulingTimezone, List<String> bookedTimes) {}
    private record DateBounds(OffsetDateTime start, OffsetDateTime end) {}

    LocalDate hospitalDate(Instant instant) {
        return instant.atZone(timezone).toLocalDate();
    }

    String schedulingTimezone() {
        return timezone.getId();
    }

    @Transactional
    public ScheduledVisit schedule(long patientId, long doctorId, OffsetDateTime scheduledAt) {
        requireRole(patientId, Accounts.Role.PATIENT, "patientId");
        requireRole(doctorId, Accounts.Role.DOCTOR, "doctorId");
        Instant instant = validInstant(scheduledAt);
        long id = insertVisit(patientId, null, doctorId, instant);
        return new ScheduledVisit(id, patientId, doctorId, instant.toString(), "SCHEDULED");
    }

    @Transactional
    public void scheduleUnregistered(long patientId, long doctorId, OffsetDateTime scheduledAt) {
        requireRole(doctorId, Accounts.Role.DOCTOR, "doctorId");
        insertVisit(null, patientId, doctorId, validInstant(scheduledAt));
    }

    @Transactional
    public ReceptionAppointment scheduleAtReception(long receptionistId, DoctorVisits.PatientRef patient,
                                                     long doctorId, OffsetDateTime scheduledAt, UUID requestKey) {
        Instant requested = scheduledAt.toInstant();
        if (requestKey != null) {
            int inserted = jdbc.update("""
                    INSERT INTO reception_appointment_requests
                        (receptionist_id, request_key, patient_kind, patient_id, doctor_id, requested_instant)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (receptionist_id, request_key) DO NOTHING
                    """, receptionistId, requestKey, patient.kind(), patient.id(), doctorId, requested.toString());
            if (inserted == 0) return replayReceptionAppointment(receptionistId, requestKey, patient, doctorId, requested);
        }

        requireRole(doctorId, Accounts.Role.DOCTOR, "doctorId");
        long id;
        Instant instant = validInstant(scheduledAt);
        if (patient.registered()) {
            requireRole(patient.id(), Accounts.Role.PATIENT, "patientId");
            id = insertVisit(patient.id(), null, doctorId, instant);
        } else {
            if (jdbc.queryForList("SELECT id FROM unregistered_patients WHERE id = ? FOR KEY SHARE",
                    Long.class, patient.id()).isEmpty()) throw new ApiException(404, "Patient not found");
            id = insertVisit(null, patient.id(), doctorId, instant);
        }
        if (requestKey != null) {
            jdbc.update("""
                    UPDATE reception_appointment_requests SET visit_id = ?
                    WHERE receptionist_id = ? AND request_key = ?
                    """, id, receptionistId, requestKey);
        }
        return receptionAppointment(id, patient, doctorId, instant);
    }

    private ReceptionAppointment replayReceptionAppointment(long receptionistId, UUID requestKey,
                                                             DoctorVisits.PatientRef patient, long doctorId, Instant requested) {
        return jdbc.queryForObject("""
                SELECT patient_kind, patient_id, doctor_id, requested_instant, visit_id
                FROM reception_appointment_requests WHERE receptionist_id = ? AND request_key = ?
                """, (row, index) -> {
            if (!patient.kind().equals(row.getString("patient_kind")) || patient.id() != row.getLong("patient_id") ||
                    doctorId != row.getLong("doctor_id") || !requested.toString().equals(row.getString("requested_instant"))) {
                throw new ApiException(409, "Idempotency-Key was already used with a different appointment payload");
            }
            return receptionAppointment(row.getLong("visit_id"), patient, doctorId, requested.truncatedTo(ChronoUnit.MICROS));
        }, receptionistId, requestKey);
    }

    private static ReceptionAppointment receptionAppointment(long id, DoctorVisits.PatientRef patient,
                                                            long doctorId, Instant instant) {
        return new ReceptionAppointment(id, patient.id(), patient.kind(), doctorId, instant.toString(), "SCHEDULED");
    }

    private Instant validInstant(OffsetDateTime scheduledAt) {
        Instant instant = scheduledAt.toInstant().truncatedTo(ChronoUnit.MICROS);
        int year = hospitalDate(instant).getYear();
        if (year < 1 || year > 9999) throw new ApiException(400, "scheduledAt is outside the supported years");
        return instant;
    }

    private long insertVisit(Long registeredId, Long unregisteredId, long doctorId, Instant instant) {
        OffsetDateTime scheduledAt = instant.atOffset(ZoneOffset.UTC);
        // All scheduling paths hold this doctor row lock until their transaction commits.
        jdbc.queryForObject("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", Long.class, doctorId);
        boolean alreadyBooked = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM planned_visits
                    WHERE doctor_id = ? AND scheduled_at = ? AND status = 'SCHEDULED')
                """, Boolean.class, doctorId, scheduledAt));
        if (alreadyBooked) throw new ApiException(409, "This doctor is already booked at that time. Choose another time");
        return jdbc.queryForObject("""
                INSERT INTO planned_visits (patient_id, unregistered_patient_id, doctor_id, scheduled_at)
                VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, registeredId, unregisteredId, doctorId, scheduledAt);
    }

    @Transactional
    public void cancel(long id) {
        int updated = jdbc.update("""
                UPDATE planned_visits SET status = 'CANCELED'
                WHERE id = ? AND status IN ('SCHEDULED', 'CANCELED')
                """, id);
        if (updated != 0) return;
        if (jdbc.queryForList("SELECT id FROM planned_visits WHERE id = ?", Long.class, id).isEmpty()) {
            throw new ApiException(404, "Visit not found");
        }
        throw new ApiException(409, "A completed visit cannot be canceled");
    }

    List<LocalDate> days(long patientId, YearMonth month) {
        DateBounds bounds = dateBounds(month.atDay(1), month.plusMonths(1).atDay(1));
        List<LocalDate> dates = jdbc.query("""
                SELECT scheduled_at FROM planned_visits
                WHERE patient_id = ? AND status = 'SCHEDULED' AND scheduled_at >= ? AND scheduled_at < ?
                """, (row, index) -> hospitalDate(row.getObject("scheduled_at", OffsetDateTime.class).toInstant()),
                patientId, bounds.start(), bounds.end());
        return dates.stream().filter(date -> YearMonth.from(date).equals(month)).distinct().sorted().toList();
    }

    DoctorAvailability availability(long doctorId, LocalDate date) {
        if (jdbc.queryForList("SELECT user_id FROM user_roles WHERE user_id = ? AND role = 'DOCTOR'",
                Long.class, doctorId).isEmpty()) throw new ApiException(404, "Doctor not found");
        DateBounds bounds = dateBounds(date, date.plusDays(1));
        List<LocalDateTime> localTimes = jdbc.query("""
                SELECT scheduled_at FROM planned_visits
                WHERE doctor_id = ? AND status = 'SCHEDULED' AND scheduled_at >= ? AND scheduled_at < ?
                """, (row, index) -> row.getObject("scheduled_at", OffsetDateTime.class)
                .atZoneSameInstant(timezone).toLocalDateTime(), doctorId, bounds.start(), bounds.end());
        List<String> booked = localTimes.stream()
                .filter(time -> time.toLocalDate().equals(date))
                .map(LocalDateTime::toLocalTime)
                .filter(time -> time.getMinute() % 15 == 0 && time.getSecond() == 0 && time.getNano() == 0)
                .distinct()
                .sorted()
                .map(LocalTime::toString)
                .toList();
        return new DoctorAvailability(date.toString(), schedulingTimezone(), booked);
    }

    AppointmentCalendar patientAppointments(long patientId, YearMonth month) {
        return appointments("""
                SELECT v.id, v.scheduled_at, d.display_name AS counterpart
                FROM planned_visits v JOIN users d ON d.id = v.doctor_id
                WHERE v.patient_id = ?
                """, patientId, month);
    }

    AppointmentCalendar doctorAppointments(long doctorId, YearMonth month) {
        return appointments("""
                SELECT v.id, v.scheduled_at, COALESCE(p.display_name, u.name || ' ' || u.surname) AS counterpart
                FROM planned_visits v
                LEFT JOIN users p ON p.id = v.patient_id
                LEFT JOIN unregistered_patients u ON u.id = v.unregistered_patient_id
                WHERE v.doctor_id = ?
                """, doctorId, month);
    }

    private AppointmentCalendar appointments(String query, long accountId, YearMonth month) {
        DateBounds bounds = dateBounds(month.atDay(1), month.plusMonths(1).atDay(1));
        List<Appointment> appointments = jdbc.query(query + """
                AND v.status = 'SCHEDULED' AND v.scheduled_at >= ? AND v.scheduled_at < ?
                ORDER BY v.scheduled_at, v.id
                """, rows -> {
            var matches = new ArrayList<Appointment>();
            while (rows.next()) {
                Instant scheduledAt = rows.getObject("scheduled_at", OffsetDateTime.class).toInstant();
                LocalDate date = hospitalDate(scheduledAt);
                if (YearMonth.from(date).equals(month)) {
                    matches.add(new Appointment(rows.getLong("id"), date.toString(), scheduledAt.toString(),
                            rows.getString("counterpart")));
                }
            }
            return matches;
        }, accountId, bounds.start(), bounds.end());
        return new AppointmentCalendar(schedulingTimezone(), appointments);
    }

    private static DateBounds dateBounds(LocalDate start, LocalDate end) {
        // Include adjacent UTC dates, then filter by local date. This also covers offset changes at midnight.
        return new DateBounds(start.minusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC),
                end.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
    }

    void requireRole(long id, Accounts.Role role, String field) {
        List<Long> matches = jdbc.queryForList("""
                SELECT user_id FROM user_roles WHERE user_id = ? AND role = ? FOR KEY SHARE
                """, Long.class, id, role.name());
        if (matches.isEmpty()) throw new ApiException(400, field + " must identify an account with the " + role + " role");
    }
}
