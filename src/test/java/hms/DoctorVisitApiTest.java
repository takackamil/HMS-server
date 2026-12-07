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
import java.time.Year;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DoctorVisitApiTest {
    private static final String PASSWORD = "a local test passphrase";
    private static final String PATIENTS = "/api/doctor/patients";
    private static final String UNREGISTERED = "/api/doctor/unregistered-patients";
    private static final String LOOKUP = PATIENTS + "/lookup";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private URI base;

    @Test
    void createsAndRevisitsUnregisteredPatientsWithoutUserAccounts() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET)) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            Accounts accounts = server.getBean(Accounts.class);
            JdbcTemplate jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var doctor = accounts.create(admin.id, "doctor@example.org", "Treating Doctor", PASSWORD,
                    Set.of(Accounts.Role.DOCTOR));
            var otherDoctor = accounts.create(admin.id, "other@example.org", "Other Doctor", PASSWORD,
                    Set.of(Accounts.Role.DOCTOR));
            var registered = accounts.register("Ana", "Novak", "ana@example.org", "001234", PASSWORD);
            String token = login(doctor.email);
            String otherToken = login(otherDoctor.email);
            String nonDoctor = login(admin.email);
            String firstVisit = UNREGISTERED + "/visits";
            jdbc.update("INSERT INTO medications (id, name) VALUES (10, 'Example')");
            assertEquals(401, call("GET", "/api/doctor/medications", null, null).statusCode());
            assertEquals(403, call("GET", "/api/doctor/medications", nonDoctor, null).statusCode());
            assertEquals(10, expect(call("GET", "/api/doctor/medications", token, null), 200)
                    .path("medications").get(0).path("id").asLong());

            String followUp = (Year.now().getValue() + 2) + "-01-07T23:30:00Z";
            String requestId = UUID.randomUUID().toString();
            var input = Map.of("patient", identity("001234"), "note", "First clinical visit",
                    "medicationId", 10, "followUpAt", followUp, "requestId", requestId);
            assertEquals(401, call("POST", firstVisit, null, input).statusCode());
            assertEquals(403, call("POST", firstVisit, nonDoctor, input).statusCode());
            jdbc.execute("ALTER TABLE planned_visits ADD CONSTRAINT reject_unregistered_follow_up CHECK (false) NOT VALID");
            assertEquals(500, call("POST", firstVisit, token, input).statusCode());
            for (String table : new String[]{"unregistered_patients", "patient_history", "planned_visits", "doctor_visit_requests"}) {
                assertEquals(0L, count(jdbc, table), table);
            }
            jdbc.execute("ALTER TABLE planned_visits DROP CONSTRAINT reject_unregistered_follow_up");

            JsonNode saved = expect(call("POST", firstVisit, token, input), 201);
            assertEquals("Treating Doctor", saved.path("doctorDisplayName").asText());
            assertEquals(10, saved.path("medication").path("id").asLong());
            assertEquals(saved, expect(call("POST", firstVisit, token, input), 201));
            assertEquals(409, call("POST", firstVisit, token, Map.of("patient", identity("1234"), "note",
                    "First clinical visit", "medicationId", 10, "followUpAt", followUp, "requestId", requestId)).statusCode());
            assertEquals(1L, count(jdbc, "unregistered_patients"));
            assertEquals(1L, count(jdbc, "patient_history"));
            assertEquals(1L, count(jdbc, "planned_visits"));
            assertEquals(4L, count(jdbc, "users"));
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM planned_visits WHERE patient_id IS NOT NULL", Long.class));

            JsonNode matches = expect(call("POST", LOOKUP, otherToken, Map.of("governmentIdNumber", "001234")), 200)
                    .path("patients");
            assertEquals(2, matches.size());
            assertEquals(registered.id, matches.get(0).path("id").asLong());
            assertEquals("registered", matches.get(0).path("kind").asText());
            assertEquals("unregistered", matches.get(1).path("kind").asText());
            assertEquals(3, matches.get(1).size());
            assertTrue(expect(call("POST", LOOKUP, token, Map.of("governmentIdNumber", "1234")), 200)
                    .path("patients").isEmpty());
            long unregisteredId = matches.get(1).path("id").asLong();
            assertEquals(unregisteredId, jdbc.queryForObject("SELECT unregistered_patient_id FROM planned_visits", Long.class));
            assertEquals(java.time.Instant.parse(followUp), jdbc.queryForObject("SELECT scheduled_at FROM planned_visits",
                    (row, index) -> row.getObject(1, java.time.OffsetDateTime.class).toInstant()));

            String context = UNREGISTERED + "/" + unregisteredId + "/visit-context";
            String returns = UNREGISTERED + "/" + unregisteredId + "/visits";
            var returning = Map.of("note", "Returning visit", "requestId", UUID.randomUUID().toString());
            assertEquals(403, call("GET", context, otherToken, null).statusCode());
            assertEquals(403, call("POST", returns, otherToken, returning).statusCode());
            assertEquals(saved, expect(call("GET", context, token, null), 200).path("lastVisit"));
            JsonNode next = expect(call("POST", returns, token, returning), 201);
            assertTrue(next.path("medication").isNull());
            assertEquals(next, expect(call("POST", returns, token, returning), 201));
            assertEquals(next, expect(call("GET", context, token, null), 200).path("lastVisit"));
            assertEquals(2L, count(jdbc, "patient_history"));
            assertEquals(1L, count(jdbc, "planned_visits"));

            expect(call("POST", firstVisit, token, Map.of("patient", Map.of("name", "Eva", "surname", "Novak"),
                    "note", "No identifier provided", "requestId", UUID.randomUUID().toString())), 201);
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT count(*) FROM unregistered_patients WHERE government_id_digest IS NULL", Long.class));
        }
    }

    @Test
    void searchesByAnyExactFieldWithoutGrantingClinicalAccess() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET)) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            Accounts accounts = server.getBean(Accounts.class);
            JdbcTemplate jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var doctor = accounts.create(admin.id, "doctor@example.org", "Doctor", PASSWORD, Set.of(Accounts.Role.DOCTOR));
            var ana = accounts.register("Ana", "Novak", "ana@example.org", "001234", PASSWORD);
            var otherAna = accounts.register("Ana", "Kovac", "other@example.org", "1234", PASSWORD);
            var otherNovak = accounts.register("Ela", "Novak", "ela@example.org", "00999", PASSWORD);
            String token = login(doctor.email);

            assertLookup(token, Map.of("name", " Ana ", "surname", " \t "), ana.id, otherAna.id);
            assertLookup(token, Map.of("surname", "Novak"), ana.id, otherNovak.id);
            assertLookup(token, Map.of("governmentIdNumber", " 001234 "), ana.id);
            assertLookup(token, Map.of("governmentIdNumber", "1234"), otherAna.id);
            assertLookup(token, Map.of("name", "Ana", "surname", "Novak"), ana.id);
            assertLookup(token, identity("001234"), ana.id);
            assertLookup(token, Map.of("name", "Ana", "governmentIdNumber", "00999"));
            assertLookup(token, Map.of("surname", "Missing"));
            assertEquals(400, call("POST", LOOKUP, token, Map.of()).statusCode());
            assertEquals(400, call("POST", LOOKUP, token, Map.of("name", " ", "surname", "\t")).statusCode());
            jdbc.update("DELETE FROM patient_lookup_limits WHERE actor_id = ?", doctor.id);
            assertEquals(400, call("POST", LOOKUP, token, Map.of("name", "Ana", "governmentIdNumber", 1234)).statusCode());
            assertEquals(400, call("POST", LOOKUP, token, JSON.createObjectNode().putNull("surname")).statusCode());

            String selected = PATIENTS + "/" + ana.id;
            assertEquals(403, call("GET", selected + "/visit-context", token, null).statusCode());
            assertEquals(403, call("POST", selected + "/visits", token,
                    Map.of("note", "Private", "requestId", UUID.randomUUID().toString())).statusCode());
            assertEquals(0L, count(jdbc, "patient_care_assignments"));

            jdbc.update("""
                    WITH users_added AS (
                        INSERT INTO users (email, display_name, password_salt, password_hash)
                        SELECT 'shared' || n || '@example.org', 'Shared Patient', ''::bytea, ''::bytea
                        FROM generate_series(1, 21) AS n
                        RETURNING id
                    ), registrations_added AS (
                        INSERT INTO patient_registrations (user_id, name, surname, government_id_number)
                        SELECT id, 'Shared', 'Patient', 'test' || id FROM users_added RETURNING user_id
                    )
                    INSERT INTO user_roles (user_id, role) SELECT user_id, 'PATIENT' FROM registrations_added
                    """);
            JsonNode broad = expect(call("POST", LOOKUP, token, Map.of("name", "Shared")), 400);
            assertTrue(broad.path("error").asText().contains("Add another search field"));
        }
    }

    @Test
    void authorizesExactLookupAndSavesReportsWithAtomicIdempotentFollowUps() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET,
                     "--hms.scheduling-timezone=Europe/Bratislava")) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            Accounts accounts = server.getBean(Accounts.class);
            JdbcTemplate jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var doctor = accounts.create(admin.id, "doctor@example.org", "Signing Doctor", PASSWORD,
                    Set.of(Accounts.Role.DOCTOR));
            var patient = accounts.register("Ana", "Novak", "ana@example.org", "001234", PASSWORD);
            var other = accounts.register("Ana", "Novak", "other@example.org", "1234", PASSWORD);
            String doctorToken = login(doctor.email);
            String secondSession = login(doctor.email);
            String patientToken = login(other.email);
            String adminToken = login(admin.email);
            String context = PATIENTS + "/" + patient.id + "/visit-context";
            String reports = PATIENTS + "/" + patient.id + "/visits";

            assertEquals(401, call("POST", LOOKUP, null, identity("001234")).statusCode());
            assertEquals(401, call("GET", context, "A".repeat(43), null).statusCode());
            assertEquals(401, call("POST", reports, null, Map.of()).statusCode());
            assertEquals(403, call("POST", LOOKUP, patientToken, identity("001234")).statusCode());
            assertEquals(403, call("GET", context, patientToken, null).statusCode());
            assertEquals(403, call("POST", reports, patientToken, Map.of()).statusCode());
            assertEquals(403, call("GET", context, doctorToken, null).statusCode());
            assertEquals(403, call("POST", reports, doctorToken, Map.of("note", "Private",
                    "requestId", UUID.randomUUID().toString())).statusCode());

            assertTrue(expect(call("POST", LOOKUP, doctorToken, identity("0001234")), 200).path("patients").isEmpty());
            assertTrue(expect(call("POST", LOOKUP, doctorToken,
                    Map.of("name", "ana", "surname", "Novak", "governmentIdNumber", "001234")), 200).path("patients").isEmpty());
            JsonNode match = expect(call("POST", LOOKUP, doctorToken, identity("001234")), 200).path("patients").get(0);
            assertEquals(patient.id, match.path("id").asLong());
            assertEquals("Ana Novak", match.path("displayName").asText());
            assertEquals("registered", match.path("kind").asText());
            assertEquals(3, match.size());
            assertEquals(403, call("GET", context, doctorToken, null).statusCode());
            String assignment = "/api/admin/patients/" + patient.id + "/doctors/" + doctor.id;
            assertEquals(401, call("PUT", assignment, null, null).statusCode());
            assertEquals(403, call("PUT", assignment, doctorToken, null).statusCode());
            assertEquals(204, call("PUT", assignment, adminToken, null).statusCode());
            assertEquals(200, call("GET", context, secondSession, null).statusCode());
            assertEquals(403, call("GET", PATIENTS + "/" + other.id + "/visit-context", doctorToken, null).statusCode());

            JsonNode emptyContext = expect(call("GET", context, doctorToken, null), 200);
            assertTrue(emptyContext.path("lastVisit").isNull());
            assertTrue(emptyContext.path("medications").isEmpty());
            jdbc.update("INSERT INTO medications (id, name) VALUES (10, 'First'), (20, 'Second')");
            jdbc.update("""
                    INSERT INTO patient_history (patient_id, signing_doctor_id, issued_date, medication_id)
                    VALUES (?, ?, DATE '2001-02-03', 10), (?, ?, DATE '2001-02-03', 20)
                    """, patient.id, doctor.id, patient.id, doctor.id);
            JsonNode legacy = expect(call("GET", context, doctorToken, null), 200);
            assertEquals(2, legacy.path("medications").size());
            assertTrue(legacy.path("lastVisit").path("note").isNull());
            assertEquals("2001-02-03", legacy.path("lastVisit").path("issuedDate").asText());
            assertEquals(20, legacy.path("lastVisit").path("medication").path("id").asLong());

            String unicode = "😀".repeat(4000);
            var noOptions = Map.of("note", unicode, "requestId", UUID.randomUUID().toString());
            JsonNode simple = expect(call("POST", reports, doctorToken, noOptions), 201);
            assertEquals(unicode, simple.path("note").asText());
            assertTrue(simple.path("medication").isNull());
            assertEquals(400, call("POST", reports, doctorToken, Map.of("note", unicode + "a",
                    "requestId", UUID.randomUUID().toString())).statusCode());
            assertEquals(400, call("POST", reports, doctorToken, Map.of("note", "Note",
                    "medicationId", 999, "requestId", UUID.randomUUID().toString())).statusCode());
            assertEquals(400, call("POST", reports, doctorToken, Map.of("note", "Note",
                    "followUpAt", "2001-02-03T00:00:00Z", "requestId", UUID.randomUUID().toString())).statusCode());

            String futureMonth = (Year.now().getValue() + 2) + "-01";
            String followUp = futureMonth + "-07T23:30:00Z";
            String requestId = UUID.randomUUID().toString();
            var payload = Map.of("note", "Check-up", "medicationId", 20, "followUpAt", followUp, "requestId", requestId);
            jdbc.execute("ALTER TABLE planned_visits ADD CONSTRAINT reject_test_follow_up CHECK (false) NOT VALID");
            assertEquals(500, call("POST", reports, doctorToken, payload).statusCode());
            assertEquals(3L, count(jdbc, "patient_history"));
            assertEquals(0L, count(jdbc, "planned_visits"));
            assertEquals(1L, count(jdbc, "doctor_visit_requests"));
            jdbc.execute("ALTER TABLE planned_visits DROP CONSTRAINT reject_test_follow_up");

            JsonNode saved = expect(call("POST", reports, doctorToken, payload), 201);
            assertEquals("Signing Doctor", saved.path("doctorDisplayName").asText());
            assertEquals(20, saved.path("medication").path("id").asLong());
            assertEquals(saved, expect(call("GET", context, doctorToken, null), 200).path("lastVisit"));
            jdbc.update("UPDATE medications SET name = 'Renamed' WHERE id = 20");
            assertEquals(saved, expect(call("POST", reports, doctorToken, payload), 201));
            assertEquals(409, call("POST", reports, doctorToken, Map.of("note", "Changed",
                    "medicationId", 20, "followUpAt", followUp, "requestId", requestId)).statusCode());
            assertEquals(4L, count(jdbc, "patient_history"));
            assertEquals(1L, count(jdbc, "planned_visits"));
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM sessions WHERE user_id = ?", Long.class, patient.id));
            assertEquals(JSON.valueToTree(Map.of("dates", new String[]{futureMonth + "-08"})),
                    expect(call("GET", "/api/patient/visit-days?month=" + futureMonth, login(patient.email), null), 200));

            assertEquals(204, call("DELETE", assignment, adminToken, null).statusCode());
            assertEquals(200, call("GET", context, doctorToken, null).statusCode());
            long appointment = jdbc.queryForObject("SELECT id FROM planned_visits", Long.class);
            assertEquals(204, call("PUT", "/api/admin/visits/" + appointment + "/cancel", adminToken, null).statusCode());
            assertEquals(403, call("GET", context, doctorToken, null).statusCode());
            assertEquals(403, call("POST", reports, doctorToken, payload).statusCode());
            accounts.register("Ana", "Novak", "duplicate@example.org", "001234", PASSWORD);
            assertEquals(2, expect(call("POST", LOOKUP, secondSession, identity("001234")), 200).path("patients").size());
            assertEquals(403, call("GET", context, secondSession, null).statusCode());
            jdbc.update("UPDATE patient_lookup_limits SET attempts = 10, window_start = statement_timestamp() + INTERVAL '1 minute'");
            assertEquals(429, call("POST", LOOKUP, secondSession, identity("1234")).statusCode());
            assertFalse(legacy.toString().contains("001234"));
        }
    }

    private static long count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private void assertLookup(String token, Map<String, String> criteria, long... ids) throws Exception {
        JsonNode patients = expect(call("POST", LOOKUP, token, criteria), 200).path("patients");
        assertEquals(ids.length, patients.size());
        for (int i = 0; i < ids.length; i++) {
            assertEquals(ids[i], patients.get(i).path("id").asLong());
            assertEquals(3, patients.get(i).size());
            assertEquals("registered", patients.get(i).path("kind").asText());
        }
    }

    private static Map<String, String> identity(String id) {
        return Map.of("name", "Ana", "surname", "Novak", "governmentIdNumber", id);
    }

    private String login(String email) throws Exception {
        return expect(call("POST", "/api/auth/login", null, Map.of("email", email, "password", PASSWORD)), 200)
                .path("token").asText();
    }

    private HttpResponse<String> call(String method, String path, String token, Object body) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
