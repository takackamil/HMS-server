package hms;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
final class Api {
    private static final String AUTH = HttpHeaders.AUTHORIZATION;
    private static final Pattern BEARER = Pattern.compile("(?i:Bearer) ([a-zA-Z0-9_-]{43})");
    private static final int MAX_BODY_BYTES = 8192;
    private final Semaphore publicAuthSlots = new Semaphore(4);
    private final Accounts accounts;
    private final ObjectMapper json;

    Api(Accounts accounts, ObjectMapper json) {
        this.accounts = accounts;
        this.json = json;
    }

    @PostMapping("/auth/register")
    ResponseEntity<Accounts.User> register(HttpServletRequest request) throws IOException, SQLException {
        JsonNode body = readJson(request);
        acquireAuthSlot();
        try {
            String password = body.has("password") ? text(body, "password") : null;
            return ResponseEntity.status(201).body(accounts.register(text(body, "name"), text(body, "surname"),
                    text(body, "email"), text(body, "governmentIdNumber"), password));
        } finally {
            publicAuthSlots.release();
        }
    }

    @PostMapping("/auth/login")
    Map<String, Object> login(HttpServletRequest request) throws IOException, SQLException {
        JsonNode body = readJson(request);
        acquireAuthSlot();
        try {
            return accounts.login(text(body, "email"), text(body, "password"));
        } finally {
            publicAuthSlots.release();
        }
    }

    @GetMapping("/auth/me")
    Accounts.User me(@RequestHeader(name = AUTH, required = false) String authorization) throws SQLException {
        return accounts.authenticate(token(authorization));
    }

    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(@RequestHeader(name = AUTH, required = false) String authorization) throws SQLException {
        String token = token(authorization);
        accounts.authenticate(token);
        accounts.logout(token);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/admin/users")
    ResponseEntity<Accounts.User> createUser(@RequestHeader(name = AUTH, required = false) String authorization,
                                             HttpServletRequest request) throws IOException, SQLException {
        Accounts.User actor = admin(authorization);
        JsonNode body = readJson(request);
        Accounts.User user = accounts.create(actor.id, text(body, "email"), text(body, "displayName"),
                text(body, "password"), roles(body));
        return ResponseEntity.created(URI.create("/api/admin/users/" + user.id)).body(user);
    }

    @GetMapping("/admin/users")
    UsersPage listUsers(@RequestHeader(name = AUTH, required = false) String authorization,
                        @RequestParam(required = false) String after,
                        @RequestParam(required = false) String limit) throws SQLException {
        admin(authorization);
        long cursor = number(after == null ? "0" : after, 0, Long.MAX_VALUE);
        int size = (int) number(limit == null ? "50" : limit, 1, 100);
        List<Accounts.User> users = accounts.list(cursor, size + 1);
        boolean more = users.size() > size;
        return new UsersPage(more ? users.subList(0, size) : users, more ? users.get(size - 1).id : null);
    }

    @GetMapping("/admin/users/{id:[0-9]+}")
    Accounts.User getUser(@RequestHeader(name = AUTH, required = false) String authorization,
                          @PathVariable String id) throws SQLException {
        admin(authorization);
        return accounts.get(number(id, 1, Long.MAX_VALUE));
    }

    @PutMapping("/admin/users/{id:[0-9]+}/roles")
    Accounts.User replaceRoles(@RequestHeader(name = AUTH, required = false) String authorization,
                               @PathVariable String id, HttpServletRequest request) throws IOException, SQLException {
        Accounts.User actor = admin(authorization);
        return accounts.replaceRoles(actor.id, number(id, 1, Long.MAX_VALUE), roles(readJson(request)));
    }

    record UsersPage(List<Accounts.User> users, Long nextAfter) {}

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, String>> apiError(ApiException error) {
        var response = ResponseEntity.status(error.status);
        if (error.status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        if (error.status == 429) response.header(HttpHeaders.RETRY_AFTER, "1");
        return response.body(Map.of("error", error.getMessage()));
    }

    private Accounts.User admin(String authorization) throws SQLException {
        Accounts.User user = accounts.authenticate(token(authorization));
        Accounts.requireAdmin(user);
        return user;
    }

    private static String token(String authorization) {
        Matcher bearer = BEARER.matcher(authorization == null ? "" : authorization);
        if (!bearer.matches()) throw new ApiException(401, "Bearer token required");
        return bearer.group(1);
    }

    private void acquireAuthSlot() {
        if (!publicAuthSlots.tryAcquire()) throw new ApiException(429, "Too many concurrent authentication requests");
    }

    private JsonNode readJson(HttpServletRequest request) throws IOException {
        String type = request.getContentType();
        if (type == null || !type.split(";", 2)[0].strip().equalsIgnoreCase(MediaType.APPLICATION_JSON_VALUE)) {
            throw new ApiException(415, "Content-Type must be application/json");
        }
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) throw new ApiException(413, "Request body is too large");
        try {
            JsonNode body = json.readTree(bytes);
            if (body == null || !body.isObject()) throw new ApiException(400, "A JSON object is required");
            return body;
        } catch (JsonProcessingException error) {
            throw new ApiException(400, "Invalid JSON");
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isTextual()) throw new ApiException(400, field + " must be a string");
        return node.textValue();
    }

    private static Set<Accounts.Role> roles(JsonNode body) {
        JsonNode node = body.path("roles");
        String message = "Provide one or more distinct roles: ADMIN, DOCTOR, NME, PATIENT";
        if (!node.isArray() || node.isEmpty() || node.size() > Accounts.Role.values().length) {
            throw new ApiException(400, message);
        }
        Set<Accounts.Role> selection = EnumSet.noneOf(Accounts.Role.class);
        for (JsonNode value : node) {
            try {
                if (!selection.add(Accounts.Role.valueOf(value.asText()))) throw new ApiException(400, message);
            } catch (IllegalArgumentException error) {
                throw new ApiException(400, message);
            }
        }
        return selection;
    }

    private static long number(String value, long min, long max) {
        try {
            long number = Long.parseLong(value);
            if (number >= min && number <= max && value.matches("[0-9]+")) return number;
        } catch (NumberFormatException ignored) {
            // Values outside the supported numeric range produce the same validation error.
        }
        throw new ApiException(400, "Invalid numeric parameter");
    }
}
