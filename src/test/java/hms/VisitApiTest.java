package hms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VisitApiTest {
    private static final String PASSWORD = "a local test passphrase";
    private static final String DAYS = "/api/patient/visit-days";
    private static final String VISITS = "/api/admin/visits";
    private static final String DOCTOR_APPOINTMENTS = "/api/doctor/appointments";
    private static final String PATIENT_APPOINTMENTS = "/api/patient/appointments";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private URI base;

    @Test
    void listsEachScheduledAppointmentForTheSignedInAccountAndRole() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET,
                     "--hms.scheduling-timezone=Europe/Bratislava")) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            Accounts accounts = server.getBean(Accounts.class);
            JdbcTemplate jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var both = accounts.create(admin.id, "both@example.org", "Dual Role", PASSWORD,
                    Set.of(Accounts.Role.DOCTOR, Accounts.Role.PATIENT));
            var doctor = accounts.create(admin.id, "doctor@example.org", "Other Doctor", PASSWORD,
                    Set.of(Accounts.Role.DOCTOR));
            var patient = accounts.create(admin.id, "patient@example.org", "Registered Patient", PASSWORD,
                    Set.of(Accounts.Role.PATIENT));
            String adminToken = login(admin.email), bothToken = login(both.email);
            String doctorToken = login(doctor.email), patientToken = login(patient.email);
            String january = "?month=2027-01";
            for (String endpoint : new String[]{DOCTOR_APPOINTMENTS, PATIENT_APPOINTMENTS}) {
                assertEquals(401, call("GET", endpoint + january, null, null).statusCode());
                assertEquals(401, call("GET", endpoint + january, "A".repeat(43), null).statusCode());
                for (String invalid : new String[]{"", "?month=", "?month=2027-1", "?month=2027-13", "?month=0000-01"}) {
                    assertEquals(400, call("GET", endpoint + invalid, bothToken, null).statusCode());
                }
            }
            assertEquals(403, call("GET", DOCTOR_APPOINTMENTS + january, patientToken, null).statusCode());
            assertEquals(403, call("GET", PATIENT_APPOINTMENTS + january, doctorToken, null).statusCode());

            var registered = expect(schedule(adminToken, patient.id, both.id, "2027-01-08T09:00:00+01:00"), 201);
            long unregisteredId = jdbc.queryForObject("""
                    INSERT INTO unregistered_patients (name, surname) VALUES ('Walk-in', 'Patient') RETURNING id
                    """, Long.class);
            long unregisteredVisit = jdbc.queryForObject("""
                    INSERT INTO planned_visits (unregistered_patient_id, doctor_id, scheduled_at)
                    VALUES (?, ?, TIMESTAMPTZ '2027-01-08 08:00:00Z') RETURNING id
                    """, Long.class, unregisteredId, both.id);
            var atStart = expect(schedule(adminToken, patient.id, both.id, "2026-12-31T23:00:00Z"), 201);
            var beforeStart = expect(schedule(adminToken, patient.id, both.id, "2026-12-31T22:59:59Z"), 201);
            var nextMonth = expect(schedule(adminToken, patient.id, both.id, "2027-01-31T23:00:00Z"), 201);
            var asPatient = expect(schedule(adminToken, both.id, doctor.id, "2027-01-08T11:00:00Z"), 201);
            var samePatientLater = expect(schedule(adminToken, patient.id, doctor.id, "2027-01-08T12:00:00Z"), 201);
            long canceled = expect(schedule(adminToken, patient.id, both.id, "2027-01-09T08:00:00Z"), 201).path("id").asLong();
            long completed = expect(schedule(adminToken, patient.id, both.id, "2027-01-10T08:00:00Z"), 201).path("id").asLong();
            assertEquals(204, call("PUT", VISITS + "/" + canceled + "/cancel", adminToken, null).statusCode());
            jdbc.update("UPDATE planned_visits SET status = 'COMPLETED' WHERE id = ?", completed);

            assertCalendar(DOCTOR_APPOINTMENTS + january + "&doctorId=" + doctor.id, bothToken,
                    appointment(atStart, "2027-01-01", "Registered Patient"),
                    appointment(registered, "2027-01-08", "Registered Patient"),
                    new Visits.Appointment(unregisteredVisit, "2027-01-08", "2027-01-08T08:00:00Z", "Walk-in Patient"));
            assertCalendar(PATIENT_APPOINTMENTS + january + "&patientId=" + patient.id, bothToken,
                    appointment(asPatient, "2027-01-08", "Other Doctor"));
            assertCalendar(PATIENT_APPOINTMENTS + january, patientToken,
                    appointment(atStart, "2027-01-01", "Dual Role"),
                    appointment(registered, "2027-01-08", "Dual Role"),
                    appointment(samePatientLater, "2027-01-08", "Other Doctor"));
            assertCalendar(DOCTOR_APPOINTMENTS + january, doctorToken,
                    appointment(asPatient, "2027-01-08", "Dual Role"),
                    appointment(samePatientLater, "2027-01-08", "Registered Patient"));
            assertCalendar(DOCTOR_APPOINTMENTS + "?month=2026-12", bothToken,
                    appointment(beforeStart, "2026-12-31", "Registered Patient"));
            assertCalendar(PATIENT_APPOINTMENTS + "?month=2027-02", patientToken,
                    appointment(nextMonth, "2027-02-01", "Dual Role"));
            assertCalendar(DOCTOR_APPOINTMENTS + "?month=2027-03", bothToken);
            assertCalendar(PATIENT_APPOINTMENTS + "?month=2027-03", patientToken);
            assertDays(DAYS + january, patientToken, "2027-01-01", "2027-01-08");
        }
    }

    @Test
    void showsOnlyThePatientsScheduledDaysInTheHospitalTimezone() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET,
                     "--hms.scheduling-timezone=Europe/Bratislava")) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            Accounts accounts = server.getBean(Accounts.class);
            Accounts.User admin = accounts.bootstrap("admin@example.org", "Administrator", PASSWORD);
            Accounts.User doctor = accounts.create(admin.id, "doctor@example.org", "Doctor", PASSWORD,
                    Set.of(Accounts.Role.DOCTOR));
            Accounts.User patient = accounts.create(admin.id, "patient@example.org", "Patient", PASSWORD,
                    Set.of(Accounts.Role.PATIENT));
            Accounts.User other = accounts.create(admin.id, "other@example.org", "Other patient", PASSWORD,
                    Set.of(Accounts.Role.PATIENT));
            String adminToken = login(admin.email);
            String doctorToken = login(doctor.email);
            String patientToken = login(patient.email);
            String otherToken = login(other.email);
            String december = DAYS + "?month=2026-12";

            assertEquals(401, call("GET", december, null, null).statusCode());
            assertEquals(401, call("GET", december, "A".repeat(43), null).statusCode());
            assertEquals(403, call("GET", december, doctorToken, null).statusCode());
            assertEquals(403, call("GET", december, adminToken, null).statusCode());
            for (String invalid : new String[]{"", "?month=", "?month=2026-2", "?month=2026-13", "?month=0000-01"}) {
                assertEquals(400, call("GET", DAYS + invalid, patientToken, null).statusCode());
            }

            String utc = "2026-12-07T10:00:00Z";
            assertEquals(401, schedule(null, patient.id, doctor.id, utc).statusCode());
            assertEquals(403, schedule(doctorToken, patient.id, doctor.id, utc).statusCode());
            assertEquals(403, schedule(patientToken, patient.id, doctor.id, utc).statusCode());
            assertEquals(400, schedule(adminToken, doctor.id, doctor.id, utc).statusCode());
            assertEquals(400, schedule(adminToken, patient.id, patient.id, utc).statusCode());
            assertEquals(400, schedule(adminToken, patient.id, doctor.id, "2026-12-07T10:00:00").statusCode());

            assertEquals("SCHEDULED", expect(schedule(adminToken, patient.id, doctor.id, utc), 201).path("status").asText());
            expect(schedule(adminToken, patient.id, doctor.id, "2026-12-07T12:00:00+01:00"), 201);
            expect(schedule(adminToken, patient.id, doctor.id, "2026-11-30T23:00:00Z"), 201);
            expect(schedule(adminToken, patient.id, doctor.id, "2026-11-30T22:59:59.999999999Z"), 201);
            expect(schedule(adminToken, patient.id, doctor.id, "2026-12-31T23:00:00Z"), 201);
            expect(schedule(adminToken, other.id, doctor.id, "2026-12-09T10:00:00Z"), 201);
            long canceled = expect(schedule(adminToken, patient.id, doctor.id, "2026-12-08T10:00:00Z"), 201).path("id").asLong();
            long completed = expect(schedule(adminToken, patient.id, doctor.id, "2026-12-10T10:00:00Z"), 201).path("id").asLong();
            server.getBean(JdbcTemplate.class).update("UPDATE planned_visits SET status = 'COMPLETED' WHERE id = ?", completed);

            String cancel = VISITS + "/" + canceled + "/cancel";
            assertEquals(403, call("PUT", cancel, patientToken, null).statusCode());
            assertDays(december, patientToken, "2026-12-01", "2026-12-07", "2026-12-08");
            assertEquals(204, call("PUT", cancel, adminToken, null).statusCode());
            assertEquals(204, call("PUT", cancel, adminToken, null).statusCode());
            assertEquals(409, call("PUT", VISITS + "/" + completed + "/cancel", adminToken, null).statusCode());
            assertEquals(404, call("PUT", VISITS + "/999999/cancel", adminToken, null).statusCode());

            assertDays(december + "&patientId=" + other.id, patientToken, "2026-12-01", "2026-12-07");
            assertDays(december, otherToken, "2026-12-09");
            assertDays(DAYS + "?month=2026-11", patientToken, "2026-11-30");
            assertDays(DAYS + "?month=2027-01", patientToken, "2027-01-01");
            assertDays(DAYS + "?month=2027-02", patientToken);
        }
    }

    private HttpResponse<String> schedule(String token, long patient, long doctor, String at) throws Exception {
        return call("POST", VISITS, token, Map.of("patientId", patient, "doctorId", doctor, "scheduledAt", at));
    }

    private void assertDays(String path, String token, String... days) throws Exception {
        assertEquals(JSON.createObjectNode().set("dates", JSON.valueToTree(days)), expect(call("GET", path, token, null), 200));
    }

    private static Visits.Appointment appointment(JsonNode saved, String date, String counterpart) {
        return new Visits.Appointment(saved.path("id").asLong(), date, saved.path("scheduledAt").asText(), counterpart);
    }

    private void assertCalendar(String path, String token, Visits.Appointment... entries) throws Exception {
        JsonNode response = expect(call("GET", path, token, null), 200);
        assertEquals("Europe/Bratislava", response.path("schedulingTimezone").asText());
        var actual = response.path("appointments");
        assertEquals(entries.length, actual.size());
        for (int i = 0; i < entries.length; i++) {
            assertEquals(entries[i], JSON.treeToValue(actual.get(i), Visits.Appointment.class));
        }
    }

    private String login(String email) throws Exception {
        return expect(call("POST", "/api/auth/login", null, Map.of("email", email, "password", PASSWORD)), 200)
                .path("token").asText();
    }

    private HttpResponse<String> call(String method, String path, String token, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if (body != null) builder.header("Content-Type", "application/json");
        return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
