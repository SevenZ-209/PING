# PING — Authentication Backend

**Milestones:** M2.5.4 — Refresh Token Persistence & Rotation; M2.5.5 — Logout & Current User API; M2.5.6 — Security Testing & CI
**Verification baseline:** 30 November 2026 — 640 passing test executions, 57 test classes.
**Status:** Backend implementation, local regression, JAR packaging and dependency rescan verified; M2.5.6 remote CI execution pending.

## 1. Overview

PING is a mobile-first social application for spontaneous meetups. Its authentication backend supports email/password registration, email verification, verification resend, login, access-token issuance, persistent refresh-token rotation, reuse detection, session-scoped logout and authenticated current-user retrieval. Mobile integration is planned, not implemented by this milestone.

The backend uses Java 17, Spring Boot 4.2.0, Spring Security, Spring Data JPA, Criteria API, PostgreSQL 17, Flyway and Maven. Tests use JUnit, Mockito, MockMvc and PostgreSQL Testcontainers.

## 2. Architecture

```mermaid
flowchart TD
    Client[Mobile client — planned] --> Security[Spring Security]
    Security --> Controller[AuthController]
    Security --> UserController[UserController]
    UserController --> UserService[UserService]
    UserService --> Repos
    Controller --> Auth[AuthService]
    Controller --> Verify[EmailVerificationService]
    Controller --> Login[LoginService]
    Controller --> Refresh[RefreshService]
    Controller --> Logout[LogoutService]
    Login --> JWT[JwtTokenService]
    Login --> Issue[RefreshTokenIssuanceService]
    Refresh --> Rotate[RefreshTokenRotationService]
    Rotate --> RotateTx[RefreshTokenRotationTransactionService]
    RotateTx --> JWT
    Logout --> LogoutTx[LogoutTransactionService]
    Issue --> Repos[JPA repositories]
    RotateTx --> Repos
    LogoutTx --> Repos
    Auth --> Repos
    Auth --> Verify
    Verify --> Repos
    Repos --> DB[(PostgreSQL)]
```

This is a simplified dependency overview, not an exhaustive class diagram.

| Layer | Responsibility |
| --- | --- |
| `config`, `config.properties` | Security, password encoder, JWT, clock and validated TTL configuration |
| `controller`, `dto` | HTTP contracts and typed request/response objects |
| `validation`, `serialization` | Business input validation and strict authentication JSON string types |
| `service` | Authentication workflows and transaction boundaries |
| `entity` | Persistent state and domain transitions |
| `repository`, `repository.impl` | Spring Data JPA and custom Criteria API queries |
| `security` | Principal loading, token generation and security error handlers |
| `event`, `listener` | Verification email delivery after transaction commit |
| `exception` | Application exception-to-HTTP mapping |

Registration hashes passwords with BCrypt and issues an email verification token. The listener sends verification email after commit; delivery failures are logged without logging the event payload. Resend uses a 60-second per-user cooldown and returns the same success message for ineligible requests. Verification tokens expire after 24 hours; issuing another token invalidates previous current tokens. Login requires a verified email.

## 3. Database schema

```mermaid
erDiagram
    users ||--o{ auth_sessions : owns
    auth_sessions ||--o{ auth_refresh_tokens : contains
    users ||--o{ email_verification_tokens : receives
    users ||--o{ user_identities : links
```

| Table | Key columns and constraints |
| --- | --- |
| `users` | UUID PK, unique email, password_hash (nullable in schema), display_name, email_verified_at, created_at, updated_at |
| `auth_sessions` | UUID PK, user_id FK, created_at, expires_at, revoked_at, last_used_at (reserved; not maintained by current session implementation) |
| `auth_refresh_tokens` | UUID PK, session_id FK, unique token_hash, created_at, expires_at, consumed_at |
| `email_verification_tokens` | UUID PK, user_id FK, unique token_hash, created_at, expires_at, consumed_at, invalidated_at |
| `user_identities` | UUID PK, user_id FK, provider, provider_subject, created_at; reserved for future Google authentication |

Foreign keys cascade deletion. Expiration must follow creation. Revocation and refresh-token consumption timestamps cannot precede creation. Partial unique indexes enforce at most one unconsumed refresh token per session and one non-consumed, non-invalidated verification token per user (these indexes do not evaluate expiry). Verification tokens cannot be both consumed and invalidated.

Migration history:

- `V1__create_users_table.sql`: initial user table.
- `V2__create_authentication_schema.sql`: authentication tables, verification state, provider identities and indexes.
- `V3__strengthen_refresh_token_constraints.sql`: timestamp checks and refresh-token session index.

## 4. REST API reference

Base path: `/api/v1/auth`. All six endpoints use POST with `Content-Type: application/json`. They are permitted without an Authorization header. Omit Bearer headers when invoking them; an invalid or expired Bearer header may be rejected by the security filter before the controller.

| Endpoint | JSON request fields | Success |
| --- | --- | --- |
| `/register` | `email`, `password`, `displayName` | 201, message |
| `/verify-email` | `token` | 200, message |
| `/resend-verification` | `email` | 200, generic message |
| `/login` | `email`, `password` | 200, token response |
| `/refresh` | `refreshToken` | 200, replacement token response |
| `/logout` | `refreshToken` | 204, no body |

Registration requires a nonblank password of at least 8 Java string characters and at most 72 UTF-8 bytes, a valid email and a nonblank trimmed display name of at most 100 Java string characters. Login checks email and nonblank password with the same byte limit. Refresh and logout require a canonical 43-character unpadded Base64URL string representing 32 bytes. JSON numbers, booleans, objects and arrays are rejected for all nine string fields across the six authentication request DTOs; null/missing fields remain subject to existing validation.

### Success messages

```json
{"message":"Registration successful"}
```

```json
{"message":"Email verified successfully"}
```

```json
{"message":"If eligible, a verification email will be sent"}
```

### Login and refresh response

Illustrative response only; token placeholders are not usable credentials.

```json
{
  "accessToken": "<signed-jwt>",
  "tokenType": "Bearer",
  "expiresIn": 900,
  "refreshToken": "<opaque-refresh-token>",
  "refreshTokenExpiresAt": "2026-12-28T12:00:00Z",
  "sessionExpiresAt": "2027-02-26T12:00:00Z"
}
```

`expiresIn` is measured in seconds; expiration timestamps are UTC instants. Login and refresh responses explicitly set `Cache-Control: no-store` and `Pragma: no-cache`. Protected endpoints use `Authorization: Bearer <accessToken>`.

### Current user — GET /api/v1/users/me

Requires `Authorization: Bearer <accessToken>`. No request body or client-supplied user identifier is required. Spring Security validates the JWT before `UserController` extracts its UUID subject. `UserService.getCurrentUser(UUID)` retrieves the user through `UserRepository.findById` in a read-only transaction and explicitly maps `CurrentUserResponse`.

Success: HTTP 200, `Cache-Control: no-store`, `Pragma: no-cache`.

```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "email": "user@example.com",
  "displayName": "PING User",
  "emailVerified": true
}
```

The response contains exactly four fields; `emailVerified` is derived from whether `emailVerifiedAt` is non-null. Password hashes and internal timestamps are not exposed. Profile data comes from the current database row, not JWT profile claims.

Missing, expired or invalid access tokens return HTTP 401 through Spring Security. A valid JWT whose user has been deleted also returns HTTP 401, with `WWW-Authenticate: Bearer` and the following application error body:

```json
{"code":"UNAUTHORIZED","message":"Authentication is required"}
```

The deleted-user case is mapped by `GlobalExceptionHandler` from `CurrentUserNotFoundException`. Repository failures propagate rather than being converted into authentication errors; the exact deployed HTTP 500 response is not tested. The endpoint does not check session revocation; an unexpired JWT may still retrieve an existing user after logout. No database migration or additional dependency is required.

### Error contracts

Application errors use `{"code":"...","message":"..."}`.

| HTTP | Code | Condition |
| --- | --- | --- |
| 400 | `INVALID_REGISTRATION` | Invalid registration fields |
| 400 | `INVALID_VERIFICATION_TOKEN` | Invalid or expired verification token |
| 400 | `INVALID_RESEND_VERIFICATION` | Invalid resend input |
| 400 | `INVALID_LOGIN_REQUEST` | Invalid login input |
| 400 | `INVALID_REFRESH_REQUEST` | Missing, null, blank or invalid-format refresh token field |
| 401 | `INVALID_CREDENTIALS` | Invalid credentials |
| 401 | `INVALID_REFRESH_TOKEN` | Unknown, expired, consumed or otherwise unusable refresh token |
| 401 | `UNAUTHORIZED` | Authentication required, invalid Bearer authentication or deleted current user |
| 403 | `EMAIL_NOT_VERIFIED` | Correct credentials but unverified email |
| 403 | `ACCESS_DENIED` | Access denied by security configuration |
| 409 | `EMAIL_ALREADY_EXISTS` | Duplicate registration email |

Malformed JSON, missing request body and incompatible JSON types can produce framework-generated 400 responses. Unsupported media types produce 415. Do not assume these responses have the application error envelope. Unexpected technical exceptions are not converted into successful logout or ordinary invalid-token outcomes. The MockMvc failure tests verify exception propagation, not a deployed server's exact HTTP 500 body.

## 5. Token lifecycle

| Credential | Default lifetime | Design |
| --- | --- | --- |
| Access token | 15 minutes | Signed JWT, stateless |
| Refresh token | 30 days | Opaque, single-use rotation |
| Authentication session | 90 days | Fixed absolute expiration |

### Issuance

Successful login generates an access JWT and creates a new session and its initial refresh token. The issuance transaction persists both records atomically. Refresh tokens use 32 bytes from SecureRandom, encoded as unpadded Base64URL; only their SHA-256 hexadecimal hashes are stored. The raw token is returned to the client.

### Rotation

```mermaid
sequenceDiagram
    participant C as Client
    participant F as Rotation facade
    participant T as Transaction service
    participant D as PostgreSQL
    C->>F: R1
    F->>T: Validate and hash R1
    T->>D: Find session ID by hash
    T->>D: Lock session row
    T->>D: Read current token state
    T->>T: Evaluate time and state
    T->>T: Generate access JWT and R2
    T->>D: Consume R1 and flush
    T->>D: Insert R2 and commit
    T-->>F: Success outcome
    F-->>C: Access JWT + R2
```

The replacement refresh token expires at `min(rotation time + refresh TTL, session expiry)`. The session's absolute expiry never moves forward. An already-issued access JWT is independently time-limited and is not capped by session expiry.

If a consumed token is presented again while its session is active, the transaction revokes the session, even if that consumed token has expired. The facade returns an invalid-token error **after** the revocation commits. Unknown tokens, expired unconsumed tokens and inactive sessions are rejected without revocation.

### Logout

| Presented refresh token | Session state | Outcome |
| --- | --- | --- |
| Valid, unconsumed | Active | Revoke session, 204 |
| Consumed (including expired) | Active | Revoke session, 204 |
| Expired, unconsumed | Active | No change, 204 |
| Unknown, well formed | — | No change, 204 |
| Known | Already revoked or expired | No change, 204 |
| Invalid format/type | — | 400 |

Logout does not consume or delete refresh tokens. It preserves the first revocation timestamp and does not affect other sessions of the same user. Revocation prevents further refresh operations; already-issued access JWTs remain usable until their own expiration. This is not immediate access-token revocation.

## 6. Transaction and concurrency strategy

`RefreshTokenRotationService` and `LogoutService` use `Propagation.NEVER` as facade boundaries. The corresponding transaction services use `REQUIRED` and `READ_COMMITTED`. Both perform a scalar token-hash lookup, acquire a `PESSIMISTIC_WRITE` lock on the session row, read the token state again and evaluate the clock after locking. Persisted refresh/session timestamps are truncated to microseconds.

Rotation consumes and flushes the previous token before inserting its replacement, respecting the partial unique index. Failures during JWT generation or persistence propagate and roll back the transaction. Reuse detection returns an internal outcome so the revocation commits before the facade throws the public authentication exception. Logout relies on JPA dirty checking to persist revocation.

Concurrent operations on one session serialize; different sessions can progress independently. If logout wins, subsequent rotation rejects. If rotation wins, logout with the consumed original token still revokes the session and invalidates the replacement for future rotation. Accepting consumed tokens for logout deliberately permits a holder of an old token to revoke that session; this trades availability for reliable logout in refresh races.

## 7. Security controls and configuration

- BCrypt password hashing; stateless Spring Security; form login and HTTP Basic disabled.
- HS256 JWT signing with a Base64-encoded 32-byte key; issuer, audience, UUID subject and timestamp validation; zero configured clock skew.
- Refresh tokens and verification tokens are stored as hashes, not raw credentials.
- Field-local `StrictStringDeserializer` (Jackson 3) on registration, login, verification, resend, refresh and logout prevents non-string JSON coercion. `VerifyEmailRequest.toString()` redacts its token.
- Sensitive record `toString()` implementations redact passwords, verification tokens and authentication tokens. Redaction does not protect direct accessor use or arbitrary serialization/logging.
- Hibernate schema validation, Flyway migrations and disabled Open Session in View.
- Environment variables `DB_PASSWORD`, `JWT_SECRET`, `RESEND_API_KEY`; `RESEND_FROM_EMAIL` is optional with a development default. Local datasource settings must be overridden for deployment.
- Repository ignore rules cover `.env` and `.env.*`, except `.env.example`. The current tracked-file check found no matching environment files; historical Git secrets have not been audited.

Configuration lives in `src/main/resources/application.yaml`. JWT issuer defaults to `ping-backend`, audience to `ping-api`. Do not reuse test keys or development credentials in production. HTTPS is required for deployed authentication traffic; transport security is not established by these application controls alone.

### Configuration hardening

Main configuration explicitly exposes only `health` over Actuator HTTP, with `show-details: never`. Existing Spring Security authorization still applies. Framework error settings disable message, binding errors, stack traces and exception class disclosure. Custom application error handlers remain separate. These settings were statically reviewed; deployed HTTP behavior still requires a smoke test. Test resources have separate configuration and test-only credentials.

Development Compose publishes PostgreSQL on loopback (`127.0.0.1:5432`), requires a password environment variable, uses a named volume and healthcheck, and tracks the `postgres:17` major tag. Production image pinning, TLS, logging and environment configuration remain deployment work.

Local Java was upgraded from Oracle 17.0.12 to Eclipse Temurin 17.0.21.1+2; `JAVA_HOME`, Java CLI and Maven 3.10.1 were verified. CI uses Temurin 17 (patch version not pinned).

### Dependency security

CycloneDX Maven plugin 2.9.3 generates JSON/XML SBOMs (specification 1.6), including test scope. OSV-Scanner 2.7.1 scanned 166 packages on 30 November 2026. Initial scan found two affected packages sharing one advisory: GHSA-w33c-445m-f8w7 / CVE-2023-3635 (CVSS 5.9, Medium, malformed GZIP denial of service). Both `com.squareup.okio:okio` and `okio-jvm` resolved from 3.2.0 to 3.4.0 via Maven dependency management; Resend 4.0.0 and OkHttp 4.11.0 were unchanged. Kotlin stdlib-common also changed from 1.6.20 to 1.8.0. The regenerated SBOM contained 166 packages and the subsequent scan reported no issues; JSON report contained an empty `results` array. This is a point-in-time known-vulnerability scan, not proof of absence of vulnerabilities or exploitability. Build plugins, JDK and container images are outside this SBOM scan's scope.

```powershell
.\mvnw.cmd org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom "-DincludeTestScope=true"
osv-scanner scan source -L target/bom.json --format=json --output-file=target/osv-report.json
```

### Continuous integration

Root workflow `.github/workflows/backend-ci.yml` runs on pushes to main and pull requests matching backend or workflow paths. Two independent Ubuntu jobs use Temurin 17 and Maven caching:

| Job | Responsibility | Timeout |
| --- | --- | --- |
| `build-and-test` | Maven clean verify; upload Surefire XML reports | 30 minutes |
| `dependency-security` | Generate CycloneDX SBOM; download pinned OSV-Scanner 2.7.1 Linux binary, verify SHA-256, scan and upload JSON/XML reports | 20 minutes |

Workflow uses read-only contents permissions, commit-SHA-pinned actions and disabled persisted checkout credentials. Reports are uploaded when not cancelled, with seven-day retention and warnings for missing artifacts. Scanner nonzero exit fails the security job. Remote execution is pending; branch protection has not been verified. No deployment automation is introduced. Periodic scans independent of code changes are not configured.

## 8. Mobile integration guidelines (planned)

For React Native + Expo, keep the access JWT in memory and store the refresh token in Expo SecureStore. Do not log credentials or place them in ordinary persistent storage. On application restart, restore authentication through refresh when possible. After login or successful refresh, call `GET /api/v1/users/me` with the access JWT to load the current profile. Treat a 401 as an authentication failure; avoid unbounded refresh retries.

Use a single in-flight refresh operation for a session; concurrent retries of an old token can trigger strict reuse detection. Replace the stored refresh token after a successful rotation before issuing further refresh requests. Avoid automatically retrying an ambiguous refresh response with the old token: the server may have committed rotation even if the response was lost. Require reauthentication when recovery cannot be established safely.

During logout, prevent new refresh operations and coordinate any in-flight refresh so late responses cannot restore cleared authentication state. Call logout with the relevant refresh token and no Bearer header, then clear local credentials. If the request fails or the device is offline, clear local state but do not claim server-side revocation was confirmed. Handle invalid refresh responses by clearing authentication state and prompting login. These are client design recommendations, not implemented mobile features.

## 9. Testing and verification

| Checkpoint | Passing executions |
| --- | ---: |
| Token issuance | 449 |
| Login integration | 451 |
| Secure rotation | 519 |
| Refresh API | 544 |
| Logout API | 595 |
| Sensitive data hardening | 600 |
| Current User API | 611 |
| Security hardening | 640 |

The final reported local baseline is **640 tests, zero failures, zero errors, zero skipped, 57 test classes**. This is the backend-wide test count, not an authentication coverage percentage. One additional Java file (`MutableClock`) supports deterministic expiry tests. Logout contributes 51 executions: 17 unit, 10 PostgreSQL integration, 5 concurrency and 19 API integration tests. The five concurrency tests passed three consecutive runs. Five additional unit tests cover sensitive record redaction. Current User adds four service unit tests and seven real-JWT PostgreSQL/MockMvc integration tests covering mapping, repository failure propagation, exact response fields, cache headers, statelessness, user isolation, profile freshness and missing, expired, malformed or deleted-user authentication.

M2.5.6 adds 28 parameterized integration executions (four non-string JSON types across seven fields) and one verification-token redaction unit test. The integration tests distinguish deserialization failure from business validation and verify no email sender interaction.

Real PostgreSQL integration tests verify constraints, rollback, recovery, session isolation and concurrency. Lock contention is observed using `pg_blocking_pids()` with bounded waits. MockMvc tests exercise real security and controller behavior; selected external email operations are mocked. The corrected numeric JSON fixture is canonical Base64URL if coerced to a string, so a format validator alone cannot mask the deserialization regression.

Run locally on Windows with Docker Desktop running:

```powershell
.\mvnw.cmd clean verify
```

The user reported 600 passing executions, JAR creation and CI/CD success for M2.5.4. For M2.5.5, the user reported 611 passing executions, 56 test classes and CI success. For M2.5.6, the user reported 640 passing executions, 57 Surefire XML reports and JAR creation (67,613,423 bytes); the final Maven BUILD SUCCESS line was not supplied. Remote CI for the new workflow remains pending.

## 10. Known limitations and release backlog

| ID | Remaining work | Target |
| --- | --- | --- |
| SEC-04 | Replace localhost verification URL with configured deployment/mobile deep-link flow | Before deployment |
| SEC-05 | Authentication endpoint rate limiting and abuse protection | Before public beta |
| SEC-07 | Decide email enumeration policy for registration | Product review |
| SEC-08 | Standardize framework-generated error envelopes | Post-MVP backlog |
| SEC-11 | Verify hardened workflow execution and consider branch protection | Milestone closure |
| SEC-13/14 | Smoke-test Actuator and framework error disclosure policies | Before deployment |
| SEC-15 | Production environment, TLS, logging and container configuration | Before deployment |

Google authentication, password recovery, mobile integration and session-management UI are not delivered by this milestone. Token cleanup/retention and last-used tracking require separate decisions; consumed tokens must remain available while reuse detection depends on them. Existing access JWTs are not immediately invalidated by logout. Email delivery after commit is not a durable retry/outbox system.

SEC-06 and SEC-09 were addressed by strict deserialization and redaction; SEC-10 was addressed by the dependency update and clean rescan; SEC-12 was addressed by the local JDK update. Real Resend delivery after the dependency update and Git history secret scanning remain unverified. The source review and automated tests do not establish production readiness, penetration-test results, comprehensive vulnerability clearance, code coverage percentage or performance at scale. These must not be claimed without separate evidence.

## 11. Source and verification basis

This document reflects the supplied backend source archive, the Step 11.B.1 redaction patch, M2.5.5 Step 02–04 source patches and M2.5.6 Step 02, POM, configuration and CI workflow patches, original and remediated OSV reports, and subsequent reported Maven/Git results. It documents current behavior and explicitly distinguishes proposed mobile guidance and release backlog. Update this document whenever authentication contracts, token lifetimes, transaction boundaries or security guarantees change.
