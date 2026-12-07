package hms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AdminApiTest {
    private static final String USERS = "/api/admin/users";
    private static final String ME = "/api/auth/me";
    private static final String REGISTER = "/api/auth/register";
    private static final String ORIGIN = "http://localhost:5173";
    private static final String PASSWORD = "a local test passphrase";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private URI base;

    @Test
    void registersPatientsAndKeepsGovernmentIdsOutOfTheApi() throws Exception {
        Map<String, Object> input = new HashMap<>(Map.of("name", " Alex ", "surname", "Morgan",
                "email", "Alex@example.org", "governmentIdNumber", "00123456"));

        try (var database = new PostgresTestDatabase(); var server = start(database)) {
            server.getBean(Accounts.class).bootstrap("admin@example.org", "Administrator", PASSWORD);
            for (String required : input.keySet()) {
                Map<String, Object> incomplete = new HashMap<>(input);
                incomplete.remove(required);
                assertEquals(400, request("POST", REGISTER, null, incomplete).statusCode());
            }
            input.put("roles", List.of("ADMIN", "DOCTOR"));
            JsonNode patient = expect(request("POST", REGISTER, null, input), 201);
            assertEquals("Alex Morgan", patient.path("displayName").asText());
            assertEquals("alex@example.org", patient.path("email").asText());
            assertEquals(JSON.valueToTree(List.of("PATIENT")), patient.path("roles"));
            assertFalse(patient.has("governmentIdNumber"));
            assertEquals(409, request("POST", REGISTER, null, input).statusCode());
            assertEquals(401, request("POST", "/api/auth/login", null,
                    Map.of("email", input.get("email"), "password", PASSWORD)).statusCode());
            assertEquals(patient, expect(request("GET", USERS + "/" + patient.path("id").asLong(),
                    login("admin@example.org"), null), 200));

            try (var connection = server.getBean(DataSource.class).getConnection();
                 var statement = connection.prepareStatement("SELECT name, surname, government_id_number " +
                         "FROM patient_registrations WHERE user_id = ?")) {
                statement.setLong(1, patient.path("id").asLong());
                try (var result = statement.executeQuery()) {
                    assertEquals(true, result.next());
                    assertEquals("Alex", result.getString("name"));
                    assertEquals("Morgan", result.getString("surname"));
                    assertEquals("00123456", result.getString("government_id_number"));
                }
            }

            input.put("email", "second@example.org");
            input.put("governmentIdNumber", "A0023456");
            input.put("password", PASSWORD);
            JsonNode second = expect(request("POST", REGISTER, null, input), 201);
            String token = login("second@example.org");
            assertEquals(second, expect(request("GET", ME, token, null), 200));
            assertEquals(403, request("GET", USERS, token, null).statusCode());
        }
    }

    @Test
    void managesMultiRoleAccountsAndPersistsThemAcrossRestarts() throws Exception {
        try (var database = new PostgresTestDatabase()) {
            String token = provisionAndUpdateUser(database);
            try (var server = start(database)) {
                assertEquals(JSON.valueToTree(List.of("DOCTOR", "PATIENT")),
                        expect(request("GET", ME, token, null), 200).path("roles"));
                String freshToken = login("MixedCase@example.org");
                assertEquals(204, request("POST", "/api/auth/logout", freshToken, null).statusCode());
                assertEquals(401, request("GET", ME, freshToken, null).statusCode());
            }
        }
    }

    private String provisionAndUpdateUser(PostgresTestDatabase database) throws Exception {
        String email = "MixedCase@example.org";
        try (var server = start(database)) {
            Accounts accounts = server.getBean(Accounts.class);
            Accounts.User admin = accounts.bootstrap("admin@example.org", "Administrator", PASSWORD);
            assertEquals(409, assertThrows(ApiException.class,
                    () -> accounts.bootstrap("second@example.org", "Duplicate Bootstrap", PASSWORD)).status);

            HttpResponse<String> preflight = request("OPTIONS", USERS, null, null);
            assertEquals(200, preflight.statusCode());
            assertEquals(ORIGIN, preflight.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            Map<String, Object> input = Map.of("email", email, "displayName", "Multi-role user", "password", PASSWORD,
                    "roles", List.of("ADMIN", "DOCTOR", "NME", "PATIENT"));
            assertEquals(401, request("POST", USERS, null, input).statusCode());
            assertEquals(401, request("POST", "/api/auth/login", null,
                    Map.of("email", admin.email, "password", "wrong password")).statusCode());
            String adminToken = login(admin.email);
            assertEquals(409, request("PUT", USERS + "/" + admin.id + "/roles", adminToken,
                    Map.of("roles", List.of("PATIENT"))).statusCode());
            assertEquals(400, request("PUT", USERS + "/" + admin.id + "/roles", adminToken,
                    Map.of("roles", List.of("ADMIN", "ADMIN"))).statusCode());

            HttpResponse<String> created = request("POST", USERS, adminToken, input);
            JsonNode user = expect(created, 201);
            assertEquals("mixedcase@example.org", user.path("email").asText());
            assertEquals(JSON.valueToTree(input.get("roles")), user.path("roles"));
            assertFalse(user.has("password"));
            String location = created.headers().firstValue("Location").orElseThrow();
            assertEquals(user, expect(request("GET", location, adminToken, null), 200));
            assertEquals(409, request("POST", USERS, adminToken, input).statusCode());

            String token = login(email);
            JsonNode page = expect(request("GET", USERS + "?limit=1", token, null), 200);
            assertEquals(admin.id, page.path("nextAfter").asLong());
            assertEquals(user, expect(request("GET", USERS + "?after=" + admin.id, token, null), 200)
                    .path("users").get(0));
            expect(request("PUT", location + "/roles", adminToken, Map.of("roles", List.of("DOCTOR", "PATIENT"))), 200);
            assertEquals(403, request("GET", USERS, token, null).statusCode());
            assertEquals(403, request("POST", USERS, token, input).statusCode());
            return token;
        }
    }

    private ConfigurableApplicationContext start(PostgresTestDatabase database) {
        var server = (ServletWebServerApplicationContext) database.start(WebApplicationType.SERVLET,
                "--hms.browser-origin=" + ORIGIN);
        base = URI.create("http://127.0.0.1:" + server.getWebServer().getPort());
        return server;
    }

    private String login(String email) throws Exception {
        return expect(request("POST", "/api/auth/login", null, Map.of("email", email, "password", PASSWORD)), 200)
                .path("token").asText();
    }

    private HttpResponse<String> request(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(path)).header("Origin", ORIGIN);
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (method.equals("OPTIONS")) request.header("Access-Control-Request-Method", "POST");
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() :
                HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
