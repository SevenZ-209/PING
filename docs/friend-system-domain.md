# PING Friend System Domain Model

## Scope

This document records the approved domain-modeling decisions for M2.6. It complements the physical schema specification without redefining database constraints or product requirements.

## Approved Decisions

- **DM-01 — Package strategy:** Preserve the existing layer-based structure. Domain entities, persistent enums, composite IDs, and closely related value objects belong to `com.ping.backend.entity`.
- **DM-02 — Foreign keys:** Represent foreign keys as scalar `UUID` fields rather than JPA associations.
- **DM-03 — User profile identity:** `UserProfile` uses the existing user UUID as a scalar shared primary key.
- **DM-04 — User block identity:** `UserBlock` uses an `@EmbeddedId` composite key represented by `UserBlockId`.
- **DM-05 — Domain model:** Use a hybrid model. Entities enforce row-local invariants; services coordinate cross-entity workflows.
- **DM-06 — Lifecycle policy:** Entity lifecycle transitions are strict. Invalid or repeated transitions are rejected.
- **DM-07 — Construction:** New entities use static factory methods and protected no-argument constructors for JPA.
- **DM-08 — Exceptions:** Required null arguments use `NullPointerException`, malformed construction and invalid arguments use `IllegalArgumentException`, and invalid lifecycle transitions use `IllegalStateException`.
- **DM-09 — User pair:** `UserPair` is an immutable Java 17 record that canonicalizes two distinct user UUIDs using PostgreSQL-compatible unsigned ordering.
- **DM-10 — Equality:** JPA entities do not override `equals` or `hashCode`. Value objects and composite IDs use value equality.
- **DM-11 — Enum persistence:** Persistent enums use `EnumType.STRING`.

## Identity and Time

Relationship entities use application-assigned UUIDs. `UserProfile` reuses its owning user UUID, while directional blocks use the ordered `(blockerId, blockedId)` composite identity. Services obtain operation timestamps from the application `Clock` after required locking, truncate them to microseconds, and pass them explicitly to entities. Entities validate timestamp relationships but do not acquire the clock.

## Canonical User Pair

`UserPair.of(first, second)` and direct record construction reject null or equal IDs and always expose the PostgreSQL-lower UUID as `lowId`. Ordering compares the UUID most-significant and least-significant 64-bit segments with unsigned comparison. This is equivalent to unsigned lexicographic comparison of the 16 RFC UUID network-order bytes. Java `UUID.compareTo` is not used.

`UserPair` represents an unordered relationship pair. It is distinct from the directional `UserBlockId`. Advisory-lock key serialization and acquisition are outside the current implementation.

## User Profile

`UserProfile` maps to `user_profiles` using field-access JPA. Its scalar `userId` is both the application-supplied identity and the shared primary key. No JPA association, generated value, or `MapsId` mapping is used. The user ID, canonical username, and creation timestamp are immutable through both the public domain API and non-updatable column mappings.

`UserProfile.create(userId, username, now)` creates an empty profile with `PRIVATE` friend-list visibility and equal creation/update timestamps. It accepts an already normalized username and enforces the V4 stored form: 3–24 lowercase ASCII letters, digits, dots, or underscores; alphanumeric boundaries; and no adjacent separators. Input normalization, reserved-name checks, availability, uniqueness-conflict mapping, and verified-user eligibility remain service responsibilities.

Bio and avatar-object-key limits are measured in Unicode code points, matching PostgreSQL character-length intent rather than Java UTF-16 code units. Bio updates normalize null or Unicode-blank input to null. Avatar updates use null for removal and reject Unicode-blank non-null keys. A value is Unicode-blank when it is empty or every code point is recognized by `Character.isWhitespace` or `Character.isSpaceChar`; this application rule intentionally covers Unicode spaces beyond the V4 `C`-collated POSIX whitespace check. Nonblank values are preserved exactly without trimming or rewriting.

`updateBio`, `updateAvatarObjectKey`, and `updateFriendListVisibility` validate all input before mutation and set `updatedAt` to the supplied `Instant`. The instant may equal, but must not precede, the current update timestamp. Services remain responsible for obtaining the clock after required locking and truncating persisted timestamps to microseconds.

## Friend Request

`FriendRequest` maps to `friend_requests` using field-access JPA and scalar UUID foreign keys. Its application-supplied request ID, directional requester and recipient IDs, and creation timestamp are non-updatable. Creation preserves requester/recipient direction, rejects self-requests, starts explicitly in `PENDING`, and leaves `resolvedAt` null. The entity does not generate an ID or obtain the clock.

The local lifecycle is strict: only `PENDING` may transition through `accept`, `decline`, `cancel`, or `markBlocked` to `ACCEPTED`, `DECLINED`, `CANCELLED`, or `BLOCKED`. A successful transition stores the supplied resolution instant, which may equal but cannot precede creation. Terminal requests cannot transition again, switch terminal outcome, or reopen; failed transitions preserve the original state.

The entity does not authorize actors or evaluate verified-user/profile eligibility, decline cooldowns, blocks, duplicate pending requests, friendship creation, notifications, transactions, or concurrency. Future services coordinate those cross-entity responsibilities and invoke the appropriate local transition inside the approved transaction and locking protocol.

## Friendship

`Friendship` maps to `friendships` using field-access JPA and scalar UUID foreign keys. Its application-supplied lifecycle ID, canonical participant IDs, and creation timestamp are non-updatable. `Friendship.create(id, firstUserId, secondUserId, now)` delegates pair ordering to `UserPair`, so reversed input and high-bit UUIDs follow the same PostgreSQL-compatible unsigned ordering. The entity does not generate an ID or obtain the clock.

Active state is derived from `endedAt == null`; no redundant status column or enum exists. A newly created lifecycle has all three end fields null. `end(endedBy, reason, now)` strictly transitions an active friendship to ended by setting `endedAt`, `endedBy`, and `endReason` together. The actor must be one of the canonical pair members, both `UNFRIENDED` and `BLOCKED` are supported, and the supplied instant may equal but cannot precede creation. Validation completes before mutation, and an ended lifecycle rejects every repeated transition without replacing its historical metadata.

An ended friendship cannot be reopened, restored, or reset. Re-friending is represented by a new `Friendship` lifecycle with a new UUID while the earlier row remains immutable history. Active-pair uniqueness is enforced by V4 and future repository/service coordination rather than by an in-memory entity instance.

The entity owns only its row-local construction and ending invariants. Future services authorize the authenticated actor and coordinate request acceptance, active-pair lookup, block checks, friend-list queries, notifications, transactions, advisory locking, Direct Ping access, and group-related behavior.

## User Block

`UserBlock` maps to `user_blocks` using field-access JPA. Its `@EmbeddedId` is a `UserBlockId`, and its supplied creation timestamp is required and non-updatable. The entity contains no generated value, association, status, active flag, terminal timestamp, or mutable business field.

`UserBlockId` is an `@Embeddable`, `Serializable` value object containing the non-null, non-updatable `blockerId` and `blockedId` columns. It rejects self-blocks and implements value-based equality and hashing over both UUIDs. Identity is directional: `(A, B)` represents A blocking B and is different from `(B, A)`. Unlike `UserPair`, it never canonicalizes or reorders participants.

`UserBlock.create(blockerId, blockedId, now)` constructs the validated composite ID and preserves the supplied timestamp. A block instance represents an existing immutable directional row. Unblock is a future repository deletion of exactly that directional key; the entity has no soft-delete, restore, or unblock transition.

The entity and composite ID own only local construction invariants. Future repositories and services handle user existence, authenticated actor authorization, profile eligibility, duplicate and mutual-block queries, request resolution, friendship ending, hard deletion, transactions, advisory locking, notifications, Direct Ping access, and group behavior. Repeated block/unblock and API idempotency semantics remain undecided at the future service/API boundary.

## Persistence Verification

`FriendDomainPersistenceIntegrationTest` verifies the approved mappings against a disposable PostgreSQL 17 Testcontainer with Flyway V1–V4 and Hibernate `ddl-auto=validate`. Tests use explicit `TransactionTemplate` boundaries, persist through `EntityManager`, flush and clear the persistence context, then reload from PostgreSQL. `JdbcClient` queries independently verify representative stored UUIDs, nullable columns, enum strings, and microsecond-precision timestamps.

The suite verifies the `UserProfile` shared primary key without a generated identifier or association, all `FriendListVisibility` strings, dirty checking for every profile mutation, SQL-null clearing, immutable fields, a bio fixture containing 160 supplementary Unicode code points, and an avatar fixture containing 512 BMP Unicode characters. Supplementary-character avatar validation is covered by `UserProfileTest`. It verifies every terminal `FriendRequestStatus`, null pending resolution, dirty-checked transitions, immutable directional identity, strict behavior after reload, and historical-plus-pending coexistence. `Friendship` coverage includes reversed and high-bit canonical construction, nullable active metadata, both `FriendshipEndReason` values, both participant positions as end actor, strict ended history after reload, and re-friending through a new lifecycle. `UserBlock` coverage verifies `EmbeddedId` lookup by an equal key, exact directional storage, mutual rows, one-direction removal, and recreation after removal.

Hibernate schedules inserts and updates independently. A flush sends pending SQL to PostgreSQL within the current transaction but does not commit that transaction. Tests explicitly flush a request's terminal transition before inserting a new pending request for the same pair and flush a friendship ending before inserting a replacement active lifecycle. Directional block deletion is flushed, and its transaction completes before the same composite key is recreated in a later transaction. These tests verify the explicit ordering used by the suite; they do not assert that omitting an explicit flush necessarily fails. The approved partial unique indexes, primary key, and V4 remain unchanged.

The Step 03.I targeted execution ran ten test classes and passed 283 tests with zero failures, errors, or skipped tests. This includes 142 domain unit tests, five PostgreSQL ordering-conformance tests, 18 friend-domain persistence tests, 92 friend-schema tests, and 26 authentication-schema tests. Full regression and remote CI were not run in this step.

This verification covers entity mappings and row-local persistence behavior only. Repository queries, authenticated authorization, cross-entity workflows, transaction orchestration, concurrency, advisory locking, notifications, Direct Ping behavior, and group behavior remain future service-level responsibilities.

## Responsibility Boundaries

Entities own construction validity, local state transitions, terminal-state immutability, and row-local timestamp consistency. Database constraints remain the final protection for keys, foreign keys, allowed stored values, uniqueness, and row-local consistency. Repositories own persistence and explicit queries. Services own authorization, eligibility, cooldown enforcement, cross-table invariants, transaction boundaries, concurrency, advisory locking, and notification coordination.

## Final Domain Layer Verification

Local full regression for Step 03.J passed 897 automated tests
across 66 Surefire test reports, with zero failures, errors,
or skipped tests.

The domain model adds 165 automated test executions:

- 142 domain unit tests.
- 5 PostgreSQL UUID ordering-conformance tests.
- 18 JPA persistence integration tests.

All four friend-domain JPA entities have been verified against
PostgreSQL 17 and Flyway V1–V4.

Remote CI verification remains pending.

Repository queries, service workflows, authorization,
transaction orchestration, and advisory locking remain
outside the completed domain-layer scope.

## Current Cross-Layer Status

The domain layer completed Step 03.J with:

- `FriendRequestStatus`
- `FriendshipEndReason`
- `FriendListVisibility`
- `UserPair`
- Unit and PostgreSQL ordering-conformance tests for `UserPair`
- `UserProfile`
- Domain unit tests for `UserProfile`
- `FriendRequest`
- Domain unit tests for `FriendRequest`
- `Friendship`
- Domain unit tests for `Friendship`
- `UserBlockId`
- Domain unit tests for `UserBlockId`
- `UserBlock`
- Domain unit tests for `UserBlock`
- PostgreSQL JPA persistence integration coverage for all friend-domain entities

Subsequent completed layers preserve these domain contracts. Friend-system repositories completed Step 04, and the advisory-lock infrastructure plus Send, Accept, Decline, and Cancel workflows completed Step 05. Steps 06.C-G complete Unfriend, Block, Unblock, owner and third-party friend queries, privacy-aware counts, visibility updates, and their PostgreSQL concurrency verification without changing domain entities. Controllers, public DTOs, and authenticated-principal integration remain unimplemented.
