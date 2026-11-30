# PING User and Friend System — Physical Schema Design

**Milestone:** M2.6 — User & Friend System
**Step:** 02.G & 02.H — Flyway Migration V4 and Schema Integration Tests
**Status:** DB-01–DB-09 and TD-01–TD-12 approved and implemented in V4. Strengthened targeted PostgreSQL 17 verification and the local full regression pass; remote CI verification remains pending.

## 1. Scope

This document translates approved decisions DB-01 through DB-09 into the implemented PostgreSQL 17 physical schema:

`backend/src/main/resources/db/migration/V4__create_user_and_friend_system.sql`

The V4 migration creates:

- The `unaccent` extension required by display-name search.
- `user_profiles` for completed social-profile onboarding.
- `friend_requests` for immutable request attempts and their terminal outcomes.
- `friendships` for friendship lifecycle history.
- `user_blocks` for active directional blocks.
- Database constraints and indexes needed for integrity, lookup, concurrency fallback, and user-deletion cascades.

The design preserves the existing `users` table and registration contract. A user without a `user_profiles` row remains a valid authenticated user but has not completed social onboarding.

### Non-goals

- Changing `users`, V1, V2, or V3.
- Backfilling profiles for existing users.
- Defining REST API contracts or Java entities, repositories, or services.
- Implementing notifications, an outbox, avatar object lifecycle, account deletion orchestration, Direct Ping behavior, or group behavior.
- Adding `pg_trgm`, Elasticsearch, GIN search indexes, normalized display-name columns, Redis, or distributed locks.
- Applying the migration to development or production databases, or choosing unresolved product policies.

## 2. Decision Classification

The document uses these labels:

- **APPROVED:** fixed by DB-01 through DB-09, TD-01 through TD-12, or approved product requirements.
- **IMPLEMENTED:** represented in V4 and covered by the targeted schema verification described here.
- **UNRESOLVED:** intentionally not decided by this design.

## 3. Entity Relationship Diagram

```mermaid
erDiagram
    users ||--o| user_profiles : "optionally owns"
    users ||--o{ friend_requests : "sends as requester"
    users ||--o{ friend_requests : "receives as recipient"
    users ||--o{ friendships : "occupies low side"
    users ||--o{ friendships : "occupies high side"
    users ||--o{ friendships : "ends as actor"
    users ||--o{ user_blocks : "creates as blocker"
    users ||--o{ user_blocks : "receives as blocked user"

    users {
        UUID id PK
        VARCHAR email
        VARCHAR display_name
    }

    user_profiles {
        UUID user_id PK,FK
        VARCHAR username UK
        VARCHAR bio
        VARCHAR avatar_object_key
        VARCHAR friend_list_visibility
        TIMESTAMPTZ created_at
        TIMESTAMPTZ updated_at
    }

    friend_requests {
        UUID id PK
        UUID requester_id FK
        UUID recipient_id FK
        VARCHAR status
        TIMESTAMPTZ created_at
        TIMESTAMPTZ resolved_at
    }

    friendships {
        UUID id PK
        UUID user_low_id FK
        UUID user_high_id FK
        TIMESTAMPTZ created_at
        TIMESTAMPTZ ended_at
        UUID ended_by FK
        VARCHAR end_reason
    }

    user_blocks {
        UUID blocker_id PK,FK
        UUID blocked_id PK,FK
        TIMESTAMPTZ created_at
    }
```

`display_name` remains owned only by `users`; it is shown in the ERD to make the profile-search join explicit.

## 4. Table Definitions

### 4.1 `user_profiles`

One row represents completed username onboarding. The shared primary key enforces the approved one-to-zero-or-one relationship with `users`.

| Column | Type | Null | Default | Definition |
| --- | --- | --- | --- | --- |
| `user_id` | `UUID` | No | None | Primary key and FK to `users(id)` with `ON DELETE CASCADE`. |
| `username` | `VARCHAR(24) COLLATE "C"` | No | None | Globally unique lowercase username with deterministic exact-match and ASCII-regex semantics; immutable after creation at the application layer. |
| `bio` | `VARCHAR(160)` | Yes | `NULL` | Optional profile biography. The future application layer normalizes blank input to `NULL`; V4 only enforces the maximum stored length. |
| `avatar_object_key` | `VARCHAR(512)` | Yes | `NULL` | Object-storage reference only; empty or whitespace-only values are rejected. Never image binary data. |
| `friend_list_visibility` | `VARCHAR(20)` | No | `'PRIVATE'` | `PRIVATE`, `FRIENDS_ONLY`, or `PUBLIC`. |
| `created_at` | `TIMESTAMPTZ` | No | `CURRENT_TIMESTAMP` | Profile creation instant. |
| `updated_at` | `TIMESTAMPTZ` | No | `CURRENT_TIMESTAMP` | Last profile mutation instant, maintained by application code. |

**Database-enforced username rules:** length 3–24, lowercase ASCII letters/digits/dot/underscore only, alphanumeric first and last characters, no adjacent separators of either kind, no stored `@`, and global uniqueness.

**Application-enforced rules:** reserved-name policy, input normalization before insert/search, immutability after creation, and normalization of blank bio input to `NULL`. V4 intentionally has no username or timestamp trigger, so direct SQL with sufficient privileges can update a username or omit an `updated_at` change.

`chk_user_profiles_avatar_object_key` permits `NULL` and any value containing at least one non-whitespace character. It rejects the empty string and strings made entirely of POSIX whitespace. It does not trim or otherwise rewrite a nonblank object key.

### 4.2 `friend_requests`

Every valid send creates a new row and UUID. Terminal rows are never reopened.

| Column | Type | Null | Default | Definition |
| --- | --- | --- | --- | --- |
| `id` | `UUID` | No | None | Primary key generated by the application. |
| `requester_id` | `UUID` | No | None | FK to `users(id)` with `ON DELETE CASCADE`. |
| `recipient_id` | `UUID` | No | None | FK to `users(id)` with `ON DELETE CASCADE`. |
| `status` | `VARCHAR(20)` | No | None | `PENDING`, `ACCEPTED`, `DECLINED`, `CANCELLED`, or `BLOCKED`. |
| `created_at` | `TIMESTAMPTZ` | No | `CURRENT_TIMESTAMP` | Request creation instant. |
| `resolved_at` | `TIMESTAMPTZ` | Yes | `NULL` | Terminal transition instant; null only while pending. |

No default is proposed for `status`; requiring the writer to provide `PENDING` makes creation intent explicit.

### 4.3 `friendships`

Each row is one friendship lifecycle. Re-friending creates a new UUID and row.

| Column | Type | Null | Default | Definition |
| --- | --- | --- | --- | --- |
| `id` | `UUID` | No | None | Primary key generated by the application. |
| `user_low_id` | `UUID` | No | None | Canonically lower user UUID; FK to `users(id)` with `ON DELETE CASCADE`. |
| `user_high_id` | `UUID` | No | None | Canonically higher user UUID; FK to `users(id)` with `ON DELETE CASCADE`. |
| `created_at` | `TIMESTAMPTZ` | No | `CURRENT_TIMESTAMP` | Acceptance/friendship creation instant. |
| `ended_at` | `TIMESTAMPTZ` | Yes | `NULL` | End instant; null identifies an active friendship. |
| `ended_by` | `UUID` | Yes | `NULL` | Actor ending the friendship; FK to `users(id)` with `ON DELETE CASCADE`. |
| `end_reason` | `VARCHAR(20)` | Yes | `NULL` | `UNFRIENDED` or `BLOCKED`. |

The three end fields must be either all null or all non-null. `ended_by` must equal one of the pair members.

### 4.4 `user_blocks`

This table stores active directional blocks only. Unblock hard-deletes one directional row.

| Column | Type | Null | Default | Definition |
| --- | --- | --- | --- | --- |
| `blocker_id` | `UUID` | No | None | Composite PK part and FK to `users(id)` with `ON DELETE CASCADE`. |
| `blocked_id` | `UUID` | No | None | Composite PK part and FK to `users(id)` with `ON DELETE CASCADE`. |
| `created_at` | `TIMESTAMPTZ` | No | `CURRENT_TIMESTAMP` | Block creation instant. |

The composite primary key prevents duplicate blocks in the same direction. It still allows independent mutual blocks.

## 5. Database Constraints

### 5.1 Named constraints

| Constraint | Enforcement |
| --- | --- |
| `pk_user_profiles` | One profile per user through shared PK. |
| `fk_user_profiles_user` | Profile owner exists; account deletion cascades. |
| `uq_user_profiles_username` | Global exact username uniqueness. |
| `chk_user_profiles_username_length` | Username length is 3–24 characters. |
| `chk_user_profiles_username_characters` | Only lowercase ASCII letters, digits, dot, and underscore. |
| `chk_user_profiles_username_boundaries` | Starts and ends with a letter or digit. |
| `chk_user_profiles_username_separators` | No adjacent separators, including mixed `._` or `_.`. |
| `chk_user_profiles_avatar_object_key` | Object key is null or contains at least one non-whitespace character. |
| `chk_user_profiles_visibility` | Visibility belongs to the approved value set. |
| `chk_user_profiles_timestamps` | `updated_at >= created_at`. |
| `pk_friend_requests` | Request UUID identity. |
| `fk_friend_requests_requester`, `fk_friend_requests_recipient` | Both users exist; deletion cascades over pending and historical rows. |
| `chk_friend_requests_not_self` | Requester and recipient differ. |
| `chk_friend_requests_status` | Status belongs to the approved value set. |
| `chk_friend_requests_resolution_state` | Pending has no resolution; terminal status has one. |
| `chk_friend_requests_resolution_time` | Resolution is null or not before creation. |
| `pk_friendships` | Friendship lifecycle UUID identity. |
| `fk_friendships_user_low`, `fk_friendships_user_high`, `fk_friendships_ended_by` | Referenced users exist; deletion cascades over historical rows. |
| `chk_friendships_canonical_pair` | Strict `user_low_id < user_high_id`; also prevents self-friendship. |
| `chk_friendships_end_reason` | End reason is null or approved. |
| `chk_friendships_end_metadata` | End fields are all null or all present. |
| `chk_friendships_ended_by_member` | End actor is null or belongs to the pair. |
| `chk_friendships_end_time` | End time is null or not before creation. |
| `pk_user_blocks` | Directional uniqueness. |
| `fk_user_blocks_blocker`, `fk_user_blocks_blocked` | Both users exist; deletion cascades. |
| `chk_user_blocks_not_self` | Blocker and blocked user differ. |

### 5.2 NULL/UNKNOWN safety

PostgreSQL accepts a `CHECK` expression when it is `TRUE` or `UNKNOWN`, so nullable-column constraints must not rely on ordinary comparisons alone.

This design avoids unintended `UNKNOWN` bypasses by:

- Declaring identity, state, and creation columns `NOT NULL`.
- Writing optional timestamp checks as `column IS NULL OR column >= created_at`.
- Writing request resolution rules with explicit `IS NULL` and `IS NOT NULL` branches.
- Writing friendship end metadata with explicit all-null/all-present branches.
- Writing optional end-reason and end-actor rules with explicit null branches.

The permitted null states are intentional; all other combinations evaluate to `FALSE`, not `UNKNOWN`.

## 6. Index Design

PostgreSQL does not automatically index referencing FK columns. Partial indexes also do not cover historical rows outside their predicates. Full indexes listed below are therefore retained where account-deletion cascades must find every referencing row.

### 6.1 `user_profiles`

| Index | Definition | Reason |
| --- | --- | --- |
| `pk_user_profiles` | Unique B-tree on `user_id` | Shared primary key and user-deletion lookup. |
| `uq_user_profiles_username` | Unique B-tree on `username` | Exact normalized username lookup and uniqueness. |

No display-name index is introduced. Display-name search joins `user_profiles` to `users` and applies `unaccent(lower(users.display_name)) LIKE ...`; the approved milestone explicitly excludes `pg_trgm`, GIN, and a normalized column. This may require a scan and must be measured before scale-driven optimization.

### 6.2 `friend_requests`

| Index | Definition | Reason |
| --- | --- | --- |
| `uq_friend_requests_pending_pair` | Unique expression index on `LEAST(requester_id, recipient_id), GREATEST(requester_id, recipient_id)` where status is `PENDING` | Enforces at most one pending request per unordered pair, including crossed sends. |
| `idx_friend_requests_requester_id` | B-tree on `requester_id` | Supports FK cascade and requester history across every status. |
| `idx_friend_requests_recipient_id` | B-tree on `recipient_id` | Supports FK cascade and recipient history across every status. |
| `idx_friend_requests_pending_incoming` | B-tree on `(recipient_id, created_at DESC, id)` where status is `PENDING` | Incoming request listing with deterministic order. |
| `idx_friend_requests_pending_outgoing` | B-tree on `(requester_id, created_at DESC, id)` where status is `PENDING` | Outgoing request listing with deterministic order. |
| `idx_friend_requests_declined_cooldown` | B-tree on `(requester_id, recipient_id, resolved_at DESC, id)` where status is `DECLINED` | Directional lookup of the most recent decline for the 24-hour resend cooldown. |

The full FK indexes are not redundant with the partial indexes because terminal rows of other statuses must remain reachable during cascades.

### 6.3 `friendships`

| Index | Definition | Reason |
| --- | --- | --- |
| `uq_friendships_active_pair` | Unique B-tree on `(user_low_id, user_high_id)` where `ended_at IS NULL` | Enforces at most one active lifecycle per canonical pair. Also supports low-side active lookup. |
| `idx_friendships_pair_history` | B-tree on `(user_low_id, user_high_id, created_at DESC, id)` | Retrieves pair history and supplies a full-row index beginning with the low-side FK. |
| `idx_friendships_user_high_id` | B-tree on `user_high_id` | Supports high-side FK cascade across active and historical rows. |
| `idx_friendships_ended_by` | B-tree on `ended_by` | Supports the `ended_by` FK cascade over historical rows. |
| `idx_friendships_active_user_high` | B-tree on `(user_high_id, user_low_id)` where `ended_at IS NULL` | Reverse-side active-friend lookup; complements the active unique pair index. |

### 6.4 `user_blocks`

| Index | Definition | Reason |
| --- | --- | --- |
| `pk_user_blocks` | Unique B-tree on `(blocker_id, blocked_id)` | Directional uniqueness, blocker-owned list, and blocker FK cascade. |
| `idx_user_blocks_blocked_id` | B-tree on `(blocked_id, blocker_id)` | Reverse-direction lookup and blocked-user FK cascade. |

## 7. Canonical UUID Ordering

### 7.1 Persisted friendship pair

**APPROVED:** `friendships` stores the unordered pair as `user_low_id` and `user_high_id`.

**APPROVED protocol:**

1. Use PostgreSQL UUID ordering as the authoritative order.
2. For SQL persistence, derive values with `LEAST(:user_a::uuid, :user_b::uuid)` and `GREATEST(...)`, or use application values proven by an integration conformance test.
3. Enforce `user_low_id < user_high_id` in the database.
4. Do not use Java `UUID.compareTo` as the canonical rule. Its signed `long` comparison can disagree with unsigned RFC UUID byte ordering for UUIDs whose high bits differ.
5. If application-side ordering is required, serialize each UUID to its 16 RFC 4122 bytes in network order and compare bytes lexicographically as unsigned values. An integration test must compare this result with PostgreSQL `ORDER BY uuid` over boundary fixtures.

The pending-request unique index uses PostgreSQL `LEAST/GREATEST` directly, so it cannot diverge from the database ordering rule.

## 8. Friend Request State Machine

```mermaid
stateDiagram-v2
    [*] --> PENDING: valid send creates new UUID
    PENDING --> ACCEPTED: recipient accepts
    PENDING --> DECLINED: recipient declines
    PENDING --> CANCELLED: requester cancels
    PENDING --> BLOCKED: either user blocks the pair
    ACCEPTED --> [*]
    DECLINED --> [*]
    CANCELLED --> [*]
    BLOCKED --> [*]
```

Rules:

- Terminal rows never transition again and are never reopened.
- A new eligible send creates another UUID and row.
- Accept and friendship creation occur in the same transaction.
- Crossed send does not accept or replace the existing pending request. The partial unique index rejects a second pending row; the application must return the approved non-leaking business outcome.
- Decline cooldown is directional: only the declined requester waits 24 hours. The former recipient may immediately send in the reverse direction.
- Cancel and unfriend add no resend cooldown.
- `PENDING` has `resolved_at IS NULL`; every terminal state has `resolved_at IS NOT NULL`.
- Request actor authorization and valid transition ownership are application-transaction invariants, not expressible by row-local checks.

## 9. Friendship Lifecycle

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: request accepted; new UUID
    ACTIVE --> ENDED_UNFRIENDED: either friend unfriends
    ACTIVE --> ENDED_BLOCKED: either user blocks
    ENDED_UNFRIENDED --> [*]
    ENDED_BLOCKED --> [*]
```

- `ended_at IS NULL` defines an active friendship.
- Unfriend sets all end metadata with reason `UNFRIENDED`.
- Block sets all end metadata with reason `BLOCKED`.
- Ended rows are immutable history and are not reactivated.
- Re-friending creates a new row and UUID.
- The partial unique index protects active-pair uniqueness even if a writer fails to follow the advisory-lock protocol.

## 10. Block Lifecycle

- Block inserts `(blocker_id, blocked_id, created_at)`.
- The PK makes repeated same-direction insertion a uniqueness conflict; application behavior for idempotent retries remains part of the future API contract.
- Mutual blocks are represented by two independent rows.
- In the same pair-locked transaction, block must insert the directional block, resolve any pending request as `BLOCKED`, and end any active friendship as `BLOCKED`.
- Unblock hard-deletes only the actor's directional row.
- Unblock does not reopen requests or restore friendships.
- Shared group membership and Group Ping access are not modified.

## 11. Cross-Table Invariants

### 11.1 Enforced directly by PostgreSQL

- All referenced users exist.
- User deletion cascades through all four new tables, including historical request/friendship rows.
- No self-request, self-friendship, or self-block.
- At most one profile per user and one globally unique normalized username.
- Username shape and visibility value set.
- Valid request states and resolution timestamp consistency.
- At most one pending request per unordered pair.
- Canonical stored friendship pair and valid end metadata.
- At most one active friendship per pair.
- No duplicate block in the same direction.

### 11.2 Enforced by the application transaction

- Both participants are email-verified and have profiles before request interaction.
- Username reserved-name policy and username immutability.
- No send while the pair is blocked, already friends, already pending, or under a directional decline cooldown.
- Actor-specific transition authorization for accept, decline, cancel, unfriend, block, and unblock.
- Accept updates the request and creates the friendship atomically.
- A pending request, active friendship, and active block do not coexist for the same pair after commit.
- Block resolves pending state and active friendship atomically.
- Re-reading state after acquiring the advisory lock.
- Correct display-name search escaping, authorization, block filtering, ranking, and pagination.

These cross-table rules are deliberately not implemented with triggers in V4. They depend on authenticated actor context and coordinated transitions, and are protected by service transactions plus database row constraints/unique indexes.

## 12. Transaction-Level Advisory Locking Protocol

### 12.1 Required operation sequence

For Send, Accept, Decline, Cancel, Unfriend, Block, and Unblock:

1. Begin a Spring transaction with `READ_COMMITTED` isolation.
2. Resolve the authenticated actor and validate basic request shape.
3. Build the unordered canonical UUID pair using the canonical ordering in section 7.
4. Derive the pair lock key using the serialization proposal below.
5. Execute `SELECT pg_advisory_xact_lock(:lock_key)` before reading relationship state used to decide writes.
6. Re-read profiles, verification eligibility, both block directions, current pending request, active friendship, and relevant decline cooldown state as required by the operation.
7. Validate actor authorization and business transition.
8. Apply every state change for the operation in the same transaction.
9. Commit or roll back. PostgreSQL releases a transaction-level advisory lock automatically at transaction end.

Advisory locking is cooperative. The unique indexes remain mandatory defensive constraints but do not replace the protocol.

V4 documents this protocol, but the current Java test suite does not implement lock-key serialization tests or exercise PostgreSQL advisory-lock runtime behavior. Both fixed SHA-256 vectors in section 12.2 were calculated and independently verified outside the Java test suite. Java serialization and advisory-lock runtime coverage belong to the future relationship service implementation.

### 12.2 Lock key serialization

**APPROVED:**

- Namespace bytes: UTF-8 bytes of the exact ASCII string `ping:relationship:v1`.
- Separator: one zero byte (`0x00`) after the namespace.
- Pair bytes: 16 RFC 4122 network-order bytes for `user_low_id`, immediately followed by 16 bytes for `user_high_id`.
- Hash: SHA-256 over the 53-byte sequence (`20 + 1 + 16 + 16`).
- Key bytes: the first eight hash bytes.
- Integer conversion: interpret those bytes as one signed, two's-complement, big-endian 64-bit integer and pass it as PostgreSQL `bigint`.

Java can implement this with JDK `MessageDigest` and `ByteBuffer` without a new dependency. The same pair in either input order must produce the same key. Negative `bigint` keys are valid.

A 64-bit truncation permits a remote hash collision in principle. A collision causes unrelated pairs to serialize temporarily; it does not merge their data or violate integrity. The versioned namespace isolates this protocol probabilistically from other advisory-lock uses.

The ASCII namespace contains 20 UTF-8 bytes. The complete serialized input is 53 bytes: `20 namespace + 1 separator + 16 low UUID + 16 high UUID`.

Independently verified SHA-256 vectors:

| Pair (`low`, `high`) | SHA-256 | First 8 bytes | Signed PostgreSQL `bigint` |
| --- | --- | --- | ---: |
| `00000000-0000-0000-0000-000000000001`, `00000000-0000-0000-0000-000000000002` | `4b79952842305a81fd86ab43337cc41d0b6af0379abaeae4dfb0b737c7f8260f` | `4b79952842305a81` | `5438542025168280193` |
| `00000000-0000-0000-0000-000000000001`, `00000000-0000-0000-0000-000000000006` | `9ca4e11ca9e70046d84ef57da7a9a3d5fc890c90ed676aba71d090f125ff088c` | `9ca4e11ca9e70046` | `-7159349994386423738` |

The vectors were computed from canonical hex UUID bytes rather than platform-specific `Guid`/UUID array layouts. Reversing either input pair must produce the same result.

### 12.3 Lock waiting

`pg_advisory_xact_lock(bigint)` waits until the key is available. **UNRESOLVED:** lock timeout, retry, error mapping, and user-facing failure policy. V4 does not set a timeout.

### 12.4 Protocol limits

- A writer that ignores the lock can still race with compliant writers. Unique indexes prevent duplicate pending/active rows, but they cannot enforce all cross-table invariants.
- Future Account Deletion cannot rely only on cascades if it races with pair operations. It must coordinate with this protocol or introduce an approved account-level strategy; locking every related pair also requires deterministic multi-lock ordering to avoid deadlocks.
- Future Direct Ping authorization reads can race with unfriend/block. Its consistency requirement must determine whether it takes the pair lock, revalidates before commit, or accepts statement-level visibility.
- Advisory locks are database-local and application-defined; every participating service must use exactly the same canonicalization and key version.

## 13. Timestamp Policy

- Use `TIMESTAMPTZ` for every persisted instant, matching V1–V3.
- Use `CURRENT_TIMESTAMP` as the creation and initial profile timestamp default, matching existing migrations. It is not the business clock for a relationship operation that may wait for a lock.
- Future relationship services must acquire the pair advisory lock, re-read current state, then obtain the application `Clock`, truncate the resulting UTC `Instant` to microseconds, and supply explicit relationship creation/transition timestamps.
- Evaluate decline cooldowns using that post-lock time. Do not use PostgreSQL transaction-start `CURRENT_TIMESTAMP` for a business decision after lock waiting.
- Require terminal timestamps to be greater than or equal to creation timestamps.
- `user_profiles.updated_at` is application-maintained; V4 defines no trigger. Every profile mutation must update it in the same transaction.
- Business cooldown evaluation uses the transaction/service clock against the most recent directional `DECLINED.resolved_at`.

Profile timestamps receive approved database defaults while future relationship-service timestamps remain explicit.

## 14. Compatibility with Existing Users and V1–V3

- V4 does not alter `users`; current JPA `User` validation remains unchanged.
- Existing users receive no profile row and remain valid authentication users.
- Registration continues inserting only `users` and authentication records.
- Current tests that insert `users` without profile data remain valid.
- Deleting a user with no social rows behaves exactly as before. If social rows exist, the new FKs cascade them.
- Existing authentication tables and token/session constraints are unchanged.
- Hibernate `ddl-auto=validate` ignores additional unmapped tables. When social entities are added later, their mappings must match column lengths, nullability, shared-PK semantics, and string-valued states.
- Hibernate schema validation does not replace explicit tests for check constraints, expression indexes, partial indexes, extension availability, or cascade actions.
- `FriendSchemaIntegrationTest` explicitly verifies successful Flyway versions 1 through 4, while the existing authentication schema test remains compatible with the additional migration.
- Existing authentication schema tests delete users during cleanup. New `ON DELETE CASCADE` relationships make that cleanup safe if future tests create social rows.

### `unaccent` deployment precondition

PostgreSQL 17 classifies `unaccent` as a trusted extension, but the Flyway role still needs `CREATE` privilege on the database. The extension files must be installed on the PostgreSQL server. V4 installs it in `public` so later queries can use `public.unaccent(...)` without depending on a mutable `search_path`.

If `unaccent` already exists in another schema, `CREATE EXTENSION IF NOT EXISTS ... WITH SCHEMA public` does not relocate it. V4 immediately queries `pg_extension` and `pg_namespace` and raises a clear exception unless the installed schema is exactly `public`. It never relocates, drops, or recreates an existing extension.

The application search query must escape `%`, `_`, and the chosen escape character before wrapping user input in a `LIKE` pattern. The Testcontainers coverage verifies the default rules with Vietnamese samples including `đ` and `Đ`; the design does not assume that deployment-specific rule files are identical without verification.

## 15. Implemented PostgreSQL 17 DDL

This SQL mirrors the implemented V4. Targeted Testcontainers tests verified fresh V1–V4 application, an actual V3-to-V4 upgrade with preserved authentication data, and the approved extension placement scenarios on PostgreSQL 17.

```sql
CREATE EXTENSION IF NOT EXISTS unaccent WITH SCHEMA public;

DO $$
DECLARE
    installed_schema TEXT;
BEGIN
    SELECT namespace.nspname
    INTO installed_schema
    FROM pg_extension extension
    JOIN pg_namespace namespace
        ON namespace.oid = extension.extnamespace
    WHERE extension.extname = 'unaccent';

    IF installed_schema IS DISTINCT FROM 'public' THEN
        RAISE EXCEPTION
            'PING V4 requires extension "unaccent" in schema "public"; found schema "%"',
            COALESCE(installed_schema, '<not installed>');
    END IF;
END
$$;

CREATE TABLE user_profiles (
    user_id UUID NOT NULL,
    username VARCHAR(24) COLLATE "C" NOT NULL,
    bio VARCHAR(160),
    avatar_object_key VARCHAR(512),
    friend_list_visibility VARCHAR(20) NOT NULL DEFAULT 'PRIVATE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT pk_user_profiles
        PRIMARY KEY (user_id),

    CONSTRAINT fk_user_profiles_user
        FOREIGN KEY (user_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT uq_user_profiles_username
        UNIQUE (username),

    CONSTRAINT chk_user_profiles_username_length
        CHECK (CHAR_LENGTH(username) BETWEEN 3 AND 24),

    CONSTRAINT chk_user_profiles_username_characters
        CHECK (username COLLATE "C" ~ '^[a-z0-9._]+$'),

    CONSTRAINT chk_user_profiles_username_boundaries
        CHECK (username COLLATE "C" ~ '^[a-z0-9].*[a-z0-9]$'),

    CONSTRAINT chk_user_profiles_username_separators
        CHECK (username COLLATE "C" !~ '[._]{2}'),

    CONSTRAINT chk_user_profiles_avatar_object_key
        CHECK (
            avatar_object_key IS NULL
            OR avatar_object_key COLLATE "C" ~ '[^[:space:]]'
        ),

    CONSTRAINT chk_user_profiles_visibility
        CHECK (
            friend_list_visibility IN (
                'PRIVATE',
                'FRIENDS_ONLY',
                'PUBLIC'
            )
        ),

    CONSTRAINT chk_user_profiles_timestamps
        CHECK (updated_at >= created_at)
);

CREATE TABLE friend_requests (
    id UUID NOT NULL,
    requester_id UUID NOT NULL,
    recipient_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved_at TIMESTAMPTZ,

    CONSTRAINT pk_friend_requests
        PRIMARY KEY (id),

    CONSTRAINT fk_friend_requests_requester
        FOREIGN KEY (requester_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_friend_requests_recipient
        FOREIGN KEY (recipient_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_friend_requests_not_self
        CHECK (requester_id <> recipient_id),

    CONSTRAINT chk_friend_requests_status
        CHECK (
            status IN (
                'PENDING',
                'ACCEPTED',
                'DECLINED',
                'CANCELLED',
                'BLOCKED'
            )
        ),

    CONSTRAINT chk_friend_requests_resolution_state
        CHECK (
            (status = 'PENDING' AND resolved_at IS NULL)
            OR
            (
                status IN (
                    'ACCEPTED',
                    'DECLINED',
                    'CANCELLED',
                    'BLOCKED'
                )
                AND resolved_at IS NOT NULL
            )
        ),

    CONSTRAINT chk_friend_requests_resolution_time
        CHECK (
            resolved_at IS NULL
            OR resolved_at >= created_at
        )
);

CREATE UNIQUE INDEX uq_friend_requests_pending_pair
    ON friend_requests (
        LEAST(requester_id, recipient_id),
        GREATEST(requester_id, recipient_id)
    )
    WHERE status = 'PENDING';

CREATE INDEX idx_friend_requests_requester_id
    ON friend_requests (requester_id);

CREATE INDEX idx_friend_requests_recipient_id
    ON friend_requests (recipient_id);

CREATE INDEX idx_friend_requests_pending_incoming
    ON friend_requests (recipient_id, created_at DESC, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_friend_requests_pending_outgoing
    ON friend_requests (requester_id, created_at DESC, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_friend_requests_declined_cooldown
    ON friend_requests (
        requester_id,
        recipient_id,
        resolved_at DESC,
        id
    )
    WHERE status = 'DECLINED';

CREATE TABLE friendships (
    id UUID NOT NULL,
    user_low_id UUID NOT NULL,
    user_high_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMPTZ,
    ended_by UUID,
    end_reason VARCHAR(20),

    CONSTRAINT pk_friendships
        PRIMARY KEY (id),

    CONSTRAINT fk_friendships_user_low
        FOREIGN KEY (user_low_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_friendships_user_high
        FOREIGN KEY (user_high_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_friendships_ended_by
        FOREIGN KEY (ended_by)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_friendships_canonical_pair
        CHECK (user_low_id < user_high_id),

    CONSTRAINT chk_friendships_end_reason
        CHECK (
            end_reason IS NULL
            OR end_reason IN ('UNFRIENDED', 'BLOCKED')
        ),

    CONSTRAINT chk_friendships_end_metadata
        CHECK (
            (
                ended_at IS NULL
                AND ended_by IS NULL
                AND end_reason IS NULL
            )
            OR
            (
                ended_at IS NOT NULL
                AND ended_by IS NOT NULL
                AND end_reason IS NOT NULL
            )
        ),

    CONSTRAINT chk_friendships_ended_by_member
        CHECK (
            ended_by IS NULL
            OR ended_by IN (user_low_id, user_high_id)
        ),

    CONSTRAINT chk_friendships_end_time
        CHECK (
            ended_at IS NULL
            OR ended_at >= created_at
        )
);

CREATE UNIQUE INDEX uq_friendships_active_pair
    ON friendships (user_low_id, user_high_id)
    WHERE ended_at IS NULL;

CREATE INDEX idx_friendships_pair_history
    ON friendships (
        user_low_id,
        user_high_id,
        created_at DESC,
        id
    );

CREATE INDEX idx_friendships_user_high_id
    ON friendships (user_high_id);

CREATE INDEX idx_friendships_ended_by
    ON friendships (ended_by);

CREATE INDEX idx_friendships_active_user_high
    ON friendships (user_high_id, user_low_id)
    WHERE ended_at IS NULL;

CREATE TABLE user_blocks (
    blocker_id UUID NOT NULL,
    blocked_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT pk_user_blocks
        PRIMARY KEY (blocker_id, blocked_id),

    CONSTRAINT fk_user_blocks_blocker
        FOREIGN KEY (blocker_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_user_blocks_blocked
        FOREIGN KEY (blocked_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_user_blocks_not_self
        CHECK (blocker_id <> blocked_id)
);

CREATE INDEX idx_user_blocks_blocked_id
    ON user_blocks (blocked_id, blocker_id);
```

## 16. Schema Integration Test Coverage

`FriendSchemaIntegrationTest` extends the real PostgreSQL 17 Testcontainers schema suite; it does not use H2.

### Migration and extension

- Flyway history contains successful version `4` while preserving versions 1–3.
- An actual V3-to-V4 upgrade compares persisted values for `users`, `user_identities`, `auth_sessions`, `auth_refresh_tokens`, and `email_verification_tokens`, and confirms that profiles are not backfilled.
- All four tables, named constraints, and indexes exist.
- `unaccent` exists in the expected schema. Required migration-role privileges are documented, but restricted-role privilege testing has not been implemented.
- `public.unaccent(lower(...))` handles representative Vietnamese accents, including explicit `đ` and `Đ` fixtures.

### `user_profiles`

- A user may have zero or one profile; a second profile for the same user fails.
- Missing user FK fails; deleting the user cascades the profile.
- Valid boundary usernames of lengths 3 and 24 succeed.
- Uppercase, `@`, unsupported characters, leading/trailing separator, adjacent same separators, and adjacent mixed separators fail by the expected named constraint.
- Duplicate username fails by `uq_user_profiles_username`.
- Every visibility value succeeds; invalid or null visibility fails.
- `updated_at < created_at` fails.
- Existing users and existing registration-style inserts need no profile.

### `friend_requests`

- Valid pending and each valid terminal representation succeed.
- Invalid/null status fails.
- Self-request and missing participant FKs fail.
- Pending with non-null `resolved_at` fails.
- Every terminal status with null `resolved_at` fails.
- `resolved_at < created_at` fails.
- Same-direction and opposite-direction sequential pending duplicates fail through `uq_friend_requests_pending_pair`; concurrent duplicate coverage belongs to the future service concurrency suite.
- Multiple historical rows and a later pending row for the same pair succeed.
- User deletion cascades both requester and recipient historical rows.
- PostgreSQL catalog metadata confirms that full FK indexes are present independently of partial indexes. The current schema suite does not assert an `EXPLAIN` execution plan.

### `friendships`

- Canonical active pair succeeds; equal or reversed stored pair fails.
- Missing users fail FK checks.
- All-null active end metadata succeeds.
- Every partial end-metadata combination fails.
- Invalid end reason, non-member `ended_by`, and `ended_at < created_at` fail.
- A second active row for the pair fails; historical lifecycles plus one active row succeed.
- User deletion cascades rows through low, high, and ended-by references.

### `user_blocks`

- Directional block succeeds; duplicate same direction fails.
- Reverse-direction block succeeds independently.
- Self-block and missing users fail.
- Deleting either user cascades the row.

### NULL/UNKNOWN regression matrix

For each nullable constraint, explicitly test every null combination rather than assuming the check works. Assert SQLSTATE and named constraint where the PostgreSQL driver exposes it.

## 17. Future Service Concurrency Test Plan

This plan is not implemented by the current schema test suite. Future service tests should use real PostgreSQL Testcontainers, bounded waits, separate transactions/connections, and observable blocking through `pg_locks` or `pg_blocking_pids()` as appropriate.

- Two same-direction sends: one pending row; the loser observes current state after locking.
- Crossed sends: one pending row; no automatic acceptance.
- Send racing with block: final state has the block, no pending request, and no active friendship.
- Two accepts: exactly one transition and one active friendship.
- Accept racing with decline/cancel: only the lock winner's valid transition commits; the loser re-reads terminal state.
- Accept racing with block: no post-commit coexistence of block and active friendship.
- Two unfriend operations: one end transition, preserved first valid metadata.
- Unfriend racing with block: final active friendship absent; reason follows the serialized valid transition and approved service semantics.
- Block racing with unblock in the same direction: serialized deterministic state based on operation order and preconditions.
- Opposite-direction mutual blocks: both directional rows can commit while pair operations remain serialized.
- Re-friend after an ended lifecycle: new UUID, old history unchanged, one active row.
- Same pair in reversed input order derives the same advisory key.
- Java lock-key test vectors match fixed expected signed `bigint` values.
- Java canonical UUID ordering matches PostgreSQL for random and high-bit boundary UUIDs.
- Different pairs do not block one another except for the documented theoretical 64-bit hash collision.
- Rollback releases the transaction advisory lock and rolls back all state changes.
- Technical failures after partial in-transaction updates roll back request, friendship, and block changes atomically.
- Lock-wait behavior is tested only after the timeout/error policy is approved.

## 18. Risks, Limitations, and Unresolved Decisions

### Approved technical decisions implemented in V4

1. Deterministic 53-byte advisory-key serialization and signed big-endian 64-bit conversion are approved for future services; no locking Java code is introduced by V4.
2. `unaccent` is installed in `public` with fail-fast schema verification.
3. Creation/profile timestamps retain `CURRENT_TIMESTAMP` defaults; future relationship services use explicit post-lock timestamps.
4. Request status has no database default and application creation starts explicitly at `PENDING`.
5. Username validation uses `C` collation; the column also uses `C` for deterministic exact matching and uniqueness.
6. Username immutability and profile `updated_at` maintenance remain application invariants without triggers.
7. Bio is `VARCHAR(160)` and blank input is normalized to null by the future application layer.
8. Avatar object keys are `VARCHAR(512)` and the database rejects empty or whitespace-only non-null values.
9. The reviewed partial operational and full historical FK index strategy is implemented without duplicating PK/unique indexes.

### Potential bugs or consistency hazards

- Java `UUID.compareTo` can produce a different canonical order from the database; using it would split lock keys and violate the pair protocol.
- A `CHECK` written as only `resolved_at >= created_at` or `ended_at >= created_at` would allow null through `UNKNOWN` without enforcing state coupling.
- Partial operational indexes alone would leave historical FK rows unindexed and make account-deletion cascades expensive.
- `IF NOT EXISTS` does not guarantee that an existing `unaccent` extension is installed in `public` or uses expected rule files.
- Display-name `LIKE` input that does not escape `%`, `_`, and the escape character changes search semantics and can create unexpectedly broad scans.
- Without a trigger, direct privileged SQL can mutate an immutable username or fail to advance `updated_at`; this is an approved limitation.
- Advisory locks do not protect operations that ignore the protocol, and they do not by themselves make authorization reads linearizable.
- Multiple cascade paths from `friendships` are intentional but require integration coverage on real PostgreSQL.
- No trigram/normalized index means accent-insensitive partial display-name search may become slow as the user population grows.

### Product and architecture decisions intentionally unresolved

- Friend-count visibility and count semantics after block filtering.
- Reserved username list.
- Username reuse after Account Deletion.
- Avatar provider, access control, validation, cleanup, and object lifecycle.
- Search query length, explicit-`@` behavior, pagination contract, ranking tie-breaker, and filtered count semantics.
- Exact REST API and error contracts.
- Notification persistence and delivery architecture.
- Lock timeout, retry, and error-handling policy.
- Data retention beyond the approved lifecycle history decisions.
- Idempotent API semantics for repeated block/unblock and other retries.

None of these unresolved items should add tables or expand V4 without separate approval.

## 19. PostgreSQL 17 References

- [PostgreSQL 17 UUID type and comparison support](https://www.postgresql.org/docs/17/datatype-uuid.html)
- [PostgreSQL 17 UUID functions and operators](https://www.postgresql.org/docs/17/functions-uuid.html)
- [PostgreSQL 17 transaction-level advisory lock functions](https://www.postgresql.org/docs/17/functions-admin.html#FUNCTIONS-ADVISORY-LOCKS)
- [PostgreSQL 17 advisory-lock semantics and cooperative limitation](https://www.postgresql.org/docs/17/explicit-locking.html#ADVISORY-LOCKS)
- [PostgreSQL 17 `unaccent` extension](https://www.postgresql.org/docs/17/unaccent.html)
- [PostgreSQL 17 `CREATE EXTENSION` privileges and schema placement](https://www.postgresql.org/docs/17/sql-createextension.html)
