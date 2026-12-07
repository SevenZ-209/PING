# PING — Friend System REST API

**Milestone:** M2.6 — User & Friend System

**Step:** 08.J.2 — Git Commit, Push & Remote CI Verification
**Status:** Steps 08.C–08.J.1 approved; M2.6 commit ready for push with remote CI verification pending

## 1. Scope and approved decisions

The following decisions are authoritative for the M2.6 social HTTP layer.

- **API-01:** The approved inventory contains 20 endpoints under `/api/v1`. There is no separate friend-count endpoint.
- **API-02:** Controllers are thin, use dedicated public DTOs, never implement business logic through repositories, and own no transactions.
- **API-03:** The actor UUID comes exclusively from the validated JWT subject. A client cannot provide or override `actorId` or `viewerId`.
- **API-04:** A missing or deleted authenticated account returns `401`. An existing account that fails social eligibility returns `403 ACTOR_NOT_ELIGIBLE`.
- **API-05:** Existing service eligibility rules and the approved protective-operation exceptions remain unchanged.
- **API-06:** Friend-request resolution and Send must authorize the actor before acquiring the relationship lock and must revalidate after locking.
- **API-07:** Relationship-lock contention returns `409 RELATIONSHIP_BUSY`. The application performs no automatic retry.
- **API-08:** New social request DTOs use strict JSON: unknown properties, missing required properties, incorrect token types, coercion, and numeric enum ordinals are rejected.
- **API-09:** Bio PATCH requires the `bio` property. Explicit null or blank input clears the bio.
- **API-10:** Every public response uses an explicit field allowlist and is separate from entities and internal service models.
- **API-11:** Public avatar fields are omitted until a public-media policy is approved. Internal object keys are never exposed.
- **API-12:** Nullable bio, hidden friend count, and a profileless blocked user's username are serialized as explicit JSON null.
- **API-13:** Discovery returns `NONE`, `FRIEND`, `OUTGOING_PENDING`, or `INCOMING_PENDING`, without friend-request IDs.
- **API-14:** Incoming and outgoing friend-request lists require a dedicated query service with one consistent snapshot and batch enrichment.
- **API-15:** Friend-request lists include only eligible, visible pending counterparts, filter before pagination, and fail closed when blocked.
- **API-16:** Public slices use zero-based page 0 by default, size 20 by default, size 50 maximum, calculated offset 10000 maximum, fixed ordering, no caller sort, and no totals.
- **API-17:** Reads return `200`; Send returns `201` with `requestId`; all other mutations return `204`.
- **API-18:** Errors reuse `ApiErrorResponse(code, message)` and never expose internal exception or persistence details.
- **API-19:** Sensitive social responses use `Cache-Control: no-store` and `Pragma: no-cache`. Ordinary MVC UUID binding and static-route precedence must be verified on real routes.
- **API-20:** HTTP coverage is risk-based across controller slices, security integration, and representative PostgreSQL API scenarios.

All 27 planned REST endpoints are now implemented across the backend: 7 existing authentication and account endpoints (`POST /api/v1/auth/register`, `POST /api/v1/auth/verify-email`, `POST /api/v1/auth/resend-verification`, `POST /api/v1/auth/login`, `POST /api/v1/auth/refresh`, `POST /api/v1/auth/logout`, and `GET /api/v1/users/me`) plus the 20 `@SocialApiController` endpoints across Steps 08.D, 08.E, 08.G, and 08.H. Step 08.I completes focused cross-endpoint HTTP integration and security verification without adding endpoints, features, or migrations, while Step 08.J covers full project regression and CI.

## 2. Approved endpoint inventory

All endpoints require a valid Bearer JWT. `Existing` means that the actor account must still exist. `Social` means existing, email-verified, and onboarded. Protective operations intentionally retain their narrower service eligibility.

| Endpoint | Request | Public success response | Eligibility | Status |
| --- | --- | --- | --- | --- |
| `GET /api/v1/users/me/onboarding` | None | `completed` | Existing; unverified is incomplete | 200 |
| `POST /api/v1/users/me/onboarding` | `username` | None | Existing and email-verified | 204 |
| `GET /api/v1/users/me/profile` | None | `userId`, `username`, `displayName`, `bio`, `friendListVisibility`, `friendCount` | Social | 200 |
| `GET /api/v1/users/{userId}/profile` | UUID path | `userId`, `username`, `displayName`, `bio`, `friendCount` | Social viewer; target visible and unblocked | 200 |
| `PATCH /api/v1/users/me/profile/display-name` | `displayName` | None | Social | 204 |
| `PATCH /api/v1/users/me/profile/bio` | present nullable `bio` | None | Social | 204 |
| `GET /api/v1/users/search` | `q`, `page`, `size` | Slice of `userId`, `username`, `displayName`, `relationshipContext` | Social | 200 |
| `POST /api/v1/friend-requests` | `recipientId` | `requestId` | Social sender and recipient; approved relationship eligibility | 201 |
| `GET /api/v1/friend-requests/incoming` | `page`, `size` | Slice of `requestId`, `userId`, `username`, `displayName`, `createdAt` | Social | 200 |
| `GET /api/v1/friend-requests/outgoing` | `page`, `size` | Same pending-request fields | Social | 200 |
| `POST /api/v1/friend-requests/{requestId}/accept` | UUID path | None | Authorized recipient and existing Accept eligibility | 204 |
| `POST /api/v1/friend-requests/{requestId}/decline` | UUID path | None | Authorized recipient; actor must exist | 204 |
| `DELETE /api/v1/friend-requests/{requestId}` | UUID path | None | Authorized requester; actor must exist | 204 |
| `GET /api/v1/users/me/friends` | `page`, `size` | Slice of `userId`, `username`, `displayName` | Social | 200 |
| `GET /api/v1/users/{userId}/friends` | UUID path, `page`, `size` | Same friend fields | Social viewer; visibility and bilateral-block policy | 200 |
| `DELETE /api/v1/users/me/friends/{userId}` | UUID path | None | Existing actor; idempotent protective operation | 204 |
| `GET /api/v1/users/me/blocked-users` | `page`, `size` | Slice of `userId`, nullable `username`, `displayName` | Existing actor | 200 |
| `PUT /api/v1/users/me/blocked-users/{userId}` | UUID path | None | Existing actor and target; idempotent protective operation | 204 |
| `DELETE /api/v1/users/me/blocked-users/{userId}` | UUID path | None | Existing actor; idempotent protective operation | 204 |
| `PATCH /api/v1/users/me/friend-list-visibility` | `visibility` | None | Social | 204 |

Profile responses supply the approved friend-count representation. Hidden counts are JSON null, distinct from a visible numeric zero. No separate count endpoint is required. UUID values use canonical strings and public timestamps use ISO-8601 UTC instants. Email, authentication state, private timestamps, block direction, decline history, cooldown details, and avatar object keys are not public fields.

### Step 08.D request and response examples

Onboarding status returns only the completion flag:

```json
{"completed": false}
```

Onboarding completion accepts `{"username":"minhanh"}`. Display-name updates accept `{"displayName":"Nguyễn Minh Anh"}`. Bio updates require the `bio` property and accept a string or explicit null, for example `{"bio":"Coffee and coding."}` or `{"bio":null}`. All three successful mutations return an empty `204` response, including same-value retries and domain no-ops.

Own profile responses use exactly this shape:

```json
{
  "userId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "username": "minhanh",
  "displayName": "Nguyễn Minh Anh",
  "bio": null,
  "friendListVisibility": "PRIVATE",
  "friendCount": 0
}
```

Visible profile responses omit `friendListVisibility` and represent a hidden count explicitly as null:

```json
{
  "userId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
  "username": "another_user",
  "displayName": "Another User",
  "bio": "Coffee and coding.",
  "friendCount": null
}
```

GET onboarding requires only an existing account and returns `completed=false` for an unverified account. POST onboarding requires email verification. Profile reads and mutations require a verified, onboarded actor. Missing or deleted actors return `401`; existing socially ineligible actors return `403 ACTOR_NOT_ELIGIBLE`. Inaccessible, unavailable, unverified, non-onboarded, or bilaterally blocked targets share `404 PROFILE_NOT_ACCESSIBLE`. `PRIVATE` friend-list visibility hides the count from a non-friend but does not hide the basic profile fields.

### Step 08.E User Discovery API

`GET /api/v1/users/search` requires a verified, onboarded actor resolved exclusively from the authenticated JWT subject; client-supplied `actorId` or `viewerId` parameters are ignored. Missing or deleted accounts return `401 UNAUTHORIZED`, and existing unverified or non-onboarded accounts return `403 ACTOR_NOT_ELIGIBLE` (including on empty or short queries).

Query and pagination parameters:

- `q` (required `String`): missing `q` returns `400 INVALID_REQUEST`. Boundary whitespace is stripped while preserving meaningful internal whitespace. Queries exceeding 100 Unicode code points fail with `400 QUERY_TOO_LONG`. Blank queries and effective terms shorter than 2 code points (such as `"a"` or `"@a"`) return `200` with an empty slice (`"items": []`, `"hasNext": false`) for eligible actors.
- Leading `@` selects exact canonical username-only matching (`@ab` and malformed username syntax such as `@minh anh` return `400 INVALID_USERNAME_SEARCH`). Unprefixed input matches exact canonical username or partial display name using PostgreSQL case- and Vietnamese accent-insensitive matching (including `đ`/`Đ` folding and literal wildcard escaping); email addresses are not searchable.
- `page` (optional, default `0`) and `size` (optional, default `20`, maximum `50`): calculated offset (`page * size`) must not exceed `10000`. Caller `sort` (including empty `sort=`) is prohibited and returns `400 INVALID_PAGINATION`.

Candidate filtering and ordering run in PostgreSQL before pagination: the authenticated actor, unverified accounts, profileless accounts, and both block directions are excluded (while unrelated third-party blocks do not hide candidates). Results are ordered exact canonical username match first, then canonical username ascending, then user UUID ascending, with `hasNext` derived from a `size + 1` lookahead and no total count query. Returned page items are enriched within one consistent read-only `REPEATABLE_READ` snapshot without exposing `requestId` or `avatarObjectKey`:

```json
{
  "items": [
    {
      "userId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
      "username": "minhanh",
      "displayName": "Minh Anh",
      "relationshipContext": "NONE"
    }
  ],
  "page": 0,
  "size": 20,
  "hasNext": false
}
```

`relationshipContext` is one of `NONE`, `FRIEND`, `OUTGOING_PENDING`, or `INCOMING_PENDING`; terminal request history (such as `DECLINED` or `CANCELLED`) maps to `NONE`. Successful responses include `Cache-Control: no-store` and `Pragma: no-cache`.

Observed Spring MVC duplicate query-parameter behavior (no custom override added): repeated `q` values are joined with `,` (`?q=minh&q=anh` binds `"minh,anh"`), repeated `page` or `size` binds the first value, and repeated `sort` values are joined with `,` and rejected by `PublicPaginationValidator` with `400 INVALID_PAGINATION`.

## 3. Shared HTTP infrastructure

`SocialApiController` marks production social controllers. `SocialApiExceptionHandler` applies only to controllers carrying that marker, preventing its framework and catch-all handlers from changing existing authentication controllers. Spring Security authentication and access-denied exceptions are rethrown to the security filter chain.

`AuthenticatedActorResolver.requireExistingActor(Jwt)` parses the canonical UUID subject that was already validated by the resource server and performs only `UserRepository.existsById`. It does not accept another identity input and does not require verification or onboarding. A missing/invalid principal state or deleted account uses the existing `CurrentUserNotFoundException` and `401 UNAUTHORIZED` contract. Repository failures propagate and are never reported as false authentication failures.

Future controllers must resolve the actor at the HTTP boundary before calling a service. When a service returns `ACTOR_NOT_ELIGIBLE`, the scoped advice rechecks only the authenticated JWT actor. An existing account returns `403`; a disappeared account returns `401`. If that recheck fails unexpectedly, the response is a sanitized `500`. This classification cannot eliminate deletion races: disappearance before the recheck is classified as `401`, while disappearance immediately after a successful recheck can still produce `403` for the service failure.

Controllers remain non-transactional. Mutation facades retain their existing worker-owned transactions, and read services retain their read-only `REPEATABLE_READ` entry contracts.

## 4. Pagination and public slice

`PublicPaginationValidator` creates an unsorted `PageRequest`. Missing values become page 0 and size 20. Page must be nonnegative; size must be 1–50; checked calculated offset must not exceed 10000; any supplied sort is rejected. Invalid values throw `InvalidPaginationException`, mapped to `400 INVALID_PAGINATION`. Existing internal repository validation is unchanged.

The public schema is:

```json
{
  "items": [],
  "page": 0,
  "size": 20,
  "hasNext": false
}
```

`SliceResponse.from` maps items explicitly, preserves ordering and requested size, and exposes no total, sort, `Pageable`, or Spring implementation metadata.

### Step 08.F.1–F.2 Authorization-before-lock & Post-lock Revalidation

`FriendRequestTransactionService` enforces API-06 before acquiring the canonical relationship advisory lock (`RelationshipAdvisoryLock.acquire(UserPair)`):

- **Request-ID mutations (`accept`, `decline`, `cancel`):**
  1. Resolve `FriendRequestParticipants` via the scalar projection `findParticipantsById(requestId)`; missing requests fail with `REQUEST_NOT_ACCESSIBLE` without locking.
  2. Verify the actor's required role before locking (`RECIPIENT` for `accept` and `decline`; `REQUESTER` for `cancel`). Missing requests, unrelated actors, and wrong participant roles all fail with `REQUEST_NOT_ACCESSIBLE` without acquiring or waiting on the relationship advisory lock.
  3. Acquire the canonical relationship advisory lock.
  4. Fresh-load the managed `FriendRequest` entity via `findById(requestId)` and revalidate that its participants match the pre-lock projection, that the actor still holds the required role, and that the request is `PENDING` (`REQUEST_NOT_PENDING` for terminal states only after authorized role revalidation).
  5. Execute existing post-lock eligibility, block, friendship, clock, and persistence rules unchanged.
- **Send (`send`):**
  1. Reject null inputs and `SELF_REQUEST` before touching repositories or locks.
  2. Verify actor eligibility before acquiring the relationship lock (`userRepository.existsByIdAndEmailVerifiedAtIsNotNull(actorId)` and `userProfileRepository.existsById(actorId)`). Using a scalar existence query pre-lock avoids populating Hibernate's L1 cache with `User` before the lock wait. Ineligible actors fail immediately with `ACTOR_NOT_ELIGIBLE` without acquiring or waiting on the relationship advisory lock.
  3. Acquire the canonical relationship advisory lock.
  4. Revalidate actor eligibility (`findById` + `existsById`) freshly against PostgreSQL after lock acquisition, then evaluate target eligibility, bilateral blocks, active friendship, pending requests, post-lock microsecond clock, and directional decline cooldown inside the lock.

### Step 08.F.3–F.6 Friend Request Query Services

`FriendRequestQueries` adds two privacy-safe scalar `Slice<PendingFriendRequestCandidate>` queries (`requestId`, `counterpartId`, `createdAt`) alongside the existing raw pending-request methods:

- `findVisibleIncomingPending(actorId, pageable)`: `recipientId = actorId`, counterpart is `requesterId`.
- `findVisibleOutgoingPending(actorId, pageable)`: `requesterId = actorId`, counterpart is `recipientId`.

Both queries execute in Criteria API against `FriendRequest`, `User`, and `UserProfile` before pagination: they include only `PENDING` requests whose counterpart exists, has verified `email_verified_at`, and has a `UserProfile`, and exclude bilateral `user_blocks` via `NOT EXISTS` (unrelated third-party blocks do not hide requests). Inconsistent pending-plus-blocked rows are filtered out safely without mutating or repairing `friend_requests`. Ordering preserves the established repository order (`createdAt DESC, id ASC`) with `pageSize + 1` lookahead (`Slice`, no total count query, no caller sort, no managed entity graph loads).

`FriendRequestQueryService` exposes `getIncomingRequests(actorId, pageable)` and `getOutgoingRequests(actorId, pageable)` returning `Slice<FriendRequestSummary>` (`requestId`, counterpart `userId`, `username`, `displayName`, `createdAt`; no email, password data, `avatarObjectKey`, block reasons, or relationship history):

- Validates pagination via `UserDiscoveryPageableValidator` (paged, unsorted, size 1–50, offset 0–10000).
- Runs under `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)` and enforces `requireCompatibleReadTransaction()` so writable or weaker caller transactions fail with `IllegalTransactionStateException`. Does not acquire relationship advisory locks.
- Enforces social actor eligibility (existing account, verified email, completed profile) using `FriendRequestException(ACTOR_NOT_ELIGIBLE)`.
- Batch-enriches non-empty candidate pages with one `userRepository.findAllById` and one `userProfileRepository.findAllById`, preserving candidate ordering and `Slice` metadata while skipping enrichment queries on empty pages. Fails closed with `IllegalStateException` if required enrichment data is missing or unverified without silently dropping selected rows.

### Step 08.G Friend Request REST APIs

`FriendRequestController` exposes the six Friend Request routes under `/api/v1/friend-requests`, deriving `actorId` exclusively via `AuthenticatedActorResolver.requireExistingActor(jwt)` and returning `Cache-Control: no-store` and `Pragma: no-cache` on all successful responses:

- **`POST /api/v1/friend-requests`:** Accepts strict JSON `SendFriendRequestRequest` (`recipientId` validated with `StrictUuidDeserializer`, `@NotNull`, and `StrictJsonRequest`, rejecting missing/null/non-canonical UUIDs, wrong JSON token types, unknown properties, spoofing fields such as `actorId`/`requesterId`/`viewerId`, and empty/malformed bodies with `400 INVALID_REQUEST`). Delegates to `FriendRequestService.send(actorId, recipientId)` and returns `201 Created` via `SocialHttpResponses.noStoreCreated` with no `Location` header:

```json
{
  "requestId": "550e8400-e29b-41d4-a716-446655440000"
}
```

- **`GET /api/v1/friend-requests/incoming` and `GET /api/v1/friend-requests/outgoing`:** Validate `page` (default `0`), `size` (default `20`, max `50`), and prohibited `sort` via `PublicPaginationValidator` (`400 INVALID_PAGINATION` for invalid bounds or caller sort, max offset `10000`) and delegate to `FriendRequestQueryService`. Responses preserve service ordering (`createdAt DESC, id ASC`), filter eligibility/blocks before pagination, serialize `createdAt` as ISO-8601 UTC, omit `avatarObjectKey`/`email`/block details, and use `SliceResponse<FriendRequestSummaryResponse>` (`userId` is the counterpart):

```json
{
  "items": [
    {
      "requestId": "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
      "userId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
      "username": "minhanh",
      "displayName": "Minh Anh",
      "createdAt": "2026-12-07T05:00:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "hasNext": false
}
```

- **`POST /api/v1/friend-requests/{requestId}/accept`:** Uses ordinary Spring MVC UUID path binding (`400 INVALID_REQUEST` when malformed), delegates to `FriendRequestService.accept(actorId, requestId)`, discards the internal friendship UUID per API-17, and returns an empty `204 No Content`. Requires verified, onboarded recipient.
- **`POST /api/v1/friend-requests/{requestId}/decline`:** Delegates to `FriendRequestService.decline(actorId, requestId)` and returns an empty `204 No Content`. Recipient only; retains protective-operation eligibility (actor account must exist; verified email and onboarding are not required) and directional 24-hour decline cooldown.
- **`DELETE /api/v1/friend-requests/{requestId}`:** Delegates to `FriendRequestService.cancel(actorId, requestId)` and returns an empty `204 No Content`. Requester only; retains protective-operation eligibility and allows immediate resend.

Authentication, directional authorization, and business error mappings reuse `SocialApiExceptionHandler`: `401 UNAUTHORIZED` (missing/invalid JWT or deleted account, including post-rollback recheck), `403 ACTOR_NOT_ELIGIBLE`, `400 SELF_REQUEST` / `INVALID_PAGINATION` / `INVALID_REQUEST`, `404 TARGET_UNAVAILABLE` / `REQUEST_NOT_ACCESSIBLE` (uniform across missing requests, unrelated actors, and wrong participant roles without disclosing existence or terminal state), `409 ALREADY_FRIENDS` / `PENDING_REQUEST_EXISTS` / `DECLINE_COOLDOWN_ACTIVE` / `REQUEST_NOT_PENDING` / `RELATIONSHIP_BUSY`, and pre-controller `415` on unsupported `Content-Type`.

### Step 08.H Friend Management and Privacy REST APIs

`FriendManagementController` exposes the final seven routes under `/api/v1/users`, resolving `actorId` exclusively from `AuthenticatedActorResolver.requireExistingActor(jwt)` and setting `Cache-Control: no-store` and `Pragma: no-cache` on every successful response (with empty bodies for all `204` responses):

- **`GET /api/v1/users/me/friends` and `GET /api/v1/users/{userId}/friends`:** Require a verified, onboarded actor (`403 ACTOR_NOT_ELIGIBLE` otherwise). Static `/me/friends` takes precedence over `/{userId}/friends`; `{userId}` uses ordinary Spring MVC UUID binding (`400 INVALID_REQUEST` when malformed). Pagination uses `PublicPaginationValidator` (default `page=0`, `size=20`, max `50`, max offset `10000`, caller `sort` rejected with `400 INVALID_PAGINATION`). Responses return `SliceResponse<FriendSummaryResponse>` (`userId`, `username`, `displayName`; omitting `avatarObjectKey`, `email`, timestamps, and relationship history) and preserve repository ordering (`createdAt DESC, id ASC`) and `hasNext`. Third-party reads enforce `PRIVATE` denial, `FRIENDS_ONLY` active-friendship requirement, `PUBLIC` open access, bilateral viewer-owner block override (`404 FRIEND_LIST_NOT_ACCESSIBLE`), and database-side viewer-member block and profile filtering before pagination:

```json
{
  "items": [
    {
      "userId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
      "username": "minhanh",
      "displayName": "Minh Anh"
    }
  ],
  "page": 0,
  "size": 20,
  "hasNext": false
}
```

- **`DELETE /api/v1/users/me/friends/{userId}`:** Protective operation requiring only an existing actor (verified email and onboarding not required). Rejects self-target with `400 SELF_TARGET`, ends an active friendship preserving historical rows (`UNFRIENDED`), and returns `204` idempotently when no active friendship exists.
- **`GET /api/v1/users/me/blocked-users`:** Protective read requiring only an existing actor. Returns `SliceResponse<BlockedUserResponse>` (`userId`, nullable `username`, `displayName`) ordered by block `createdAt DESC, blockedId ASC`. Blocked targets without a social profile remain visible with fallback `displayName` and explicit JSON `null` for `username`:

```json
{
  "items": [
    {
      "userId": "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
      "username": null,
      "displayName": "Profileless Blocked"
    }
  ],
  "page": 0,
  "size": 20,
  "hasNext": false
}
```

- **`PUT /api/v1/users/me/blocked-users/{userId}`:** Protective operation requiring an existing actor and existing target (`404 TARGET_UNAVAILABLE` if target is missing; `400 SELF_TARGET` if self). Atomically ends any active friendship (`BLOCKED`), transitions any pending friend request to `BLOCKED`, creates the directional block without modifying reverse-direction blocks, and returns `204` idempotently.
- **`DELETE /api/v1/users/me/blocked-users/{userId}`:** Protective operation requiring only an existing actor (`400 SELF_TARGET` if self). Removes only the actor's outgoing block without touching reverse blocks or restoring prior friendships/requests, returning `204` idempotently.
- **`PATCH /api/v1/users/me/friend-list-visibility`:** Requires a verified, onboarded actor (`403 ACTOR_NOT_ELIGIBLE` otherwise). Accepts strict JSON `UpdateFriendListVisibilityRequest` with `StrictVisibilityDeserializer` (`PRIVATE`, `FRIENDS_ONLY`, `PUBLIC`), `@NotNull`, and `StrictJsonRequest`, rejecting missing/null fields, numeric ordinals, non-string JSON tokens, lowercase/unknown enum strings, unknown fields, spoofing keys (`actorId`/`viewerId`), and malformed/empty bodies with `400 INVALID_REQUEST`, and returns `204` (retaining pre-controller `415` on unsupported `Content-Type`):

```json
{
  "visibility": "FRIENDS_ONLY"
}
```

### Step 08.I Cross-Endpoint HTTP Integration, HTTP 415 Decision, and Contract Observations

Step 08.I verified all 20 `@SocialApiController` endpoints end-to-end against real JWT authentication, Spring Security filter chains, production services, and PostgreSQL 17 Flyway schemas without adding product features, schema changes, or changing authentication endpoints.

#### Deferred Pre-Controller HTTP 415 Boundary Investigation & Decision

- **Root cause:** The five JSON-body social mutations (`POST /api/v1/users/me/onboarding`, `PATCH /api/v1/users/me/profile/display-name`, `PATCH /api/v1/users/me/profile/bio`, `POST /api/v1/friend-requests`, and `PATCH /api/v1/users/me/friend-list-visibility`) declare `consumes = MediaType.APPLICATION_JSON_VALUE`. When a request sends an unsupported or missing `Content-Type` (observed: `text/plain`, `application/problem+json`, and omitted `Content-Type`), `RequestMappingHandlerMapping` fails `ConsumesRequestCondition` matching before returning a `HandlerMethod` (`Handler` is `null`). Because `@RestControllerAdvice(annotations = SocialApiController.class)` checks `HandlerMethod` bean types, `SocialApiExceptionHandler.handleUnsupportedMediaType()` is skipped and Spring's `DefaultHandlerExceptionResolver` returns status `415` with `Accept: application/json`, `Accept-Patch: application/json` on `PATCH`, and an empty response body.
- **Evaluated alternatives rejected:**
  - *Broad global exception handling (`GlobalExceptionHandler`):* Would intercept `HttpMediaTypeNotSupportedException` across `/api/v1/auth/*` endpoints (whose existing integration tests do not expect a social error envelope on `415`), violating isolation from authentication behavior.
  - *Path-prefix filtering in global advice or servlet filters:* Brittle path rules under `/api/v1/users/` collide with the non-social account route `GET /api/v1/users/me` (`UserController`), duplicating routing ownership outside `@SocialApiController`.
  - *Removing `consumes = MediaType.APPLICATION_JSON_VALUE` from controller mappings:* Would push validation to Jackson `HttpMessageConverter` after handler selection, altering route-level content negotiation (accepting `application/*+json` media types such as `application/problem+json`) and changing `415` headers (`Accept`) asserted across existing MVC/integration tests.
  - *Custom `RequestMappingHandlerMapping` infrastructure override:* Introduces non-standard framework coupling beyond a narrow bug fix.
- **Decision:** Preserve the existing `consumes = MediaType.APPLICATION_JSON_VALUE` and scoped `SocialApiExceptionHandler` design unchanged, and document the intentional pre-controller `415` empty-body limitation. Any future client-facing envelope unification for pre-handler `415` would require an explicit API-wide error-envelope decision covering Spring MVC handler-selection failures.

#### Observed HTTP Contract Nuances and Ambiguities (Non-Breaking Observations)

- **Duplicate query parameters (`GET /api/v1/users/search`):** No unapproved custom rejection rule was added. Spring MVC binds duplicate `String` query parameters (`?q=a&q=b`) as comma-joined `"a,b"`, while `ConversionService` (`ArrayToObjectConverter`) converts duplicate `Integer` query parameters (`?page=0&page=1`) using the first element (`0`).
- **Duplicate JSON keys (`POST /api/v1/friend-requests`):** Because `StreamReadFeature.STRICT_DUPLICATE_DETECTION` is not enabled globally or per DTO, Jackson 3 accepts duplicate JSON property names with last-property-wins semantics (`{"recipientId":"<id1>","recipientId":"<id2>"}` resolves to `<id2>`). Reported as an observation; no unapproved Jackson configuration was added.
- **Error-response `Cache-Control` vs success `Cache-Control`:** Successful social responses emit `Cache-Control: no-store` and `Pragma: no-cache` explicitly via `SocialHttpResponses`, whereas `SocialApiExceptionHandler` responses inherit Spring Security's `CacheControlHeadersWriter` headers (`Cache-Control: no-cache, no-store, max-age=0, must-revalidate` and `Pragma: no-cache`).
- **Profile `friendCount` vs friend-list visibility separation:** Verified end-to-end that `GET /api/v1/users/{userId}/profile` exposes numeric `friendCount` only when the viewer is the target or an active friend (`null` for non-friends even under `PUBLIC`), while `GET /api/v1/users/{userId}/friends` strictly enforces `PRIVATE`, `FRIENDS_ONLY`, `PUBLIC`, bilateral block denial (`404 FRIEND_LIST_NOT_ACCESSIBLE`), and viewer-member pre-pagination block filtering.
- **Onboarding read vs mutation for unverified actors:** Verified end-to-end that `GET /api/v1/users/me/onboarding` returns `200` `{"completed":false}` for an existing unverified account, whereas `POST /api/v1/users/me/onboarding` fails with `403 ACTOR_NOT_ELIGIBLE`.

## 5. Error contract

All implemented mappings use `{"code":"...","message":"..."}` with fixed safe messages.

| HTTP | Codes |
| --- | --- |
| 400 | `INVALID_USERNAME`, `USERNAME_RESERVED`, `INVALID_DISPLAY_NAME`, `INVALID_BIO`, `QUERY_TOO_LONG`, `INVALID_USERNAME_SEARCH`, `SELF_REQUEST`, `SELF_TARGET`, `INVALID_PAGINATION`, `INVALID_REQUEST` |
| 401 | `UNAUTHORIZED` for missing/deleted authenticated account |
| 403 | `ACTOR_NOT_ELIGIBLE` for an existing but ineligible actor |
| 404 | `PROFILE_NOT_ACCESSIBLE`, `TARGET_UNAVAILABLE`, `REQUEST_NOT_ACCESSIBLE`, `FRIEND_LIST_NOT_ACCESSIBLE` |
| 409 | `USERNAME_TAKEN`, `ALREADY_ONBOARDED`, `ALREADY_FRIENDS`, `PENDING_REQUEST_EXISTS`, `DECLINE_COOLDOWN_ACTIVE`, `REQUEST_NOT_PENDING`, `RELATIONSHIP_BUSY` |
| 415 | Standard Spring empty body (`Accept: application/json`) at pre-controller `consumes` boundary; `UNSUPPORTED_MEDIA_TYPE` if a selected social handler reaches the scoped advice |
| 500 | `INTERNAL_ERROR` |

`RELATIONSHIP_BUSY` uses: `The relationship is temporarily busy. Please try again.` There is no automatic retry.

The scoped advice sanitizes malformed JSON, missing bodies and required parameters, type conversion, validation, and handled media-type failures. A content-type mismatch can occur before Spring selects a controller (`Handler` is null); annotation-scoped advice then cannot supply the application envelope. Step 08.C verifies that the standard status remains 415 and deliberately does not add a global handler that could change authentication behavior. Real social routes must revisit this boundary in Steps 08.D–I. Unsupported methods and unmatched routes retain normal Spring semantics.

## 6. Strict JSON and cache control

`StrictStringDeserializer` remains the strict string mechanism. `StrictUuidDeserializer` accepts only canonical UUID JSON strings. Request DTOs implement `StrictJsonRequest`, whose immutable `@JsonAnySetter` convention rejects unknown properties even though global Jackson behavior is unchanged. Enum-bearing DTOs must use a DTO-local string-only enum deserializer; numeric ordinals are forbidden. Bean validation handles missing non-null fields.

`UpdateBioRequest` uses a required creator property plus strict string deserialization. A missing `bio` property is invalid, explicit null is accepted and forwarded for clearing, a blank string reaches the existing domain normalization and clears the bio, and non-string JSON tokens are rejected. The onboarding and display-name DTOs require non-null strict strings. All three DTOs reject unknown properties locally without changing global Jackson configuration.

`SocialHttpResponses.noStore` produces `Cache-Control: no-store` and `Pragma: no-cache` for sensitive successful responses. It is explicit controller behavior, not a global interceptor, and does not change existing authentication headers.

## 7. Verification

The initial five focused infrastructure classes executed 71 tests successfully after resolving two test-discovered boundaries: DTO-local unknown-property rejection and pre-handler 415 behavior. The final Step 08.C targeted suite executed 202 tests across 11 fresh Surefire XML reports with zero failures, errors, or skipped tests and completed with `BUILD SUCCESS` against disposable PostgreSQL 17 Testcontainers databases.

The final inventory comprised 71 shared social HTTP infrastructure tests and 131 existing authentication/controller/security regression tests: `AuthControllerIntegrationTest` (60), `CurrentUserApiIntegrationTest` (7), `LogoutApiIntegrationTest` (19), `RefreshTokenApiIntegrationTest` (19), `JwtAuthenticationIntegrationTest` (16), and `SecurityIntegrationTest` (10). The shared infrastructure inventory was `SocialHttpInfrastructureMvcTest` (22), `SliceResponseTest` (2), `SocialApiExceptionHandlerTest` (29), `AuthenticatedActorResolverTest` (7), and `PublicPaginationValidatorTest` (11).

`SocialApiExceptionHandler` obtains `AuthenticatedActorResolver` lazily through `ObjectProvider`. This keeps existing authentication `@WebMvcTest` slices compatible when the social resolver is outside their component set. Actor-existence rechecks still require the resolver when that path is exercised; an absent resolver or repository failure is treated as an internal error and is not converted into an unauthenticated response.

Step 08.D final targeted verification executed 232 tests across 14 fresh Surefire XML reports with zero failures, errors, or skipped tests and `BUILD SUCCESS`. This comprised the 202-test Step 08.C infrastructure/authentication regression inventory plus 30 new tests: `SocialOnboardingControllerTest` (8), `SocialProfileControllerTest` (13), and `SocialProfileApiIntegrationTest` (9).

The PostgreSQL API integration coverage used real JWTs, production controllers and services, Flyway V1–V4, and disposable PostgreSQL 17.12 Testcontainers databases. It verified onboarding status/completion/retry/conflict, exact profile allowlists, hidden counts versus numeric zero, self projection, both block directions, uniform target privacy, display-name and bio persistence, null/blank bio clearing, and database non-mutation after rejected input. Actual route testing confirms that a pre-controller unsupported content type retains the standard `415` response and `Accept` header; it does not yet have the scoped application error envelope.

No migration, dependency, application configuration, authentication contract, repository, or business service was changed.

Step 08.E targeted verification executed 305 tests across 20 fresh Surefire XML reports with zero failures, errors, or skipped tests and `BUILD SUCCESS` against disposable PostgreSQL 17.12 Testcontainers databases (full clean regression subsequently completed in Step 08.J.1).

The Step 08.E targeted inventory comprised:

- **Step 08.E HTTP tests (21):** `UserDiscoveryControllerTest` (13) and `UserDiscoveryApiIntegrationTest` (8).
- **Discovery service, repository, and input normalization tests (52):** `UserSearchInputNormalizerTest` (21), `UserDiscoveryServiceTest` (10), `UserDiscoveryRepositoryIntegrationTest` (14), and `UserDiscoveryIntegrationTest` (7).
- **Shared HTTP infrastructure tests (71):** `SocialHttpInfrastructureMvcTest` (22), `SliceResponseTest` (2), `SocialApiExceptionHandlerTest` (29), `AuthenticatedActorResolverTest` (7), and `PublicPaginationValidatorTest` (11).
- **Onboarding and profile HTTP regressions (30):** `SocialOnboardingControllerTest` (8), `SocialProfileControllerTest` (13), and `SocialProfileApiIntegrationTest` (9).
- **Authentication, JWT, and security regressions (131):** `AuthControllerIntegrationTest` (60), `CurrentUserApiIntegrationTest` (7), `LogoutApiIntegrationTest` (19), `RefreshTokenApiIntegrationTest` (19), `JwtAuthenticationIntegrationTest` (16), and `SecurityIntegrationTest` (10).

`UserDiscoveryApiIntegrationTest` verified end-to-end search over real JWTs, production controllers/services/repositories, and Flyway V1–V4: exact username and `@username` matching, partial display-name matching, case- and Vietnamese accent-insensitive matching (including `đ`/`Đ`), email non-searchability, actor self-exclusion, unverified/profileless exclusion, bilateral block exclusion before pagination (while preserving candidates with unrelated third-party blocks), all four `relationshipContext` states plus terminal-history `NONE`, exact-first canonical ordering and `hasNext` pagination, empty/short query handling, `403 ACTOR_NOT_ELIGIBLE` for unverified/non-onboarded actors (including on empty queries), `401 UNAUTHORIZED` for unauthenticated/deleted accounts, `400` error mappings (`INVALID_USERNAME_SEARCH`, `QUERY_TOO_LONG`, `INVALID_PAGINATION`, `INVALID_REQUEST`), strict response field allowlists, ignored client actor overrides, and `Cache-Control: no-store` / `Pragma: no-cache` headers. The pre-controller HTTP `415` limitation noted above remains deferred and unchanged.

Step 08.F.1–F.2 targeted verification executed 298 tests across 18 fresh Surefire XML reports with zero failures, errors, or skipped tests and `BUILD SUCCESS` against disposable PostgreSQL 17.12 Testcontainers databases (full clean regression subsequently completed in Step 08.J.1).

The Step 08.F.1–F.2 targeted inventory comprised:

- **Friend Request unit, repository, advisory-lock, integration, and concurrency tests (190):** `RelationshipLockKeyGeneratorTest` (9), `RelationshipAdvisoryLockIntegrationTest` (8), `FriendRequestRepositoryIntegrationTest` (20), `FriendshipRepositoryIntegrationTest` (35), `FriendRequestServiceTest` (20), `FriendRequestTransactionServiceTest` (47), `FriendRequestSendIntegrationTest` (13), `FriendRequestAcceptIntegrationTest` (11), `FriendRequestResolutionIntegrationTest` (9), and `FriendRequestConcurrencyIntegrationTest` (18).
- **Friend Management regression tests sharing relationship locking (108):** `FriendManagementServiceTest` (17), `FriendManagementTransactionServiceTest` (24), `FriendManagementQueryServiceTest` (14), `FriendManagementBlockIntegrationTest` (14), `FriendManagementUnfriendIntegrationTest` (10), `FriendManagementPrivacyIntegrationTest` (8), `FriendManagementQueryIntegrationTest` (8), and `FriendManagementConcurrencyIntegrationTest` (13).

`FriendRequestTransactionServiceTest` (47) and `FriendRequestConcurrencyIntegrationTest` (18) verified pre-lock non-acquisition for missing requests, wrong participant roles, unrelated actors, and ineligible `send` actors (including deterministic verification that unauthorized callers and ineligible senders complete immediately without entering `advisoryLock` while another transaction holds the PostgreSQL advisory lock), retained post-lock fresh reload, participant/role revalidation, `send` actor eligibility revalidation after an in-flight verification revocation committed while waiting, authorized 3-second lock contention, and fresh handling of a concurrent request deletion while waiting.

Step 08.F.3–F.6 targeted verification executed 345 tests across 23 fresh Surefire XML reports (16 new tests and 329 existing tests) with zero failures, errors, or skipped tests and `BUILD SUCCESS` against disposable PostgreSQL 17.12 Testcontainers databases (full clean regression subsequently completed in Step 08.J.1).

The Step 08.F.3–F.6 targeted inventory comprised:

- **Friend Request read-side new and modified tests (36):** `FriendRequestQueryServiceTest` (7 new), `FriendRequestQueryIntegrationTest` (7 new), and `FriendRequestRepositoryIntegrationTest` (22 total: 2 new, 20 existing).
- **Friend Request mutation, repository, and advisory-lock regressions (170):** `RelationshipLockKeyGeneratorTest` (9), `RelationshipAdvisoryLockIntegrationTest` (8), `FriendshipRepositoryIntegrationTest` (35), `FriendRequestServiceTest` (20), `FriendRequestTransactionServiceTest` (47), `FriendRequestSendIntegrationTest` (13), `FriendRequestAcceptIntegrationTest` (11), `FriendRequestResolutionIntegrationTest` (9), and `FriendRequestConcurrencyIntegrationTest` (18).
- **Friend Management regressions (108):** `FriendManagementServiceTest` (17), `FriendManagementTransactionServiceTest` (24), `FriendManagementQueryServiceTest` (14), `FriendManagementQueryIntegrationTest` (8), `FriendManagementBlockIntegrationTest` (14), `FriendManagementUnfriendIntegrationTest` (10), `FriendManagementPrivacyIntegrationTest` (8), and `FriendManagementConcurrencyIntegrationTest` (13).
- **User Discovery regressions (31):** `UserDiscoveryServiceTest` (10), `UserDiscoveryRepositoryIntegrationTest` (14), and `UserDiscoveryIntegrationTest` (7).

SQL statement and snapshot evidence on PostgreSQL 17.12 Testcontainers:

- Repository `findVisibleIncomingPending` measured `1` prepared statement and `0` managed entity loads.
- `FriendRequestQueryService.getIncomingRequests` measured `5` prepared statements for both `size=1` and `size=6` non-empty pages (bounded regardless of page size) and `3` prepared statements for empty candidate pages.
- Service-owned transactions reported Spring `readOnly = true` and `ISOLATION_REPEATABLE_READ` alongside PostgreSQL `transaction_read_only = on` and `transaction_isolation = repeatable read`; incompatible `READ_COMMITTED` callers were rejected.
- Deterministic concurrency tests paused after candidate selection confirmed that concurrent `accept` and concurrent `block` transitions leave the running `REPEATABLE_READ` query on its consistent snapshot while subsequent queries observe the committed state.

Step 08.G targeted verification executed 350 tests across 22 fresh Surefire XML reports (16 new tests and 334 existing regressions) with zero failures, errors, or skipped tests and `BUILD SUCCESS` against disposable PostgreSQL 17.12 Testcontainers databases (full clean regression subsequently completed in Step 08.J.1).

The Step 08.G targeted inventory comprised:

- **Step 08.G new HTTP tests (16):** `FriendRequestControllerTest` (10) and `FriendRequestApiIntegrationTest` (6).
- **Shared HTTP infrastructure regressions (71):** `SocialHttpInfrastructureMvcTest` (22), `SliceResponseTest` (2), `SocialApiExceptionHandlerTest` (29), `AuthenticatedActorResolverTest` (7), and `PublicPaginationValidatorTest` (11).
- **Friend Request service regressions (81):** `FriendRequestServiceTest` (20), `FriendRequestTransactionServiceTest` (47), `FriendRequestQueryServiceTest` (7), and `FriendRequestQueryIntegrationTest` (7).
- **Existing social controller and API regressions (51):** `SocialOnboardingControllerTest` (8), `SocialProfileControllerTest` (13), `SocialProfileApiIntegrationTest` (9), `UserDiscoveryControllerTest` (13), and `UserDiscoveryApiIntegrationTest` (8).
- **Security, JWT, and authentication regressions (131):** `AuthControllerIntegrationTest` (60), `CurrentUserApiIntegrationTest` (7), `LogoutApiIntegrationTest` (19), `RefreshTokenApiIntegrationTest` (19), `JwtAuthenticationIntegrationTest` (16), and `SecurityIntegrationTest` (10).

Step 08.H targeted verification executed 349 tests across 24 fresh Surefire XML reports (17 new tests and 332 existing regressions) with zero failures, errors, or skipped tests and `BUILD SUCCESS` against disposable PostgreSQL 17.12 Testcontainers databases (full clean regression subsequently completed in Step 08.J.1).

The Step 08.H targeted inventory comprised:

- **Step 08.H new HTTP tests (17):** `FriendManagementControllerTest` (12) and `FriendManagementApiIntegrationTest` (5).
- **Shared HTTP infrastructure regressions (71):** `SocialHttpInfrastructureMvcTest` (22), `SliceResponseTest` (2), `SocialApiExceptionHandlerTest` (29), `AuthenticatedActorResolverTest` (7), and `PublicPaginationValidatorTest` (11).
- **Friend Management service and query regressions (63):** `FriendManagementServiceTest` (17), `FriendManagementTransactionServiceTest` (24), `FriendManagementQueryServiceTest` (14), and `FriendManagementQueryIntegrationTest` (8).
- **Existing social controller and API regressions (67):** `FriendRequestControllerTest` (10), `FriendRequestApiIntegrationTest` (6), `SocialOnboardingControllerTest` (8), `SocialProfileControllerTest` (13), `SocialProfileApiIntegrationTest` (9), `UserDiscoveryControllerTest` (13), and `UserDiscoveryApiIntegrationTest` (8).
- **Security, JWT, and authentication regressions (131):** `AuthControllerIntegrationTest` (60), `CurrentUserApiIntegrationTest` (7), `LogoutApiIntegrationTest` (19), `RefreshTokenApiIntegrationTest` (19), `JwtAuthenticationIntegrationTest` (16), and `SecurityIntegrationTest` (10).

Step 08.I targeted verification executed 291 tests across 21 fresh Surefire XML reports (5 new cross-endpoint PostgreSQL API integration tests and 286 existing HTTP/infrastructure/security regressions) with zero failures, errors, or skipped tests and `BUILD SUCCESS` against disposable PostgreSQL 17.12 Testcontainers databases (full clean regression subsequently completed in Step 08.J.1).

The Step 08.I targeted inventory comprised:

- **Step 08.I cross-endpoint HTTP integration tests (5):** `FriendSystemCrossEndpointIntegrationTest` (5), covering unauthenticated/malformed/expired/deleted-account `401` enforcement and sessionlessness across all 20 social routes, `/api/v1/users/me` stability, ignored query actor overrides, rejected spoofing JSON fields, full end-to-end onboarding -> profile -> discovery -> friend request -> accept -> friend list / visibility transitions -> unfriend -> block -> unblock non-restoration lifecycle, pre-pagination viewer-member block filtering, profileless blocked username nullability, uniform `404 REQUEST_NOT_ACCESSIBLE` boundaries, unverified vs unonboarded vs protective eligibility separation across all 20 endpoints, empirical HTTP `415` / duplicate query & JSON key observations, immediate pre-lock `404` non-waiting by unauthorized/wrong-role actors, and real PostgreSQL 3-second advisory lock contention returning `409 RELATIONSHIP_BUSY` without partial commit or automatic retry.
- **Social controller and API integration regressions (84):** `SocialOnboardingControllerTest` (8), `SocialProfileControllerTest` (13), `SocialProfileApiIntegrationTest` (9), `UserDiscoveryControllerTest` (13), `UserDiscoveryApiIntegrationTest` (8), `FriendRequestControllerTest` (10), `FriendRequestApiIntegrationTest` (6), `FriendManagementControllerTest` (12), and `FriendManagementApiIntegrationTest` (5).
- **Shared HTTP infrastructure regressions (71):** `SocialHttpInfrastructureMvcTest` (22), `SliceResponseTest` (2), `SocialApiExceptionHandlerTest` (29), `AuthenticatedActorResolverTest` (7), and `PublicPaginationValidatorTest` (11).
- **Security, JWT, and authentication regressions (131):** `AuthControllerIntegrationTest` (60), `CurrentUserApiIntegrationTest` (7), `LogoutApiIntegrationTest` (19), `RefreshTokenApiIntegrationTest` (19), `JwtAuthenticationIntegrationTest` (16), and `SecurityIntegrationTest` (10).

### Step 08.J.1 Full Regression, Packaging, and CI Readiness Verification

Final local verification executed `.\mvnw.cmd --batch-mode clean verify` from `backend/` using Maven Wrapper 3.3.4 (Maven 3.10.1) and Java 17 against disposable PostgreSQL 17.12 Testcontainers databases with `BUILD SUCCESS` in `03:32 min`:

- **Surefire results:** `1,570` tests across `120` fresh Surefire XML reports (`121` test Java files minus non-test support helper `MutableClock`), with `0` failures, `0` errors, `0` skipped tests, and `0` `@Disabled` tests. No Failsafe suite (`target/failsafe-reports`) is configured in `backend/pom.xml`.
- **Reconciliation against committed baseline (`1,388`):** Net addition of `+182` tests across Steps 08.C–08.I:
  - Step 08.C (5 new classes): `71` (`SocialHttpInfrastructureMvcTest` `22`, `SliceResponseTest` `2`, `SocialApiExceptionHandlerTest` `29`, `AuthenticatedActorResolverTest` `7`, `PublicPaginationValidatorTest` `11`).
  - Step 08.D (3 new classes): `30` (`SocialOnboardingControllerTest` `8`, `SocialProfileControllerTest` `13`, `SocialProfileApiIntegrationTest` `9`).
  - Step 08.E (2 new classes): `21` (`UserDiscoveryControllerTest` `13`, `UserDiscoveryApiIntegrationTest` `8`).
  - Step 08.F.1–F.2 (modifications to existing classes): `+6` (`FriendRequestTransactionServiceTest` `45 -> 47` = `+2`; `FriendRequestConcurrencyIntegrationTest` `14 -> 18` = `+4`).
  - Step 08.F.3–F.6 (`+16`): `FriendRequestRepositoryIntegrationTest` `20 -> 22` (`+2`), `FriendRequestQueryServiceTest` (`7`), and `FriendRequestQueryIntegrationTest` (`7`).
  - Step 08.G (2 new classes): `16` (`FriendRequestControllerTest` `10`, `FriendRequestApiIntegrationTest` `6`).
  - Step 08.H (2 new classes): `17` (`FriendManagementControllerTest` `12`, `FriendManagementApiIntegrationTest` `5`).
  - Step 08.I (1 new class): `5` (`FriendSystemCrossEndpointIntegrationTest` `5`).
- **Build & executable packaging:** Compiled `177` main source files and `121` test source files (`Java 17`). `spring-boot:repackage` built executable `backend/target/backend-0.0.1-SNAPSHOT.jar` (`67,789,206` bytes, SHA-256 `BF661004C463B2FB95D314E5A9335C394B6DEF4838C9EF1F323179A799F560F8`) alongside original JAR `backend-0.0.1-SNAPSHOT.jar.original` (`257,153` bytes, SHA-256 `1ED012DEA5F8D3D75FD4046888DB82AAFA54D1DD9EE8E3FA88EA3C5AA2452BB6`).
- **CI readiness & local setup notes:** Existing workflow `.github/workflows/backend-ci.yml` (`ubuntu-latest`, Temurin Java 17, `chmod +x mvnw`, `./mvnw --batch-mode clean verify`, Surefire XML artifact upload, CycloneDX BOM + pinned OSV-Scanner `v2.7.1`) aligns with local verification. Windows differences (`Npipe` Docker Desktop socket vs Linux `/var/run/docker.sock`, case-insensitive paths locally vs case-sensitive Linux paths, CRLF/LF git working-tree warnings) are non-blocking. Locally, tests require Docker Desktop running for PostgreSQL 17 Testcontainers (`.\mvnw.cmd --batch-mode clean verify` inside `backend/`); application runtime uses `compose.yaml` (`ping-postgres`) plus `.env` (`POSTGRES_PASSWORD`, `DB_PASSWORD`, `JWT_SECRET`, `RESEND_API_KEY`).

## 8. Remaining work and roadmap

- **08.A — Architecture Review:** complete.
- **08.B — API Contract Decisions:** complete; API-01 through API-20 approved.
- **08.C — Shared HTTP Infrastructure:** complete; source review approved.
- **08.D — Onboarding and Profile APIs:** complete; source review approved.
- **08.E — User Discovery API:** complete; source review approved.
- **08.F — Friend Request Security and Query Services:** complete; source review approved.
- **08.G — Friend Request APIs:** complete; source review approved.
- **08.H — Friend Management and Privacy APIs:** complete; source review approved.
- **08.I — HTTP Integration and Security Testing:** complete; source review approved.
- **08.J.1 — Full Regression, Documentation & Commit Preparation:** complete; source review approved.
- **08.J.2 — Git Commit, Push & Remote CI Verification:** commit prepared; remote CI verification pending.

Step 08.J.1 is complete and approved, with local full clean regression (`1,570` tests across `120` reports, zero failures/errors/skipped) verified. Remaining technical debt and deferred items: pre-controller HTTP `415` empty-body boundary, default Spring/Jackson duplicate query/JSON handling, public avatar media/upload policy (`avatarObjectKey` omitted), Step 09 security/timing side-channel audit, push/in-app notifications and Pings milestones, and remote GitHub Actions CI verification (M2.6 is not marked fully completed until remote CI passes).
