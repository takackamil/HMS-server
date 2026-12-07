# HMS server

The Spring Boot hospital management REST API stores accounts, roles, sessions, medications, and patient history in PostgreSQL. Patient accounts can self-register. Administrators can create accounts and assign any combination of `ADMIN`, `PATIENT`, `DOCTOR`, `NME`, and `RECEPTION`. The `RECEPTION` role handles patient intake and appointment scheduling. Use `NME` for other non-medical employees such as janitors.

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
| `HMS_SCHEDULING_TIMEZONE` | `UTC` | Hospital timezone used for visit dates and month boundaries, such as `Europe/Bratislava` |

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
| `POST /api/admin/visits` | Administrator | Accepts `patientId`, `doctorId`, and `scheduledAt` (an ISO-8601 timestamp with an offset). Returns 201 with the visit ID and details. The assigned accounts must have the `PATIENT` and `DOCTOR` roles, respectively. Invalid input returns 400. |
| `PUT /api/admin/visits/{id}/cancel` | Administrator | Returns 204 for a scheduled or already canceled visit, 404 for an unknown visit, and 409 for a completed visit. |
| `GET /api/patient/visit-days?month=YYYY-MM` | Patient | Returns 200 with sorted, unique dates for the signed-in patient's scheduled visits. Returns 400 for a missing or invalid month, 401 for invalid or missing authentication, and 403 without the `PATIENT` role. |
| `GET /api/patient/appointments?month=YYYY-MM` | Patient | Returns the signed-in patient's scheduled appointments with the assigned doctor's display name. |
| `GET /api/doctor/appointments?month=YYYY-MM` | Doctor | Returns appointments assigned to the signed-in doctor with the registered or unregistered patient's display name. |
| `PUT /api/admin/patients/{id}/doctors/{doctorId}` | Administrator | Assigns a doctor to a registered patient and returns 204. Both accounts must have their respective roles. |
| `DELETE /api/admin/patients/{id}/doctors/{doctorId}` | Administrator | Removes the explicit care assignment and returns 204. Scheduled appointments continue to authorize the assigned doctor. |
| `POST /api/doctor/patients/lookup` | Doctor | Accepts any nonblank subset of `name`, `surname`, and `governmentIdNumber`. Returns 200 with up to 20 summaries as `{"patients":[{"id":12,"displayName":"Alex Morgan","kind":"registered"}]}` or `{"patients":[]}`. Returns 400 if more than 20 patients match and 429 when rate limited. |
| `GET /api/doctor/medications` | Doctor | Returns 200 with `{"medications":[{"id":20,"name":"Example medication"}]}`. |
| `GET /api/doctor/patients/{id}/visit-context` | Assigned doctor | Returns 200 with `lastVisit` and the medication catalog for a registered patient. |
| `POST /api/doctor/patients/{id}/visits` | Assigned doctor | Saves a registered patient's visit report and returns 201 with the recorded visit. |
| `POST /api/doctor/unregistered-patients/visits` | Doctor | Accepts a `patient` identity object and the visit report. Creates the clinical record and report together and returns 201 with the recorded visit. |
| `GET /api/doctor/unregistered-patients/{id}/visit-context` | Treating doctor | Returns 200 with `lastVisit` and the medication catalog for an unregistered patient. |
| `POST /api/doctor/unregistered-patients/{id}/visits` | Treating doctor | Saves a returning patient's visit report and returns 201 with the recorded visit. |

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
  "roles": ["ADMIN", "PATIENT", "DOCTOR", "NME", "RECEPTION"]
}
```

User responses contain `id`, `email`, `displayName`, and `roles`. Emails are unique and case-insensitive. Passwords are stored as salted PBKDF2-HMAC-SHA256 hashes. Role changes apply to the user's existing sessions on subsequent requests.

## Patient history

Flyway creates the `medications` catalog and `patient_history` tables. A patient can have multiple history records. Each record stores an issue date as a PostgreSQL `DATE` and references one signing doctor and one prescribed medication.

The database checks the `PATIENT` and `DOCTOR` roles when creating a record or changing the corresponding references. Later role changes preserve existing history. Referenced users and medications are protected from deletion while history records link to them.

## Planned visits

Visit dates use the hospital's scheduling timezone. Only visits with status `SCHEDULED` contribute a date. An empty month returns `{"dates":[]}`.

For example, set `HMS_SCHEDULING_TIMEZONE=Europe/Bratislava` before starting the server. Assume patient ID `12` and doctor ID `34`. Sign in as the administrator and the patient using `POST /api/auth/login`, then use their respective response tokens below.

```sh
curl -X POST http://127.0.0.1:3000/api/admin/visits \
  -H "Authorization: Bearer ${ADMIN_TOKEN}" \
  -H 'Content-Type: application/json' \
  -d '{"patientId":12,"doctorId":34,"scheduledAt":"2026-12-06T23:30:00Z"}'

curl 'http://127.0.0.1:3000/api/patient/visit-days?month=2026-12' \
  -H "Authorization: Bearer ${PATIENT_TOKEN}"
```

The second request returns `{"dates":["2026-12-07"]}` because the visit is at 00:30 on December 7 in Bratislava. The patient token identifies the account whose dates are returned.

### Appointment calendars

The doctor and patient appointment endpoints use the bearer token to select the account and require the role for that endpoint. Each returns a 200 response such as:

```json
{
  "schedulingTimezone": "Europe/Bratislava",
  "appointments": [
    {
      "id": 42,
      "date": "2027-01-08",
      "scheduledAt": "2027-01-08T08:00:00Z",
      "counterpartDisplayName": "Alex Morgan"
    }
  ]
}
```

The hospital timezone determines the month and each appointment's date. `scheduledAt` is the UTC instant. Results include every scheduled appointment, even when several share a date, ordered by instant and then by ID. Canceled and completed appointments are excluded. An empty month returns `"appointments": []`. A missing or invalid `month` returns 400, invalid or missing authentication returns 401, and a missing endpoint role returns 403.

## Doctor visit workflow

Sign in as a doctor and send the bearer token with each request. Search with one or more identity fields, for example `{"surname":"Morgan"}` or `{"name":"Alex","governmentIdNumber":"00123456"}`. The server trims surrounding whitespace, ignores blank strings, and combines supplied fields with AND. Matches are exact and case-sensitive. Government IDs are strings, so `"00123456"` and `"123456"` are distinct. Missing criteria and non-string values return 400. Each doctor can make up to 10 searches per minute across sessions. For accounts created by an administrator without registration fields, name search uses the first word of the display name and surname search uses the remainder.

Use the summary's `kind` and `id` to choose the visit route. IDs are local to each kind. Doctors can open a registered patient's record when they have an explicit administrator assignment or a scheduled appointment with that patient. Patients can receive care before their first sign-in. Administrators can remove the explicit assignment and cancel any remaining appointments to end that access. An unregistered record is accessible to its creating doctor or a doctor assigned through a scheduled appointment. Search results alone grant doctors no access to clinical records.

Visit context contains `medications` as a list of `{ "id": 20, "name": "Example medication" }` objects and `lastVisit` as either null or the same shape returned after saving a report:

```json
{
  "issuedDate": "2026-12-07",
  "doctorDisplayName": "Signing Doctor",
  "note": "Recorded findings from the visit.",
  "medication": null
}
```

The latest record is selected by issue date and then by the highest record ID. Legacy records can have a null note.

To save a registered patient's report, post the following fields to `/api/doctor/patients/12/visits`. Use the same fields for a returning unregistered patient at `/api/doctor/unregistered-patients/{id}/visits`.

```json
{
  "note": "Recorded findings from the visit.",
  "medicationId": null,
  "followUpAt": "2027-01-07T23:30:00Z",
  "requestId": "c1ff5108-bab7-479c-a9e1-56e8e80c4a0b"
}
```

For a first visit without a login account, post to `/api/doctor/unregistered-patients/visits` and include `"patient":{"name":"Alex","surname":"Morgan","governmentIdNumber":"00123456"}` alongside the report fields. The name and surname are required. The optional government ID is stored as a lookup digest and belongs only in the JSON body. A first visit creates a separate clinical record even when the name matches another patient. Find that record in subsequent lookups using its `unregistered` kind.

The note must be nonblank and contain at most 4,000 Unicode characters. Pass null or omit `medicationId` and `followUpAt` when they do not apply. If supplied, use a catalog medication ID and a future UTC timestamp. The server determines the issue date in the hospital timezone and identifies the signing doctor from the session. A follow-up is saved in the same transaction as the report. It appears on a registered patient's calendar after sign-in. For an unregistered patient, it stays on that clinical record so the doctor can communicate the appointment directly.

Retry a report using the same request ID and payload to receive the original 201 response. A changed payload with the same request ID returns 409. The doctor endpoints return 401 for invalid authentication, 403 for insufficient access, and 400 for invalid input.

## Reception workflow

Every reception endpoint requires a valid bearer token and the `RECEPTION` role. Administrators can grant or remove it through the existing user administration API. Role updates replace the full role list, so include any roles the account should keep. Changes apply to existing sessions on their next request.

| Method and path | Request and response |
| --- | --- |
| `GET /api/reception/config` | Returns `{"schedulingTimezone":"Europe/Bratislava"}` when `HMS_SCHEDULING_TIMEZONE=Europe/Bratislava`. The default is `UTC`. Use the returned timezone for appointment input and display. |
| `POST /api/reception/patients/lookup` | Accepts any nonblank subset of `name`, `surname`, and `governmentIdNumber`. Returns `{"patients":[{"id":12,"displayName":"Alex Morgan","kind":"registered"}]}` or an empty array. Results include both patient kinds. Values are trimmed and combined with AND using exact matching. The cap is 20 results and the rate limit is 10 attempts per minute. |
| `POST /api/reception/patients` | Accepts `name`, `surname`, and optional `governmentIdNumber`. Returns 201 with `{id, displayName, kind}` for a new unregistered clinical record. |
| `GET /api/reception/doctors` | Returns `{"doctors":[{"id":34,"displayName":"Example Doctor"}]}`. |
| `GET /api/reception/doctors/{doctorId}/availability?date=YYYY-MM-DD` | Returns the doctor's booked quarter-hour choices for the requested hospital-local date. Invalid dates return 400 and unknown doctors return 404. |
| `POST /api/reception/visits` | Accepts `{kind, patientId, doctorId, scheduledAt}` and an optional `Idempotency-Key` UUID header. Use `registered` or `unregistered` for `kind` and an ISO-8601 timestamp with an offset for `scheduledAt`. Returns 201 with `{id, kind, patientId, doctorId, scheduledAt, status}`. |
| `GET /api/reception/patients/{kind}/{id}/records` | Returns `{records, nextBefore}`, newest entries first, with up to 50 reports. Each report contains `issuedDate`, `doctorDisplayName`, `note`, and `medication`. Pass `nextBefore` as `?before=...` to get older records. A null cursor means the last page. |
| `GET /api/reception/medications` | Returns `{"medications":[{"id":20,"name":"Example medication"}]}`. |

Intake does not require an email, password, or doctor assignment. Use the patient summary's `kind` and `id` together because the two patient kinds have separate ID spaces. Keep government IDs as strings in JSON request bodies to preserve leading zeroes.

For example, after selecting unregistered patient `12` and doctor `34`, post this body to `/api/reception/visits`:

```json
{
  "kind": "unregistered",
  "patientId": 12,
  "doctorId": 34,
  "scheduledAt": "2027-01-08T09:00:00+01:00"
}
```

The appointment authorizes the selected doctor to open that patient’s clinical record. Registered patients can see their appointment on their calendar. Reception has read access to visit reports and the medication catalog. Clinical report creation continues to require the `DOCTOR` role and a care relationship.

Generate one UUID per booking intent and send it as `Idempotency-Key` on the first request and any retries. With the same key, the same patient kind and ID, doctor, and scheduled instant return the original 201 response. Equivalent timestamp offsets count as the same instant. Reusing the key with a different payload returns 409. Malformed keys return 400. Keys are scoped to the receptionist account, so retries can span sessions. Requests without the header are treated as new booking attempts.

Before booking, use the availability endpoint to get the booked choices. For example, a request for `2027-01-08` can return:

```json
{
  "date": "2027-01-08",
  "schedulingTimezone": "Europe/Bratislava",
  "bookedTimes": ["09:30", "11:15"]
}
```

The list contains sorted, unique local `HH:mm` values from scheduled visits for either patient kind. Times between quarter-hour choices are omitted. Canceled and completed visits are excluded. During a clock change, a repeated local choice is booked when either occurrence is occupied. A date with no booked choices returns an empty list. The response contains no patient details.

Availability can change before submission. All scheduling endpoints, including doctor follow-ups, return 409 if another scheduled appointment already occupies the requested instant for that doctor. An identical idempotent retry still returns the original success. If a new booking conflicts, refresh availability so another time can be selected.

Run the API integration tests with `mvn test`.
