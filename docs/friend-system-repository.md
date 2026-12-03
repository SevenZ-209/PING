# PING Friend System Repository Layer

## Scope

This document records the approved repository decisions for M2.6 and the initial profile, friend-request, friendship, and user-block repository implementations. It complements the physical schema and domain-model documents without redefining their constraints or business rules.

## Approved Decisions

- **RP-01:** Creation uses explicit `EntityManager.persist`; updates use dirty checking on managed entities.
- **RP-02:** Commands and complex queries use separate `*Commands` / `*CommandsImpl` and `*Queries` / `*QueriesImpl` fragments.
- **RP-03:** Internal MVP list queries use `Slice` and `Pageable`.
- **RP-04:** List queries define fixed deterministic ordering with UUID tie-breakers.
- **RP-05:** Unused historical friendship queries remain deferred.
- **RP-06:** Privacy filtering occurs in the database before pagination; service authorization decides whether a third-party list or count may be requested.
- **RP-07:** Complex queries use Criteria API first. PostgreSQL-specific optimization requires measured justification.

## Persistence and Transactions

All friend-domain identities are assigned by the application. Newly constructed profiles, friend requests, friendships, and user blocks are passed to their `persist` command fragments, which delegate directly to `EntityManager.persist`. They do not call `save`, `merge`, or `flush`, and they require an active caller-owned transaction. This is a creation-path convention; it does not replace future service validation, authorization, or conflict handling.

Using explicit persist prevents a duplicate shared primary key from being treated as an update. Duplicate primary keys and usernames are rejected by PostgreSQL, with violations potentially raised during persist, flush, or commit. Exception-to-API mapping remains a service/API responsibility.

Existing profiles, requests, friendships, and blocks are loaded inside the service transaction. Mutable entities are updated through managed-entity dirty checking, while exact directional blocks are deleted as managed entities through the inherited `delete` method. Repositories do not start independent workflow transactions. Services decide when an explicit flush is required for statement ordering. Ending an active friendship and inserting its replacement in the same transaction requires the end update to be flushed before the replacement insert so that the partial active-pair unique index observes the intended statement order.

The tested same-transaction block recreation sequence flushes the removal and then clears the persistence context before persisting the replacement. This verifies one valid sequence; it does not establish that clearing the entire persistence context is universally required. `EntityManager.clear` detaches every managed entity and must not be introduced into a future service workflow without specific justification and analysis of pending changes. Alternative identity-specific persistence-context handling may be evaluated with the service transaction design.

## UserProfileRepository Contracts

`UserProfileRepository` extends `JpaRepository<UserProfile, UUID>` and `UserProfileCommands`.

- `findById`, `existsById`, and `findAllById` are inherited.
- `findByUsername` performs exact stored-value lookup and returns an optional profile.
- `existsByUsername` performs exact stored-value existence checking.
- `findByIdForUpdate` loads one profile using `PESSIMISTIC_WRITE` for serialized visibility updates.
- `persist` inserts a newly constructed profile with its assigned shared primary key.

The repository does not normalize, lowercase, trim, or remove an `@` prefix. Input normalization and uniqueness-conflict mapping belong to future services. `findAllById` does not define result ordering; callers must map results by user ID when correlating batch data.

## FriendRequestRepository Contracts

`FriendRequestRepository` extends `JpaRepository<FriendRequest, UUID>`, `FriendRequestCommands`, and `FriendRequestQueries`. The immutable scalar projection `FriendRequestParticipants` is placed in `com.ping.backend.repository` because it is an internal repository contract rather than an API DTO.

- `findById` and `flush` are inherited.
- `persist` inserts a newly constructed request with its assigned UUID.
- `findParticipantsById` selects only directional requester and recipient UUIDs. It does not load a managed request or acquire a lock; future services use it before acquiring the approved pair advisory lock.
- `findPendingByPair` accepts a canonical `UserPair` and matches `PENDING AND ((A -> B) OR (B -> A))`. Terminal and unrelated rows are excluded.
- `findIncomingPending` and `findOutgoingPending` return only pending rows with fixed `createdAt DESC, id ASC` ordering.
- `findLatestDeclinedResolvedAt` returns the newest decline timestamp for one exact requester-to-recipient direction. It uses a single-row query and does not evaluate cooldown policy or infer resets from other history.

List queries require a non-null paged `Pageable` with no caller-provided sort. Offset must be nonnegative and fit the JPA integer limit; page size must be positive and permit `pageSize + 1` retrieval. The implementation returns at most `pageSize` rows, derives `hasNext` from the extra row, and executes no total-count query. Invalid pagination is rejected by the repository layer; Spring exception translation exposes invalid non-null pagination as `InvalidDataAccessApiUsageException` with an `IllegalArgumentException` root cause. No future public API error contract is defined here.

## FriendshipRepository Contracts

`FriendshipRepository` extends `JpaRepository<Friendship, UUID>`, `FriendshipCommands`, and `FriendshipQueries`.

- `findById` and `flush` are inherited.
- `persist` inserts a newly constructed friendship with its assigned UUID.
- `findActiveByPair` accepts a canonical `UserPair` and returns only the lifecycle row whose `endedAt` is null.
- `existsActiveByPair` performs a scalar existence query and does not load a managed friendship.
- `existsCreatedAtOrAfter` performs a bounded scalar existence query for the canonical pair and an inclusive creation threshold. It includes both active and ended lifecycle rows and does not load a managed friendship.
- `findActiveForUser` matches either canonical pair position, excludes historical rows, and uses fixed `createdAt DESC, id ASC` ordering with the same `Slice` pagination contract as friend-request lists.
- `findActiveFriendUserIdsWithProfile` is the internal own-list primitive. It uses Criteria API to project the other participant UUID from either canonical position, restricts rows to active friendships, joins the corresponding `UserProfile` before pagination, and preserves `createdAt DESC, friendship id ASC` ordering. It loads no managed `Friendship`, performs no Java-side member filtering, and uses the shared `pageSize + 1` `Slice` contract without a count query.
- `findVisibleActiveFriendUserIds` is the authorized third-party primitive. It applies profile existence and either-direction viewer-member block filtering in PostgreSQL before pagination, while retaining the viewer's own active member row. It returns the same scalar UUID projection and deterministic `Slice` ordering without a count query.
- `countVisibleActiveFriendUserIds` applies the same profile and viewer-member visibility predicate in a scalar count query. It is called only after service-layer count authorization.
- `countActiveForUser` counts active friendships across both canonical pair positions. It does not apply future privacy or authorization filtering.

General historical friendship retrieval remains deferred. The narrow `existsCreatedAtOrAfter` contract exists only to determine whether a friendship lifecycle supersedes a directional decline cooldown. An ended lifecycle and a new active lifecycle may coexist for the same pair; active queries select only the current row.

## UserBlockRepository Contracts

`UserBlockRepository` extends `JpaRepository<UserBlock, UserBlockId>`, `UserBlockCommands`, and `UserBlockQueries`.

- `findById`, `existsById`, `delete`, and `flush` are inherited. The embedded `UserBlockId` preserves the exact `blockerId -> blockedId` direction.
- `persist` inserts a newly constructed directional block with its assigned composite identity.
- `existsEitherDirection` uses a scalar, single-row existence query for `(A -> B) OR (B -> A)`. It is symmetric, returns false for a self-pair, and does not load managed blocks or acquire a lock.
- `findBlockedUserIds` projects only outgoing `blockedId` values for one blocker. It excludes incoming and unrelated rows and uses fixed `createdAt DESC, blockedId ASC` ordering with the shared `Slice` pagination contract.
- Directional removal loads the exact embedded identity and calls inherited `delete` in the caller-owned transaction. Removing `A -> B` does not remove `B -> A`.

Bulk or bilateral deletion is intentionally absent. Step 06.D implements exact-direction idempotent Unblock; repositories still do not decide actor authorization or application-level validation.

## Query and Index Alignment

Profile queries are semantically aligned with `pk_user_profiles` and `uq_user_profiles_username`. Friend-request queries are semantically aligned with the primary key, pending-pair uniqueness, pending incoming/outgoing, and directional decline indexes. Friendship queries are semantically aligned with the active-pair partial unique index, pair-history index, and active-user indexes. Exact and outgoing block queries align with the leading blocker columns of `pk_user_blocks`; reverse-direction lookup has `idx_user_blocks_blocked_id`. No dedicated index currently matches the complete blocked-list ordering. Actual PostgreSQL planner usage and latency have not been measured, and no `EXPLAIN` execution-plan claim is made. Derived Spring Data methods are sufficient for the current profile queries; friend-request, friendship, and user-block queries use Criteria API for scalar projections or existence checks, grouped predicates, filtering, fixed ordering, and pagination.

## Verification

The repository integration tests use PostgreSQL 17 Testcontainers, Flyway V1-V4, Hibernate schema validation, caller-owned transactions, and independent JDBC verification. They cover explicit assigned-ID and composite-ID persistence, database uniqueness enforcement, canonical UUID pair ordering, active-versus-historical lifecycle selection, directional and bilateral block behavior, deterministic ordering, `Slice` boundaries, defensive pagination, scalar projection, existence and count queries, dirty checking, exact deletion, and explicit flush ordering.

Step 04 repository test breakdown:

- `UserProfileRepositoryIntegrationTest`: 13 tests.
- `FriendRequestRepositoryIntegrationTest`: 18 tests.
- `FriendshipRepositoryIntegrationTest`: 17 tests.
- `UserBlockRepositoryIntegrationTest`: 15 tests.
- Total Step 04 repository integration coverage: 63 tests.

Step 05.D adds six scalar friendship-history query tests to `FriendshipRepositoryIntegrationTest`, bringing current repository integration coverage to 69 tests. These six tests passed in targeted Step 05 verification with zero failures, errors, or skipped tests.

Step 06.E adds six repository tests for `findActiveFriendUserIdsWithProfile`, bringing `FriendshipRepositoryIntegrationTest` to 29 tests. Coverage verifies both canonical positions, other-participant scalar projection, active/history/unrelated selection, database-side missing-profile filtering before page boundaries, independent timestamp and UUID ordering, exact and empty slices, defensive pagination, and absence of managed `Friendship` loading. The complete Step 06.E targeted set passed 45 tests: 29 repository integration, 8 query-service unit, and 8 PostgreSQL query-service integration tests, with zero failures, errors, or skipped tests.

Query-service integration measurements observed five prepared statements for a non-empty own-friend page and four for a non-empty own-blocked-user page. Each count remained constant between page sizes 1 and 6 because users and profiles are enriched in batch. PostgreSQL reported `repeatable read` and `transaction_read_only = on` during both selection queries when the service methods created their entry transactions. These measurements do not establish production performance or planner behavior.

Step 06.F adds four privacy repository tests, bringing `FriendshipRepositoryIntegrationTest` to 33 tests. The new coverage verifies both canonical positions, active/history/unrelated selection, profile and bilateral-block filtering before pagination, viewer self-membership, deterministic slice boundaries, list/count predicate consistency, actual zero, and defensive pagination. A `PUBLIC` third-party list measured eight prepared statements at both page sizes 1 and 6, confirming bounded batch enrichment and no implicit list count query.

The complete Step 06.F targeted set passed 117 tests: 33 friendship repository, 13 profile repository, 14 query-service unit, 8 existing query integration, 8 privacy integration, 17 facade unit, and 24 transaction-worker unit tests. PostgreSQL observed read-only `REPEATABLE_READ` for privacy queries and `READ_COMMITTED` for visibility updates. Incompatible caller transactions were rejected, and committed visibility/no-op timestamp behavior was independently verified.

Step 06.G adds deterministic concurrency coverage that pauses the query service after the concrete production `FriendshipQueriesImpl` Criteria selection and before batch enrichment. A transaction-scoped `EntityManager` proxy delegates to the real database-side visibility query; no test-only SQL substitutes for production selection. Concurrent profile and owner-visibility updates verify one `REPEATABLE_READ` snapshot across authorization, selection, and enrichment. Cross-service mutation tests additionally verify post-lock state re-reads and canonical advisory-lock serialization.

Final Step 06 Maven Wrapper `clean verify` passed 1,213 tests across 86 Surefire XML reports with zero failures, errors, or skipped tests. It produced `backend-0.0.1-SNAPSHOT.jar` at 67,690,745 bytes (64.555 MiB), SHA-256 `784b8b635f5dc10a27e868d493ff3365d39d26dd2f062767bf2b48ab297d6a40`. Remote CI remained pending at commit time.

Step 04 finalization completed a Maven Wrapper `clean verify` against disposable PostgreSQL Testcontainers: 960 tests passed across 70 Surefire XML reports, with zero failures, errors, or skipped tests. The build produced the Spring Boot executable `backend-0.0.1-SNAPSHOT.jar` at 67,654,041 bytes (64.520 MiB), SHA-256 `a48adc5ffae5dc0398b47d045109891585cf3136b582d79fd06dd22e3dfc28b1`. This remains historical evidence for the committed Step 04 baseline; Step 05 was subsequently verified separately.

## Subsequent Layer Status and Deferred Scope

Step 05 completed the advisory-lock infrastructure and the Send, Accept, Decline, and Cancel workflows without changing the approved repository architecture. Its final local regression passed 1,095 tests across 78 Surefire XML reports with zero failures, errors, or skipped tests, and both remote CI jobs succeeded for the committed Step 05 revision. This preserves the earlier Step 04 verification evidence rather than replacing it.

Steps 06.C-D use the mutation repository contracts. Step 06.E adds owner-facing lists. Step 06.F adds database-filtered third-party list/count queries and the pessimistic profile lookup used by visibility updates. Step 06.G verifies synchronized snapshot reads and cross-service mutation races against PostgreSQL. Query methods enforce a local transaction compatibility check so `REQUIRED` cannot silently join weaker or writable caller transactions.

General historical friendship retrieval, controllers, API DTOs, authenticated-principal integration, and public pagination contracts remain deferred. The deterministic concurrency suite covers selected pairwise interleavings, not every multi-pair workload or deadlock topology. An older authorized snapshot may finish after a new privacy restriction commits, while new transactions observe the restriction. PostgreSQL planner behavior and production latency have not been measured. The blocked-user list has no dedicated index matching its complete filter and ordering.
