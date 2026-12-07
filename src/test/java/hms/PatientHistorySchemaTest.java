package hms;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;

import javax.sql.DataSource;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatientHistorySchemaTest {
    @Test
    void storesMultipleRecordsForOnePatientAndEnforcesReferences() throws Exception {
        try (var database = new PostgresTestDatabase();
             var app = database.start(WebApplicationType.NONE);
             var connection = app.getBean(DataSource.class).getConnection();
             var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO users VALUES " +
                    "(1, 'patient@example.org', 'Patient', '', ''), " +
                    "(2, 'doctor@example.org', 'Doctor', '', '')");
            statement.executeUpdate("INSERT INTO user_roles VALUES (1, 'PATIENT'), (2, 'DOCTOR')");
            statement.executeUpdate("INSERT INTO medications VALUES (1, 'Medication A'), (2, 'Medication B')");
            assertEquals(2, statement.executeUpdate("INSERT INTO patient_history VALUES " +
                    "(1, 1, '2024-02-29', 2, 1), (2, 1, '2024-03-01', 2, 2)"));

            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO patient_history VALUES (3, 1, '2025-02-29', 2, 1)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO patient_history VALUES (3, 2, '2024-03-01', 2, 1)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO patient_history VALUES (3, 1, '2024-03-01', 1, 1)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO patient_history VALUES (3, 1, '2024-03-01', 2, 99)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "UPDATE patient_history SET signing_doctor_id = 1 WHERE id = 1"));
            assertThrows(SQLException.class, () -> statement.executeUpdate("DELETE FROM medications WHERE id = 1"));

            statement.executeUpdate("DELETE FROM user_roles WHERE user_id = 2 AND role = 'DOCTOR'");
            try (var records = statement.executeQuery(
                    "SELECT count(*) FROM patient_history WHERE patient_id = 1 AND signing_doctor_id = 2")) {
                assertTrue(records.next());
                assertEquals(2, records.getInt(1));
            }
        }
    }
}
