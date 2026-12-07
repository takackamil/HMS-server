package hms;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
class DoctorVisits {
    private static final int PATIENT_SEARCH_LIMIT = 20;
    private static final String HISTORY = """
            SELECT h.id AS history_id, h.issued_date, d.display_name, h.note,
                   m.id AS medication_id, m.name AS medication_name
            FROM patient_history h JOIN users d ON d.id = h.signing_doctor_id
            LEFT JOIN medications m ON m.id = h.medication_id
            """;

    record Doctor(long id, String sessionDigest) {}
    record PatientIdentity(String name, String surname, String governmentId) {
        boolean isEmpty() {
            return name == null && surname == null && governmentId == null;
        }

    }

    record Patient(long id, String displayName, String kind) {}
    record PatientRef(long id, boolean registered) {
        String kind() {
            return registered ? "registered" : "unregistered";
        }

        String historyColumn() {
            return registered ? "patient_id" : "unregistered_patient_id";
        }
    }
    record DoctorSummary(long id, String displayName) {}
    record RecordPage(List<Report> records, Long nextBefore) {}
    private record RecordRow(long id, Report report) {}
    record VisitInput(String note, Long medicationId, OffsetDateTime followUp, UUID requestId) {}
    record Medication(long id, String name) {}
    record Report(String issuedDate, String doctorDisplayName, String note, Medication medication) {}
    record Context(Report lastVisit, List<Medication> medications) {}

    private final JdbcTemplate jdbc;
    private final Visits visits;
    private final ObjectMapper json;

    DoctorVisits(JdbcTemplate jdbc, Visits visits, ObjectMapper json) {
        this.jdbc = jdbc;
        this.visits = visits;
        this.json = json;
    }

    void consumeLookupAttempt(long actorId) {
        int updated = jdbc.update("""
                INSERT INTO patient_lookup_limits (actor_id, window_start, attempts)
                VALUES (?, date_trunc('minute', statement_timestamp()), 1)
                ON CONFLICT (actor_id) DO UPDATE SET
                    window_start = EXCLUDED.window_start,
                    attempts = CASE WHEN patient_lookup_limits.window_start < EXCLUDED.window_start
                                    THEN 1 ELSE patient_lookup_limits.attempts + 1 END
                WHERE patient_lookup_limits.window_start < EXCLUDED.window_start OR patient_lookup_limits.attempts < 10
                """, actorId);
        if (updated == 0) throw new ApiException(429, "Too many patient lookup attempts", 60);
    }

    @Transactional
    public List<Patient> lookup(Doctor doctor, PatientIdentity identity) {
        requireDoctorSession(doctor);
        return lookupSummaries(identity);
    }

    List<Patient> lookupSummaries(PatientIdentity identity) {
        List<Patient> matches = findPatients(identity, PATIENT_SEARCH_LIMIT + 1);
        if (matches.size() > PATIENT_SEARCH_LIMIT) {
            throw new ApiException(400, "More than 20 patients matched. Add another search field to narrow the results");
        }
        return matches;
    }

    @Transactional
    public void assignDoctor(long patientId, long doctorId) {
        visits.requireRole(patientId, Accounts.Role.PATIENT, "patientId");
        visits.requireRole(doctorId, Accounts.Role.DOCTOR, "doctorId");
        jdbc.update("""
                INSERT INTO patient_care_assignments (patient_id, doctor_id)
                VALUES (?, ?) ON CONFLICT DO NOTHING
                """, patientId, doctorId);
    }

    void removeDoctorAssignment(long patientId, long doctorId) {
        jdbc.update("DELETE FROM patient_care_assignments WHERE patient_id = ? AND doctor_id = ?", patientId, doctorId);
    }

    private List<Patient> findPatients(PatientIdentity identity, int limit) {
        String governmentId = identity.governmentId();
        var sql = new StringBuilder("""
                SELECT id, display_name, kind FROM (
                    SELECT u.id, u.display_name, 'registered' AS kind,
                           COALESCE(r.name, split_part(btrim(u.display_name), ' ', 1)) AS name,
                           COALESCE(r.surname, ltrim(substr(btrim(u.display_name),
                               length(split_part(btrim(u.display_name), ' ', 1)) + 1))) AS surname,
                           sha256(convert_to(r.government_id_number, 'UTF8')) AS government_id_digest
                    FROM users u JOIN user_roles patient ON patient.user_id = u.id AND patient.role = 'PATIENT'
                    LEFT JOIN patient_registrations r ON r.user_id = u.id
                    UNION ALL
                    SELECT id, name || ' ' || surname, 'unregistered', name, surname, government_id_digest
                    FROM unregistered_patients
                ) patients
                WHERE TRUE
                """);
        var args = new ArrayList<>();
        if (identity.name() != null) {
            sql.append(" AND name = ?");
            args.add(identity.name());
        }
        if (identity.surname() != null) {
            sql.append(" AND surname = ?");
            args.add(identity.surname());
        }
        if (governmentId != null) {
            // Bind a digest so the government ID itself never enters SQL parameter logs.
            sql.append(" AND government_id_digest = ?");
            args.add(hash(governmentId));
        }
        sql.append(" ORDER BY kind, id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (row, index) ->
                new Patient(row.getLong("id"), row.getString("display_name"), row.getString("kind")), args.toArray());
    }

    @Transactional
    public Context context(Doctor doctor, PatientRef patient) {
        requirePatientAccess(doctor, patient);
        List<Report> recent = jdbc.query(HISTORY + "WHERE h." + patient.historyColumn() +
                " = ? ORDER BY h.issued_date DESC, h.id DESC LIMIT 1", (row, index) -> report(row), patient.id());
        return new Context(recent.isEmpty() ? null : recent.get(0), medications());
    }

    List<Medication> medications() {
        return jdbc.query("SELECT id, name FROM medications ORDER BY name, id",
                (row, index) -> new Medication(row.getLong("id"), row.getString("name")));
    }

    List<DoctorSummary> doctors() {
        return jdbc.query("""
                SELECT u.id, u.display_name FROM user_roles r JOIN users u ON u.id = r.user_id
                WHERE r.role = 'DOCTOR' ORDER BY u.display_name, u.id
                """, (row, index) -> new DoctorSummary(row.getLong("id"), row.getString("display_name")));
    }

    RecordPage recordsAtReception(PatientRef patient, Long before) {
        String exists = patient.registered()
                ? "SELECT user_id FROM user_roles WHERE user_id = ? AND role = 'PATIENT'"
                : "SELECT id FROM unregistered_patients WHERE id = ?";
        if (!hasRow(exists, patient.id())) throw new ApiException(404, "Patient not found");
        String sql = HISTORY + "WHERE h." + patient.historyColumn() + " = ?" +
                (before == null ? "" : " AND h.id < ?") + " ORDER BY h.id DESC LIMIT 51";
        List<RecordRow> rows = jdbc.query(sql, (row, index) -> new RecordRow(row.getLong("history_id"), report(row)),
                before == null ? new Object[]{patient.id()} : new Object[]{patient.id(), before});
        Long nextBefore = rows.size() > 50 ? rows.get(49).id() : null;
        return new RecordPage(rows.stream().limit(50).map(RecordRow::report).toList(), nextBefore);
    }

    Patient createAtReception(PatientIdentity identity) {
        PatientRef patient = createPatient(null, identity);
        return new Patient(patient.id(), identity.name() + " " + identity.surname(), patient.kind());
    }

    @Transactional
    public Report save(Doctor doctor, PatientRef patient, VisitInput input) {
        requirePatientAccess(doctor, patient);
        RequestPayload payload = payload(patient.id(), input);
        Object fingerprint = patient.registered() ? payload : new UnregisteredPayload(payload);
        return persist(doctor, patient, null, input, fingerprint);
    }

    @Transactional
    public Report createAndSave(Doctor doctor, PatientIdentity identity, VisitInput input) {
        requireDoctorSession(doctor);
        return persist(doctor, null, identity, input, new FirstVisitPayload(identity, payload(0, input)));
    }

    private Report persist(Doctor doctor, PatientRef patient, PatientIdentity newPatient, VisitInput input,
                           Object requestPayload) {
        byte[] fingerprint = hash(encode(requestPayload));
        UUID requestId = input.requestId();
        Long medicationId = input.medicationId();
        OffsetDateTime followUp = input.followUp();
        int reserved = jdbc.update("""
                INSERT INTO doctor_visit_requests (doctor_id, request_id, payload_hash)
                VALUES (?, ?, ?) ON CONFLICT (doctor_id, request_id) DO NOTHING
                """, doctor.id(), requestId, fingerprint);
        if (reserved == 0) {
            return jdbc.queryForObject("""
                    SELECT payload_hash, response FROM doctor_visit_requests WHERE doctor_id = ? AND request_id = ?
                    """, (row, index) -> {
                if (!MessageDigest.isEqual(fingerprint, row.getBytes("payload_hash"))) {
                    throw new ApiException(409, "requestId was already used with a different visit payload");
                }
                return decodeReport(row.getString("response"));
            }, doctor.id(), requestId);
        }

        Instant now = Instant.now();
        if (followUp != null && !followUp.toInstant().truncatedTo(ChronoUnit.MICROS).isAfter(now)) {
            throw new ApiException(400, "followUpAt must be in the future");
        }
        if (medicationId != null && jdbc.queryForList(
                "SELECT id FROM medications WHERE id = ? FOR KEY SHARE", Long.class, medicationId).isEmpty()) {
            throw new ApiException(400, "medicationId must identify a catalog medication");
        }
        if (patient == null) patient = createPatient(doctor.id(), newPatient);
        Long registeredId = patient.registered() ? patient.id() : null;
        Long unregisteredId = patient.registered() ? null : patient.id();
        long historyId = jdbc.queryForObject("""
                INSERT INTO patient_history (patient_id, unregistered_patient_id, issued_date, signing_doctor_id, medication_id, note)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, registeredId, unregisteredId, visits.hospitalDate(now), doctor.id(),
                medicationId, input.note());
        if (followUp != null) {
            if (patient.registered()) visits.schedule(patient.id(), doctor.id(), followUp);
            else visits.scheduleUnregistered(patient.id(), doctor.id(), followUp);
        }

        Report saved = jdbc.queryForObject(HISTORY + "WHERE h.id = ?", (row, index) -> report(row), historyId);
        jdbc.update("""
                UPDATE doctor_visit_requests SET response = CAST(? AS jsonb) WHERE doctor_id = ? AND request_id = ?
                """, encode(saved), doctor.id(), requestId);
        return saved;
    }

    private record RequestPayload(long patientId, String note, Long medicationId, String followUpAt) {}
    private record UnregisteredPayload(RequestPayload visit) {}
    private record FirstVisitPayload(PatientIdentity patient, RequestPayload visit) {}

    private static RequestPayload payload(long patientId, VisitInput input) {
        return new RequestPayload(patientId, input.note(), input.medicationId(),
                input.followUp() == null ? null : input.followUp().toInstant().toString());
    }

    private PatientRef createPatient(Long doctorId, PatientIdentity patient) {
        byte[] governmentId = patient.governmentId() == null ? null : hash(patient.governmentId());
        long id = jdbc.queryForObject("""
                INSERT INTO unregistered_patients (name, surname, government_id_digest, treating_doctor_id)
                VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, patient.name(), patient.surname(), governmentId, doctorId);
        return new PatientRef(id, false);
    }

    private void requireDoctorSession(Doctor doctor) {
        if (jdbc.queryForList("""
                SELECT s.user_id FROM sessions s
                JOIN user_roles doctor ON doctor.user_id = s.user_id AND doctor.role = 'DOCTOR'
                WHERE s.token_digest = ? AND s.user_id = ? AND s.expires_at > ?
                FOR KEY SHARE OF s, doctor
                """, Long.class, doctor.sessionDigest(), doctor.id(), System.currentTimeMillis()).isEmpty()) {
            throw new ApiException(403, "Active doctor session required");
        }
    }

    private void requirePatientAccess(Doctor doctor, PatientRef patient) {
        requireDoctorSession(doctor);
        if (!patient.registered()) {
            if (hasRow("""
                    SELECT id FROM unregistered_patients WHERE id = ? AND treating_doctor_id = ? FOR SHARE
                    """, patient.id(), doctor.id()) || hasScheduledVisit(patient, doctor)) return;
        } else if (hasRow("SELECT user_id FROM user_roles WHERE user_id = ? AND role = 'PATIENT' FOR KEY SHARE",
                patient.id())) {
            if (hasRow("""
                    SELECT patient_id FROM patient_care_assignments WHERE patient_id = ? AND doctor_id = ? FOR SHARE
                    """, patient.id(), doctor.id()) || hasScheduledVisit(patient, doctor)) return;
        }
        throw new ApiException(403, "A care assignment is required for this patient");
    }

    private boolean hasRow(String sql, Object... args) {
        return !jdbc.queryForList(sql, Long.class, args).isEmpty();
    }

    private boolean hasScheduledVisit(PatientRef patient, Doctor doctor) {
        return hasRow("SELECT id FROM planned_visits WHERE " + patient.historyColumn() +
                " = ? AND doctor_id = ? AND status = 'SCHEDULED' ORDER BY id LIMIT 1 FOR SHARE",
                patient.id(), doctor.id());
    }

    private static Report report(ResultSet row) throws SQLException {
        Long medicationId = row.getObject("medication_id", Long.class);
        Medication medication = medicationId == null ? null : new Medication(medicationId, row.getString("medication_name"));
        return new Report(row.getObject("issued_date", LocalDate.class).toString(),
                row.getString("display_name"), row.getString("note"), medication);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not encode visit data", error);
        }
    }

    private Report decodeReport(String value) {
        try {
            return json.readValue(value, Report.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not read the saved visit response", error);
        }
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
