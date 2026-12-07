package hms;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
final class Accounts {
    enum Role { ADMIN, DOCTOR, NME, PATIENT, RECEPTION }

    // The subquery keeps each user and their role set in the same SQL snapshot.
    private static final String USER_FIELDS = "u.id, u.email, u.display_name, " +
            "(SELECT string_agg(role, ',') FROM user_roles WHERE user_id = u.id) AS roles";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] DUMMY_SALT = randomBytes(16);
    private static final byte[] DUMMY_HASH = new byte[32];
    private final DataSource dataSource;

    Accounts(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    static final class User {
        public final long id;
        public final String email;
        public final String displayName;
        public final Set<Role> roles;

        User(ResultSet row) throws SQLException {
            id = row.getLong("id");
            email = row.getString("email");
            displayName = row.getString("display_name");
            roles = EnumSet.noneOf(Role.class);
            String roleList = row.getString("roles");
            if (roleList != null) {
                for (String role : roleList.split(",")) roles.add(Role.valueOf(role));
            }
        }
    }

    User bootstrap(String email, String name, String password) throws SQLException {
        return create(null, email, name, password, EnumSet.of(Role.ADMIN));
    }

    User create(Long actorId, String email, String name, String password, Set<Role> roles) throws SQLException {
        String normalizedEmail = normalizeEmail(email);
        if (name.isBlank() || name.length() > 120) {
            throw new ApiException(400, "Display name must contain 1 to 120 characters");
        }
        byte[] salt = randomBytes(16);
        byte[] hash = validatedPasswordHash(password, salt);
        return write(connection -> {
            lockRoleAssignments(connection);
            if (actorId == null) {
                if (adminCount(connection) != 0) throw new ApiException(409, "An administrator already exists");
            } else {
                requireAdmin(get(connection, actorId));
            }
            long id = insertUser(connection, normalizedEmail, name.strip(), salt, hash);
            insertRoles(connection, id, roles);
            return get(connection, id);
        });
    }

    User register(String name, String surname, String email, String governmentIdNumber, String password)
            throws SQLException {
        String normalizedEmail = normalizeEmail(email);
        String givenName = registrationField(name, "Name", 120);
        String familyName = registrationField(surname, "Surname", 120);
        String idNumber = registrationField(governmentIdNumber, "Government ID number", 128);
        byte[] salt = password == null ? new byte[0] : randomBytes(16);
        byte[] hash = password == null ? new byte[0] : validatedPasswordHash(password, salt);
        return write(connection -> {
            long id = insertUser(connection, normalizedEmail, givenName + " " + familyName, salt, hash);
            insertRoles(connection, id, EnumSet.of(Role.PATIENT));
            update(connection, "INSERT INTO patient_registrations (user_id, name, surname, government_id_number) " +
                    "VALUES (?, ?, ?, ?)", id, givenName, familyName, idNumber);
            return get(connection, id);
        });
    }

    private static String registrationField(String value, String label, int maxLength) {
        String trimmed = value.strip();
        if (trimmed.isEmpty() || trimmed.length() > maxLength || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(400, label + " must contain 1 to " + maxLength + " characters without control characters");
        }
        return trimmed;
    }

    private static long insertUser(Connection connection, String email, String name, byte[] salt, byte[] hash)
            throws SQLException {
        try (PreparedStatement insert = prepare(connection,
                "INSERT INTO users (email, display_name, password_salt, password_hash) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(email) DO NOTHING RETURNING id", email, name, salt, hash);
             ResultSet result = insert.executeQuery()) {
            if (!result.next()) throw new ApiException(409, "Email already in use");
            return result.getLong(1);
        }
    }

    Map<String, Object> login(String email, String password) throws SQLException {
        String normalizedEmail = normalizeEmail(email);
        if (password.length() > 256) throw new ApiException(400, "Password is too long");
        long id = 0;
        byte[] salt = DUMMY_SALT;
        byte[] hash = DUMMY_HASH;
        try (Connection connection = open();
             PreparedStatement query = prepare(connection,
                     "SELECT id, password_salt, password_hash FROM users WHERE email = ?", normalizedEmail);
             ResultSet result = query.executeQuery()) {
            if (result.next() && result.getBytes("password_hash").length != 0) {
                id = result.getLong("id");
                salt = result.getBytes("password_salt");
                hash = result.getBytes("password_hash");
            }
        }
        if (!MessageDigest.isEqual(passwordHash(password, salt), hash) || id == 0) {
            throw new ApiException(401, "Invalid email or password");
        }
        long userId = id;
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        Instant expiry = Instant.now().plus(Duration.ofHours(8));
        return write(connection -> {
            update(connection, "DELETE FROM sessions WHERE expires_at <= ?", System.currentTimeMillis());
            update(connection, "INSERT INTO sessions (token_digest, user_id, expires_at) VALUES (?, ?, ?)",
                    digest(token), userId, expiry.toEpochMilli());
            return Map.of("token", token, "expiresAt", expiry.toString(), "user", get(connection, userId));
        });
    }

    User authenticate(String token) throws SQLException {
        String sql = "SELECT " + USER_FIELDS + " FROM sessions s JOIN users u ON u.id = s.user_id " +
                "WHERE s.token_digest = ? AND s.expires_at > ?";
        try (Connection connection = open();
             PreparedStatement query = prepare(connection, sql, digest(token), System.currentTimeMillis());
             ResultSet result = query.executeQuery()) {
            if (!result.next()) throw new ApiException(401, "Invalid or expired session");
            return new User(result);
        }
    }

    void logout(String token) throws SQLException {
        try (Connection connection = open()) {
            update(connection, "DELETE FROM sessions WHERE token_digest = ?", digest(token));
        }
    }

    User get(long id) throws SQLException {
        try (Connection connection = open()) {
            return get(connection, id);
        }
    }

    List<User> list(long after, int limit) throws SQLException {
        String sql = "SELECT " + USER_FIELDS + " FROM users u WHERE u.id > ? ORDER BY u.id LIMIT ?";
        try (Connection connection = open();
             PreparedStatement query = prepare(connection, sql, after, limit);
             ResultSet result = query.executeQuery()) {
            List<User> users = new ArrayList<>();
            while (result.next()) users.add(new User(result));
            return users;
        }
    }

    User replaceRoles(long actorId, long id, Set<Role> roles) throws SQLException {
        return write(connection -> {
            lockRoleAssignments(connection);
            requireAdmin(get(connection, actorId));
            User user = get(connection, id);
            if (user.roles.contains(Role.ADMIN) && !roles.contains(Role.ADMIN) && adminCount(connection) == 1) {
                throw new ApiException(409, "The last administrator must retain the ADMIN role");
            }
            update(connection, "DELETE FROM user_roles WHERE user_id = ?", id);
            insertRoles(connection, id, roles);
            return get(connection, id);
        });
    }

    static void requireAdmin(User user) {
        if (!user.roles.contains(Role.ADMIN)) throw new ApiException(403, "Administrator role required");
    }

    private static User get(Connection connection, long id) throws SQLException {
        try (PreparedStatement query = prepare(connection, "SELECT " + USER_FIELDS + " FROM users u WHERE u.id = ?", id);
             ResultSet result = query.executeQuery()) {
            if (!result.next()) throw new ApiException(404, "User not found");
            return new User(result);
        }
    }

    private static int adminCount(Connection connection) throws SQLException {
        try (Statement query = connection.createStatement();
             ResultSet result = query.executeQuery("SELECT count(*) FROM user_roles WHERE role = 'ADMIN'")) {
            if (!result.next()) throw new SQLException("Administrator count query returned no result");
            return result.getInt(1);
        }
    }

    private static void insertRoles(Connection connection, long id, Set<Role> roles) throws SQLException {
        for (Role role : roles) {
            update(connection, "INSERT INTO user_roles (user_id, role) VALUES (?, ?)", id, role.name());
        }
    }

    private Connection open() throws SQLException {
        return dataSource.getConnection();
    }

    private interface Transaction<T> {
        T run(Connection connection) throws SQLException;
    }

    private <T> T write(Transaction<T> operation) throws SQLException {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                T result = operation.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                throw error;
            }
        }
    }

    private static void lockRoleAssignments(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            // Serialize bootstrap and role changes across all server instances until commit.
            statement.execute("SELECT pg_advisory_xact_lock(473892287, 1)");
        }
    }

    private static void update(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, args)) {
            statement.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... args) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        } catch (SQLException error) {
            statement.close();
            throw error;
        }
    }

    private static String normalizeEmail(String email) {
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        if (normalized.length() > 254 || !normalized.matches("(?U)[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) {
            throw new ApiException(400, "A valid email is required");
        }
        return normalized;
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] passwordHash(String password, byte[] salt) {
        char[] chars = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, salt, 600_000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Password hashing unavailable", error);
        } finally {
            spec.clearPassword();
            Arrays.fill(chars, '\0');
        }
    }

    private static byte[] validatedPasswordHash(String password, byte[] salt) {
        if (password.length() < 15 || password.length() > 256) {
            throw new ApiException(400, "Password must contain 15 to 256 characters");
        }
        return passwordHash(password, salt);
    }

    static String digest(String token) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
