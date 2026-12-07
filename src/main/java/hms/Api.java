package hms;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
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
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
final class Api {
    private static final String AUTH = HttpHeaders.AUTHORIZATION;
    private static final Pattern BEARER = Pattern.compile("(?i:Bearer) ([a-zA-Z0-9_-]{43})");
    private static final int MAX_BODY_BYTES = 8192;
    private static final int MAX_REPORT_BODY_BYTES = 64 * 1024;
    private final Semaphore publicAuthSlots = new Semaphore(4);
    private final Accounts accounts;
    private final Visits visits;
    private final DoctorVisits doctorVisits;
    private final ObjectMapper json;

    Api(Accounts accounts, Visits visits, DoctorVisits doctorVisits, ObjectMapper json) {
        this.accounts = accounts;
        this.visits = visits;
        this.doctorVisits = doctorVisits;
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

    @GetMapping("/patient/visit-days")
    VisitDays visitDays(@RequestHeader(name = AUTH, required = false) String authorization,
                        @RequestParam(required = false) String month) throws SQLException {
        long patientId = patient(authorization).id;
        return new VisitDays(visits.days(patientId, appointmentMonth(month)).stream().map(Object::toString).toList());
    }

    @GetMapping("/patient/appointments")
    Visits.AppointmentCalendar patientAppointments(@RequestHeader(name = AUTH, required = false) String authorization,
                                                   @RequestParam(required = false) String month) throws SQLException {
        return visits.patientAppointments(patient(authorization).id, appointmentMonth(month));
    }

    @GetMapping("/doctor/appointments")
    Visits.AppointmentCalendar doctorAppointments(@RequestHeader(name = AUTH, required = false) String authorization,
                                                  @RequestParam(required = false) String month) throws SQLException {
        return visits.doctorAppointments(doctor(authorization).id(), appointmentMonth(month));
    }

    private Accounts.User patient(String authorization) throws SQLException {
        Accounts.User patient = accounts.authenticate(token(authorization));
        if (!patient.roles.contains(Accounts.Role.PATIENT)) throw new ApiException(403, "Patient role required");
        return patient;
    }

    private static YearMonth appointmentMonth(String month) {
        if (month == null || !month.matches("[0-9]{4}-(0[1-9]|1[0-2])") || month.startsWith("0000")) {
            throw new ApiException(400, "month must be a valid YYYY-MM");
        }
        return YearMonth.parse(month);
    }

    record VisitDays(List<String> dates) {}

    @PostMapping("/admin/visits")
    ResponseEntity<Visits.ScheduledVisit> scheduleVisit(@RequestHeader(name = AUTH, required = false) String authorization,
                                                        HttpServletRequest request) throws IOException, SQLException {
        admin(authorization);
        JsonNode body = readJson(request);
        return ResponseEntity.status(201).body(visits.schedule(positiveId(body, "patientId"),
                positiveId(body, "doctorId"), appointmentTime(body)));
    }

    private static OffsetDateTime appointmentTime(JsonNode body) {
        try {
            return OffsetDateTime.parse(text(body, "scheduledAt"));
        } catch (DateTimeParseException error) {
            throw new ApiException(400, "scheduledAt must be an ISO-8601 timestamp with an offset");
        }
    }

    @PutMapping("/admin/visits/{id:[0-9]+}/cancel")
    ResponseEntity<Void> cancelVisit(@RequestHeader(name = AUTH, required = false) String authorization,
                                     @PathVariable String id) throws SQLException {
        admin(authorization);
        visits.cancel(number(id, 1, Long.MAX_VALUE));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/doctor/patients/lookup")
    Map<String, List<DoctorVisits.Patient>> lookupPatient(
            @RequestHeader(name = AUTH, required = false) String authorization,
            HttpServletRequest request) throws IOException, SQLException {
        DoctorVisits.Doctor doctor = doctor(authorization);
        doctorVisits.consumeLookupAttempt(doctor.id());
        return Map.of("patients", doctorVisits.lookup(doctor, lookupIdentity(readJson(request))));
    }

    @PostMapping("/reception/patients/lookup")
    Map<String, List<DoctorVisits.Patient>> receptionLookup(
            @RequestHeader(name = AUTH, required = false) String authorization,
            HttpServletRequest request) throws IOException, SQLException {
        Accounts.User receptionist = receptionist(authorization);
        doctorVisits.consumeLookupAttempt(receptionist.id);
        return Map.of("patients", doctorVisits.lookupSummaries(lookupIdentity(readJson(request))));
    }

    @PostMapping("/reception/patients")
    ResponseEntity<DoctorVisits.Patient> createReceptionPatient(
            @RequestHeader(name = AUTH, required = false) String authorization,
            HttpServletRequest request) throws IOException, SQLException {
        receptionist(authorization);
        return ResponseEntity.status(201).body(doctorVisits.createAtReception(newPatientIdentity(readJson(request))));
    }

    @GetMapping("/reception/doctors")
    Map<String, List<DoctorVisits.DoctorSummary>> receptionDoctors(
            @RequestHeader(name = AUTH, required = false) String authorization) throws SQLException {
        receptionist(authorization);
        return Map.of("doctors", doctorVisits.doctors());
    }

    @GetMapping("/reception/doctors/{doctorId:[0-9]+}/availability")
    Visits.DoctorAvailability doctorAvailability(@RequestHeader(name = AUTH, required = false) String authorization,
                                                @PathVariable String doctorId,
                                                @RequestParam(required = false) String date) throws SQLException {
        receptionist(authorization);
        return visits.availability(number(doctorId, 1, Long.MAX_VALUE), availabilityDate(date));
    }

    private static LocalDate availabilityDate(String date) {
        if (date != null && date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && !date.startsWith("0000")) {
            try {
                return LocalDate.parse(date);
            } catch (DateTimeParseException ignored) {
                // Return the same validation error for invalid calendar dates.
            }
        }
        throw new ApiException(400, "date must be a valid YYYY-MM-DD");
    }

    @PostMapping("/reception/visits")
    ResponseEntity<Visits.ReceptionAppointment> scheduleReceptionVisit(
            @RequestHeader(name = AUTH, required = false) String authorization,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) throws IOException, SQLException {
        Accounts.User receptionist = receptionist(authorization);
        JsonNode body = readJson(request);
        var patient = new DoctorVisits.PatientRef(positiveId(body, "patientId"), registeredKind(text(body, "kind")));
        UUID requestKey = idempotencyKey == null ? null : uuid(idempotencyKey, "Idempotency-Key");
        return ResponseEntity.status(201).body(visits.scheduleAtReception(receptionist.id,
                patient, positiveId(body, "doctorId"), appointmentTime(body), requestKey));
    }

    @GetMapping("/reception/config")
    Map<String, String> receptionConfig(@RequestHeader(name = AUTH, required = false) String authorization)
            throws SQLException {
        receptionist(authorization);
        return Map.of("schedulingTimezone", visits.schedulingTimezone());
    }

    @GetMapping("/reception/patients/{kind}/{id:[0-9]+}/records")
    DoctorVisits.RecordPage receptionRecords(@RequestHeader(name = AUTH, required = false) String authorization,
                                             @PathVariable String kind, @PathVariable String id,
                                             @RequestParam(required = false) String before) throws SQLException {
        receptionist(authorization);
        return doctorVisits.recordsAtReception(patientRef(id, registeredKind(kind)),
                before == null ? null : number(before, 1, Long.MAX_VALUE));
    }

    @GetMapping("/reception/medications")
    Map<String, List<DoctorVisits.Medication>> receptionMedications(
            @RequestHeader(name = AUTH, required = false) String authorization) throws SQLException {
        receptionist(authorization);
        return Map.of("medications", doctorVisits.medications());
    }

    private Accounts.User receptionist(String authorization) throws SQLException {
        Accounts.User user = accounts.authenticate(token(authorization));
        if (!user.roles.contains(Accounts.Role.RECEPTION)) throw new ApiException(403, "Reception role required");
        return user;
    }

    private static boolean registeredKind(String kind) {
        return switch (kind) {
            case "registered" -> true;
            case "unregistered" -> false;
            default -> throw new ApiException(400, "kind must be registered or unregistered");
        };
    }

    @PutMapping("/admin/patients/{id:[0-9]+}/doctors/{doctorId:[0-9]+}")
    ResponseEntity<Void> assignDoctor(@RequestHeader(name = AUTH, required = false) String authorization,
                                      @PathVariable String id, @PathVariable String doctorId) throws SQLException {
        admin(authorization);
        doctorVisits.assignDoctor(number(id, 1, Long.MAX_VALUE), number(doctorId, 1, Long.MAX_VALUE));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/admin/patients/{id:[0-9]+}/doctors/{doctorId:[0-9]+}")
    ResponseEntity<Void> removeDoctorAssignment(@RequestHeader(name = AUTH, required = false) String authorization,
                                                @PathVariable String id, @PathVariable String doctorId) throws SQLException {
        admin(authorization);
        doctorVisits.removeDoctorAssignment(number(id, 1, Long.MAX_VALUE), number(doctorId, 1, Long.MAX_VALUE));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/doctor/medications")
    Map<String, List<DoctorVisits.Medication>> medications(
            @RequestHeader(name = AUTH, required = false) String authorization) throws SQLException {
        doctor(authorization);
        return Map.of("medications", doctorVisits.medications());
    }

    @GetMapping("/doctor/patients/{id:[0-9]+}/visit-context")
    DoctorVisits.Context visitContext(@RequestHeader(name = AUTH, required = false) String authorization,
                                     @PathVariable String id) throws SQLException {
        return doctorVisits.context(doctor(authorization), patientRef(id, true));
    }

    @PostMapping("/doctor/patients/{id:[0-9]+}/visits")
    ResponseEntity<DoctorVisits.Report> saveDoctorVisit(
            @RequestHeader(name = AUTH, required = false) String authorization,
            @PathVariable String id, HttpServletRequest request) throws IOException, SQLException {
        return saveVisit(doctor(authorization), patientRef(id, true), request);
    }

    @GetMapping("/doctor/unregistered-patients/{id:[0-9]+}/visit-context")
    DoctorVisits.Context unregisteredVisitContext(@RequestHeader(name = AUTH, required = false) String authorization,
                                                  @PathVariable String id) throws SQLException {
        return doctorVisits.context(doctor(authorization), patientRef(id, false));
    }

    @PostMapping("/doctor/unregistered-patients/{id:[0-9]+}/visits")
    ResponseEntity<DoctorVisits.Report> saveUnregisteredVisit(
            @RequestHeader(name = AUTH, required = false) String authorization,
            @PathVariable String id, HttpServletRequest request) throws IOException, SQLException {
        return saveVisit(doctor(authorization), patientRef(id, false), request);
    }

    @PostMapping("/doctor/unregistered-patients/visits")
    ResponseEntity<DoctorVisits.Report> createUnregisteredVisit(
            @RequestHeader(name = AUTH, required = false) String authorization,
            HttpServletRequest request) throws IOException, SQLException {
        DoctorVisits.Doctor doctor = doctor(authorization);
        JsonNode body = readJson(request, MAX_REPORT_BODY_BYTES);
        JsonNode patient = body.path("patient");
        if (!patient.isObject()) throw new ApiException(400, "patient must be a JSON object");
        return ResponseEntity.status(201).body(doctorVisits.createAndSave(doctor, newPatientIdentity(patient), visitInput(body)));
    }

    private ResponseEntity<DoctorVisits.Report> saveVisit(DoctorVisits.Doctor doctor, DoctorVisits.PatientRef patient,
                                                          HttpServletRequest request) throws IOException {
        return ResponseEntity.status(201).body(doctorVisits.save(doctor, patient,
                visitInput(readJson(request, MAX_REPORT_BODY_BYTES))));
    }

    private static DoctorVisits.PatientRef patientRef(String id, boolean registered) {
        return new DoctorVisits.PatientRef(number(id, 1, Long.MAX_VALUE), registered);
    }

    private static DoctorVisits.VisitInput visitInput(JsonNode body) {
        String note = text(body, "note");
        if (note.isBlank() || note.codePointCount(0, note.length()) > 4000 ||
                note.codePoints().anyMatch(Api::invalidTextCodePoint)) {
            throw new ApiException(400, "note must contain 1 to 4000 Unicode characters and cannot be blank");
        }
        Long medicationId = body.hasNonNull("medicationId") ? positiveId(body, "medicationId") : null;
        return new DoctorVisits.VisitInput(note, medicationId, followUp(body), requestId(body));
    }

    private DoctorVisits.Doctor doctor(String authorization) throws SQLException {
        String token = token(authorization);
        Accounts.User user = accounts.authenticate(token);
        if (!user.roles.contains(Accounts.Role.DOCTOR)) throw new ApiException(403, "Doctor role required");
        return new DoctorVisits.Doctor(user.id, Accounts.digest(token));
    }

    private static DoctorVisits.PatientIdentity patientIdentity(JsonNode body) {
        return new DoctorVisits.PatientIdentity(identityText(body, "name", 120),
                identityText(body, "surname", 120), identityText(body, "governmentIdNumber", 128));
    }

    private static DoctorVisits.PatientIdentity lookupIdentity(JsonNode body) {
        DoctorVisits.PatientIdentity identity = patientIdentity(body);
        if (identity.isEmpty()) throw new ApiException(400, "Provide at least one patient search field");
        return identity;
    }

    private static DoctorVisits.PatientIdentity newPatientIdentity(JsonNode body) {
        DoctorVisits.PatientIdentity identity = patientIdentity(body);
        if (identity.name() == null || identity.surname() == null) {
            throw new ApiException(400, "patient name and surname are required");
        }
        return identity;
    }

    private static String identityText(JsonNode body, String field, int limit) {
        if (!body.has(field)) return null;
        String value = text(body, field).strip();
        if (value.isEmpty()) return null;
        if (value.length() > limit || value.codePoints()
                .anyMatch(cp -> Character.isISOControl(cp) || invalidTextCodePoint(cp))) {
            throw new ApiException(400, field + " is invalid");
        }
        return value;
    }

    private static boolean invalidTextCodePoint(int cp) {
        return cp == 0 || (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE);
    }

    private static OffsetDateTime followUp(JsonNode body) {
        if (!body.hasNonNull("followUpAt")) return null;
        String message = "followUpAt must be an ISO-8601 UTC timestamp";
        try {
            OffsetDateTime time = OffsetDateTime.parse(text(body, "followUpAt"));
            if (!time.getOffset().equals(ZoneOffset.UTC) || time.getYear() < 1 || time.getYear() > 9999) {
                throw new ApiException(400, message);
            }
            return time;
        } catch (DateTimeParseException error) {
            throw new ApiException(400, message);
        }
    }

    private static UUID requestId(JsonNode body) {
        return uuid(text(body, "requestId"), "requestId");
    }

    private static UUID uuid(String value, String field) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) {
            // Return the same validation error for all malformed UUIDs.
        }
        throw new ApiException(400, field + " must be a UUID");
    }

    private static long positiveId(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 1) {
            throw new ApiException(400, field + " must be a positive integer");
        }
        return node.longValue();
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, String>> apiError(ApiException error) {
        var response = ResponseEntity.status(error.status);
        if (error.status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        if (error.status == 429) response.header(HttpHeaders.RETRY_AFTER, Integer.toString(error.retryAfterSeconds));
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
        return readJson(request, MAX_BODY_BYTES);
    }

    private JsonNode readJson(HttpServletRequest request, int maxBytes) throws IOException {
        String type = request.getContentType();
        if (type == null || !type.split(";", 2)[0].strip().equalsIgnoreCase(MediaType.APPLICATION_JSON_VALUE)) {
            throw new ApiException(415, "Content-Type must be application/json");
        }
        byte[] bytes = request.getInputStream().readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) throw new ApiException(413, "Request body is too large");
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
        String message = "Provide one or more distinct roles: ADMIN, DOCTOR, NME, PATIENT, RECEPTION";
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
