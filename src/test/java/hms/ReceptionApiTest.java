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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReceptionApiTest {
    private static final String PASSWORD = "a local test passphrase";
    private static final String RECEPTION = "/api/reception";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private URI base;

    @Test
    void managesIntakeAndSchedulingWithReadOnlyClinicalAccess() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET,
                     "--hms.scheduling-timezone=Europe/Bratislava", "--hms.browser-origin=http://localhost:5173")) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            var accounts = server.getBean(Accounts.class);
            var jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var doctor = accounts.create(admin.id, "doctor@example.org", "Doctor", PASSWORD, Set.of(Accounts.Role.DOCTOR));
            var registered = accounts.register("Ana", "Novak", "ana@example.org", "01234", PASSWORD);
            String adminToken = login(admin.email);
            String doctorToken = login(doctor.email);
            var createdReception = expect(call("POST", "/api/admin/users", adminToken,
                    Map.of("email", "reception@example.org", "displayName", "Reception", "password", PASSWORD,
                            "roles", List.of("RECEPTION"))), 201);
            assertEquals("RECEPTION", createdReception.path("roles").get(0).asText());
            String token = login("reception@example.org");
            assertEquals(401, call("GET", RECEPTION + "/medications", null, null).statusCode());
            assertEquals(403, call("GET", RECEPTION + "/medications", doctorToken, null).statusCode());
            assertEquals(401, call("GET", RECEPTION + "/config", null, null).statusCode());
            assertEquals(403, call("GET", RECEPTION + "/config", doctorToken, null).statusCode());
            assertEquals("Europe/Bratislava", expect(call("GET", RECEPTION + "/config", token, null), 200)
                    .path("schedulingTimezone").asText());
            var preflight = client.send(HttpRequest.newBuilder(base.resolve(RECEPTION + "/visits"))
                    .header("Origin", "http://localhost:5173").header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "authorization,content-type,idempotency-key")
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, preflight.statusCode());
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Headers").orElseThrow().contains("idempotency-key"));

            var intake = Map.of("name", " Eva ", "surname", " Novak ", "governmentIdNumber", "00789");
            assertEquals(403, call("POST", RECEPTION + "/patients", doctorToken, intake).statusCode());
            var patient = expect(call("POST", RECEPTION + "/patients", token, intake), 201);
            long id = patient.path("id").asLong();
            assertEquals("unregistered", patient.path("kind").asText());
            assertEquals("Eva Novak", patient.path("displayName").asText());
            assertEquals(3, patient.size());
            assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM users", Long.class));
            var search = expect(call("POST", RECEPTION + "/patients/lookup", token, Map.of("surname", "Novak")), 200);
            assertEquals(2, search.path("patients").size());
            assertEquals(patient, expect(call("POST", RECEPTION + "/patients/lookup", token,
                    Map.of("governmentIdNumber", "00789")), 200).path("patients").get(0));
            assertTrue(expect(call("POST", RECEPTION + "/patients/lookup", token,
                    Map.of("governmentIdNumber", "789")), 200).path("patients").isEmpty());
            assertEquals(doctor.id, expect(call("GET", RECEPTION + "/doctors", token, null), 200)
                    .path("doctors").get(0).path("id").asLong());

            String doctorRecord = "/api/doctor/unregistered-patients/" + id;
            String receptionRecords = RECEPTION + "/patients/unregistered/" + id + "/records";
            assertEquals(403, call("GET", doctorRecord + "/visit-context", doctorToken, null).statusCode());
            assertTrue(expect(call("GET", receptionRecords, token, null), 200).path("records").isEmpty());
            assertEquals(403, call("GET", receptionRecords, doctorToken, null).statusCode());
            String month = (Year.now().getValue() + 2) + "-05";
            String time = month + "-08T10:00:00Z";
            var appointment = Map.of("kind", "unregistered", "patientId", id, "doctorId", doctor.id, "scheduledAt", time);
            assertEquals(403, call("POST", RECEPTION + "/visits", doctorToken, appointment).statusCode());
            assertEquals("unregistered", expect(call("POST", RECEPTION + "/visits", token, appointment), 201)
                    .path("kind").asText());
            assertEquals(200, call("GET", doctorRecord + "/visit-context", doctorToken, null).statusCode());
            String key = UUID.randomUUID().toString();
            var registeredAppointment = Map.of("kind", "registered", "patientId", registered.id,
                    "doctorId", doctor.id, "scheduledAt", month + "-08T10:15:00Z");
            assertEquals(400, call("POST", RECEPTION + "/visits", token, registeredAppointment, "bad-key").statusCode());
            JsonNode booked = expect(call("POST", RECEPTION + "/visits", token, registeredAppointment, key), 201);
            assertEquals("registered", booked.path("kind").asText());
            assertEquals(booked, expect(call("POST", RECEPTION + "/visits", token,
                    Map.of("kind", "registered", "patientId", registered.id, "doctorId", doctor.id,
                            "scheduledAt", month + "-08T12:15:00+02:00"), key), 201));
            assertEquals(409, call("POST", RECEPTION + "/visits", token, appointment, key).statusCode());
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM planned_visits", Long.class));
            assertEquals(400, call("POST", RECEPTION + "/visits", token,
                    Map.of("kind", "registered", "patientId", registered.id, "doctorId", admin.id, "scheduledAt", time))
                    .statusCode());
            assertEquals(month + "-08", expect(call("GET", "/api/patient/visit-days?month=" + month,
                    login(registered.email), null), 200).path("dates").get(0).asText());

            jdbc.update("INSERT INTO medications (id, name) VALUES (10, 'Example')");
            var visit = Map.of("note", "Signed report", "medicationId", 10, "requestId", UUID.randomUUID().toString());
            assertEquals(403, call("POST", doctorRecord + "/visits", token, visit).statusCode());
            var report = expect(call("POST", doctorRecord + "/visits", doctorToken, visit), 201);
            assertEquals(report, expect(call("GET", receptionRecords, token, null), 200).path("records").get(0));
            assertEquals(10, expect(call("GET", RECEPTION + "/medications", token, null), 200)
                    .path("medications").get(0).path("id").asLong());
            assertEquals(405, call("POST", RECEPTION + "/medications", token, Map.of("name", "Changed")).statusCode());
            assertEquals(403, call("POST", "/api/admin/visits", token, appointment).statusCode());
            assertEquals(204, call("PUT", "/api/admin/visits/" + booked.path("id").asLong() + "/cancel", adminToken,
                    null).statusCode());
            assertEquals(booked, expect(call("POST", RECEPTION + "/visits", token, registeredAppointment, key), 201));
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM planned_visits", Long.class));
        }
    }

    @Test
    void showsOnlyBookedLocalQuarterHoursIncludingRepeatedTimes() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET,
                     "--hms.scheduling-timezone=Europe/Bratislava")) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            var accounts = server.getBean(Accounts.class);
            var jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var doctor = accounts.create(admin.id, "doctor@example.org", "Doctor", PASSWORD, Set.of(Accounts.Role.DOCTOR));
            var patient = accounts.register("Ana", "Novak", "ana@example.org", "01234", PASSWORD);
            var receptionist = accounts.create(admin.id, "reception@example.org", "Reception", PASSWORD,
                    Set.of(Accounts.Role.RECEPTION));
            String token = login(receptionist.email), adminToken = login(admin.email), doctorToken = login(doctor.email);
            String path = RECEPTION + "/doctors/" + doctor.id + "/availability";
            String day = "2027-01-08";
            assertEquals(401, call("GET", path + "?date=" + day, null, null).statusCode());
            assertEquals(403, call("GET", path + "?date=" + day, doctorToken, null).statusCode());
            assertEquals(403, call("GET", path + "?date=" + day, adminToken, null).statusCode());
            for (String invalid : List.of("", "?date=", "?date=2027-1-08", "?date=2027-02-29", "?date=0000-01-01")) {
                assertEquals(400, call("GET", path + invalid, token, null).statusCode());
            }
            assertEquals(404, call("GET", RECEPTION + "/doctors/" + patient.id + "/availability?date=" + day,
                    token, null).statusCode());
            assertBooked(path, day, token);

            var walkIn = expect(call("POST", RECEPTION + "/patients", token, Map.of("name", "Walk-in", "surname", "Patient")), 201);
            expect(call("POST", RECEPTION + "/visits", token, booking("unregistered", walkIn.path("id").asLong(),
                    doctor.id, "2027-01-08T08:30:00Z")), 201);
            scheduleAdmin(adminToken, patient.id, doctor.id, "2027-01-07T22:45:00Z");
            scheduleAdmin(adminToken, patient.id, doctor.id, "2027-01-07T23:00:00Z");
            scheduleAdmin(adminToken, patient.id, doctor.id, "2027-01-08T23:00:00Z");
            scheduleAdmin(adminToken, patient.id, doctor.id, "2027-01-08T08:43:00Z");
            long canceled = scheduleAdmin(adminToken, patient.id, doctor.id, "2027-01-08T09:00:00Z");
            long completed = scheduleAdmin(adminToken, patient.id, doctor.id, "2027-01-08T10:00:00Z");
            cancel(adminToken, canceled);
            jdbc.update("UPDATE planned_visits SET status = 'COMPLETED' WHERE id = ?", completed);
            assertBooked(path, day, token, "00:00", "09:30");
            assertBooked(path, "2027-01-07", token, "23:45");
            assertBooked(path, "2027-01-09", token, "00:00");

            long early = scheduleAdmin(adminToken, patient.id, doctor.id, "2026-10-25T00:30:00Z");
            long late = scheduleAdmin(adminToken, patient.id, doctor.id, "2026-10-25T01:30:00Z");
            assertBooked(path, "2026-10-25", token, "02:30");
            cancel(adminToken, early);
            assertBooked(path, "2026-10-25", token, "02:30");
            cancel(adminToken, late);
            assertBooked(path, "2026-10-25", token);
        }
    }

    @Test
    void concurrentEntryPointsCannotBookTheSameDoctorAndInstant() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET)) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            var accounts = server.getBean(Accounts.class);
            var jdbc = server.getBean(JdbcTemplate.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var doctor = accounts.create(admin.id, "doctor@example.org", "Doctor", PASSWORD, Set.of(Accounts.Role.DOCTOR));
            var patient = accounts.register("Ana", "Novak", "ana@example.org", "01234", PASSWORD);
            var receptionist = accounts.create(admin.id, "reception@example.org", "Reception", PASSWORD,
                    Set.of(Accounts.Role.RECEPTION));
            String reception = login(receptionist.email), adminToken = login(admin.email), doctorToken = login(doctor.email);
            String scheduledAt = (Year.now().getValue() + 2) + "-05-08T10:00:00Z";
            var walkIn = expect(call("POST", RECEPTION + "/patients", reception, Map.of("name", "Walk-in", "surname", "Patient")), 201);
            var unregisteredBooking = booking("unregistered", walkIn.path("id").asLong(), doctor.id, scheduledAt);
            var registeredBooking = Map.of("patientId", patient.id, "doctorId", doctor.id, "scheduledAt", scheduledAt);
            String key = UUID.randomUUID().toString();
            var adminRequest = client.sendAsync(request("POST", "/api/admin/visits", adminToken, registeredBooking, null),
                    HttpResponse.BodyHandlers.ofString());
            var receptionRequest = client.sendAsync(request("POST", RECEPTION + "/visits", reception, unregisteredBooking, key),
                    HttpResponse.BodyHandlers.ofString());
            var adminResponse = adminRequest.get();
            var receptionResponse = receptionRequest.get();
            List<Integer> statuses = List.of(adminResponse.statusCode(), receptionResponse.statusCode());
            assertEquals(List.of(201, 409), statuses.stream().sorted().toList());
            var conflict = adminResponse.statusCode() == 409 ? adminResponse : receptionResponse;
            assertTrue(expect(conflict, 409).path("error").asText().contains("already booked"));
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM planned_visits", Long.class));

            var followUp = Map.of("patient", Map.of("name", "Another", "surname", "Patient"),
                    "note", "This report should roll back", "followUpAt", scheduledAt, "requestId", UUID.randomUUID().toString());
            assertEquals(409, call("POST", "/api/doctor/unregistered-patients/visits", doctorToken, followUp).statusCode());
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM patient_history", Long.class));
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM unregistered_patients", Long.class));

            if (receptionResponse.statusCode() == 409) {
                cancel(adminToken, expect(adminResponse, 201).path("id").asLong());
                receptionResponse = call("POST", RECEPTION + "/visits", reception, unregisteredBooking, key);
            }
            var booked = expect(receptionResponse, 201);
            assertEquals(booked, expect(call("POST", RECEPTION + "/visits", reception, unregisteredBooking, key), 201));
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM planned_visits WHERE status = 'SCHEDULED'", Long.class));
        }
    }

    private static Map<String, Object> booking(String kind, long patientId, long doctorId, String at) {
        return Map.of("kind", kind, "patientId", patientId, "doctorId", doctorId, "scheduledAt", at);
    }

    private long scheduleAdmin(String token, long patient, long doctor, String at) throws Exception {
        return expect(call("POST", "/api/admin/visits", token,
                Map.of("patientId", patient, "doctorId", doctor, "scheduledAt", at)), 201).path("id").asLong();
    }

    private void cancel(String token, long visitId) throws Exception {
        assertEquals(204, call("PUT", "/api/admin/visits/" + visitId + "/cancel", token, null).statusCode());
    }

    private void assertBooked(String path, String date, String token, String... times) throws Exception {
        var result = expect(call("GET", path + "?date=" + date, token, null), 200);
        assertEquals(date, result.path("date").asText());
        assertEquals("Europe/Bratislava", result.path("schedulingTimezone").asText());
        assertEquals(JSON.valueToTree(times), result.path("bookedTimes"));
        assertEquals(3, result.size());
    }

    @Test
    void evaluatesRolesIndependentlyAndAppliesRoleChangesToExistingSessions() throws Exception {
        try (var database = new PostgresTestDatabase();
             var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET)) {
            base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
            var accounts = server.getBean(Accounts.class);
            var admin = accounts.bootstrap("admin@example.org", "Admin", PASSWORD);
            var staff = accounts.create(admin.id, "staff@example.org", "Staff", PASSWORD,
                    Set.of(Accounts.Role.PATIENT, Accounts.Role.NME));
            var patient = accounts.register("Ana", "Novak", "ana@example.org", "01234", PASSWORD);
            String adminToken = login(admin.email), token = login(staff.email);
            String roles = "/api/admin/users/" + staff.id + "/roles";
            String context = "/api/doctor/patients/" + patient.id + "/visit-context";
            String report = "/api/doctor/patients/" + patient.id + "/visits";
            String records = RECEPTION + "/patients/registered/" + patient.id + "/records";
            String calendar = "/api/patient/visit-days?month=2026-12";
            var all = List.of("DOCTOR", "NME", "PATIENT", "RECEPTION");
            assertEquals(403, call("GET", RECEPTION + "/config", token, null).statusCode());
            assertEquals(403, call("GET", context, token, null).statusCode());
            assertEquals(403, call("PUT", roles, token, Map.of("roles", all)).statusCode());
            assertEquals(JSON.valueToTree(all), expect(call("PUT", roles, adminToken, Map.of("roles", all)), 200).path("roles"));
            assertEquals(JSON.valueToTree(all), expect(call("GET", "/api/auth/me", token, null), 200).path("roles"));
            assertEquals(200, call("GET", calendar, token, null).statusCode());
            assertEquals(200, call("GET", records, token, null).statusCode());
            assertEquals(200, call("GET", RECEPTION + "/medications", token, null).statusCode());
            assertEquals(403, call("GET", context, token, null).statusCode());
            assertEquals(403, call("POST", report, token, newReport()).statusCode());

            var remaining = List.of("DOCTOR", "NME", "PATIENT");
            assertEquals(JSON.valueToTree(remaining), expect(call("PUT", roles, adminToken,
                    Map.of("roles", remaining)), 200).path("roles"));
            assertEquals(JSON.valueToTree(remaining), expect(call("GET", "/api/auth/me", token, null), 200).path("roles"));
            assertEquals(403, call("GET", records, token, null).statusCode());
            assertEquals(403, call("GET", RECEPTION + "/medications", token, null).statusCode());
            assertEquals(403, call("GET", RECEPTION + "/config", token, null).statusCode());
            assertEquals(200, call("GET", calendar, token, null).statusCode());
            assertEquals(204, call("PUT", "/api/admin/patients/" + patient.id + "/doctors/" + staff.id,
                    adminToken, null).statusCode());
            assertEquals(200, call("GET", context, token, null).statusCode());
            assertEquals(201, call("POST", report, token, newReport()).statusCode());

            expect(call("PUT", roles, adminToken, Map.of("roles", List.of("RECEPTION"))), 200);
            assertEquals(200, call("GET", records, token, null).statusCode());
            assertEquals(200, call("GET", RECEPTION + "/medications", token, null).statusCode());
            assertEquals(403, call("POST", report, token, newReport()).statusCode());
            assertEquals(403, call("GET", calendar, token, null).statusCode());
        }
    }

    private static Map<String, String> newReport() {
        return Map.of("note", "Signed report", "requestId", UUID.randomUUID().toString());
    }

    private String login(String email) throws Exception {
        return expect(call("POST", "/api/auth/login", null, Map.of("email", email, "password", PASSWORD)), 200)
                .path("token").asText();
    }

    private HttpResponse<String> call(String method, String path, String token, Object body) throws Exception {
        return call(method, path, token, body, null);
    }

    private HttpResponse<String> call(String method, String path, String token, Object body, String key) throws Exception {
        return client.send(request(method, path, token, body, key), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String token, Object body, String key) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
    }

    private static JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
