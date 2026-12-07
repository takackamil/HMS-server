# HMS server

The Spring Boot hospital management REST API stores accounts, roles, sessions, medications, and patient history in PostgreSQL. Patient accounts can self-register. Administrators can create accounts and assign any combination of `ADMIN`, `PATIENT`, `DOCTOR`, and `NME`. Use `NME` for non-medical employees such as janitors.

## Run locally

Use JDK 17 or later and Maven. Create an empty PostgreSQL database owned by the application database user. By default the server connects to database `hms` as user `hms` on port 5432. Set `HMS_DB_PASSWORD` in the shell that launches the server, or configure a Spring datasource through your deployment environment. Flyway applies the schema on the first startup, including when you bootstrap the first administrator.

Build and run from the repository directory. The build runs the integration tests against disposable PostgreSQL instances started by the test suite. Run it as a regular user with permission to launch local processes and bind loopback ports.

Enter a password of at least 15 characters when the bootstrap command prompts you. For noninteractive bootstrap, supply it via `HMS_ADMIN_PASSWORD`.

```sh
mvn clean package
java -jar target/hms-server-1.0.0.jar bootstrap-admin admin@example.org "Initial Administrator"
java -jar target/hms-server-1.0.0.jar
```

The bootstrap command and server use the same database configuration. Bootstrap succeeds only when the database has no administrators.

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `HMS_DB_URL` | `jdbc:postgresql://127.0.0.1:5432/hms` | PostgreSQL JDBC URL |
| `HMS_DB_USER` | `hms` | PostgreSQL database user |
| `HMS_DB_PASSWORD` | Unset | PostgreSQL database password |
| `HMS_HOST` | `127.0.0.1` | HTTP bind address |
| `HMS_PORT` | `3000` | HTTP port |
| `HMS_BROWSER_ORIGIN` | Unset | Exact browser client origin, such as `http://localhost:5173`, for cross-origin requests |

Use the same origin or set `HMS_BROWSER_ORIGIN` when connecting a separate browser client. Serve the API over HTTPS through a reverse proxy for remote use and keep PostgreSQL on a private network.

An existing SQLite installation requires a separate data import before cutover. Flyway creates the PostgreSQL schema.

## REST API

Send JSON request bodies with `Content-Type: application/json`. After signing in, send `Authorization: Bearer <token>` on every authenticated request. Sessions expire eight hours after sign-in and logout revokes the current session.

| Method and path | Access | Request and response |
| --- | --- | --- |
| `POST /api/auth/register` | Public | Accepts `name`, `surname`, `email`, and `governmentIdNumber`, with an optional `password`. Returns 201 with the new patient account. |
| `POST /api/auth/login` | Public | Accepts `email` and `password`. Returns `token`, `expiresAt`, and `user`. |
| `GET /api/auth/me` | Signed in | Returns the current user and their roles. |
| `POST /api/auth/logout` | Signed in | Revokes the session and returns 204. |
| `POST /api/admin/users` | Administrator | Creates a user and returns 201 with the user and a `Location` header. |
| `GET /api/admin/users` | Administrator | Returns `{ "users": [...], "nextAfter": ... }`. Pass `nextAfter` as `after` to fetch the next page. Use `limit` to set the page size from 1 to 100. The default is 50. |
| `GET /api/admin/users/{id}` | Administrator | Returns a user by ID. |
| `PUT /api/admin/users/{id}/roles` | Administrator | Accepts `{ "roles": [...] }`, replaces the full role set, and returns the updated user. The last administrator must retain `ADMIN`. |

Example request body for `POST /api/auth/register`

```json
{
  "name": "Alex",
  "surname": "Morgan",
  "email": "alex@example.org",
  "governmentIdNumber": "00123456"
}
```

Send the government ID number as a string to preserve leading zeroes. The server stores it in the patient registration record and omits it from API responses. The submitted email and government ID are self-reported. Include a password of 15 to 256 characters to enable sign-in immediately. Registration with only the four required fields creates the patient account without sign-in credentials. Each email can be registered once.

Example request body for `POST /api/admin/users`

```json
{
  "email": "alex@example.org",
  "displayName": "Alex Morgan",
  "password": "<replace with a unique password of at least 15 characters>",
  "roles": ["ADMIN", "PATIENT", "DOCTOR", "NME"]
}
```

User responses contain `id`, `email`, `displayName`, and `roles`. Emails are unique and case-insensitive. Passwords are stored as salted PBKDF2-HMAC-SHA256 hashes. Role changes apply to the user's existing sessions on subsequent requests.

## Patient history

Flyway creates the `medications` catalog and `patient_history` tables. A patient can have multiple history records. Each record stores an issue date as a PostgreSQL `DATE` and references one signing doctor and one prescribed medication.

The database checks the `PATIENT` and `DOCTOR` roles when creating a record or changing the corresponding references. Later role changes preserve existing history. Referenced users and medications are protected from deletion while history records link to them.

Run the API integration test with `mvn test`.
