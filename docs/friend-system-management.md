# PING Friend Management

## Scope

This document records the approved M2.6 friend-management decisions and the Step 06.C-G mutation, owner-list, privacy, count, visibility, and concurrency implementations. Public APIs, notifications, group behavior, and Direct Ping consequences remain deferred.

## Approved Decisions

- **FM-01:** Use a `FriendManagementService` facade, a transactional worker, and a separate future query service.
- **FM-02:** Unfriend, Block, and Unblock return `void`.
- **FM-03:** Unfriend is idempotent when the current pair has no active friendship.
- **FM-04:** Repeated exact-direction Block is idempotent and preserves the existing block timestamp and history.
- **FM-05:** Unblock succeeds idempotently when the actor's outgoing block does not exist.
- **FM-06:** Every mutation actor must exist. Block also requires an existing target. Unfriend and Unblock perform no separate target-eligibility check. Verified email and a completed profile are not required for these mutations.
- **FM-07:** Friend-management business failures use `FriendManagementException` and `FriendManagementFailureReason`.
- **FM-08:** Mutations use the shared canonical relationship advisory lock, `READ_COMMITTED` transactions, post-lock state reads, and the application `Clock` where a timestamp is required.
- **FM-09:** Block atomically ends an active friendship, closes a pending request, and persists the directional block.
- **FM-10:** Read services use internal minimal-user projections, `Slice` pagination, and fixed deterministic ordering.
- **FM-11:** Friend-list reads apply the approved visibility matrix, bilateral block override, and database-side viewer-relative member filtering. Friend-list viewers must be verified and onboarded. Own blocked-list access requires only an existing actor.
- **FM-12:** Owners receive the raw active-friend count. Active friends receive a privacy-filtered count. Non-friends and blocked viewers receive no direct count. List pagination exposes no total-count metadata.
- **FM-13:** Friends without profiles are excluded before pagination. Blocked users without profiles remain visible through minimal fallback information.
- **FM-14:** Filtering occurs in the database, profile/user enrichment is batched, multi-query reads use read-only `REPEATABLE_READ` where consistency requires it, reads acquire no advisory locks, and no speculative index migration is approved.

Steps 06.C-D implement the exception infrastructure and relationship mutations. Step 06.E implements owner-facing lists, Step 06.F completes the approved third-party visibility, bilateral filtering, count, and profile-visibility contracts in FM-10 through FM-14, and Step 06.G verifies their cross-service concurrency behavior. Public transport contracts remain separate future work.

## Failure Contract

`FriendManagementFailureReason` defines `SELF_TARGET`, `ACTOR_NOT_ELIGIBLE`, `TARGET_UNAVAILABLE`, and `FRIEND_LIST_NOT_ACCESSIBLE`. The exception preserves its reason and can preserve an underlying cause. Unfriend and Unblock use `SELF_TARGET` and `ACTOR_NOT_ELIGIBLE`; Block also uses `TARGET_UNAVAILABLE`. Privacy-sensitive owner absence, owner unavailability, list visibility denial, and either viewer-owner block direction all use `FRIEND_LIST_NOT_ACCESSIBLE` without disclosing the reason. Relationship lock timeout continues to use the separate `RelationshipLockContentionException`. No HTTP mapping is implemented.

## Unfriend Contract

`FriendManagementService.unfriend(actorId, otherUserId)` is a `Propagation.NEVER` facade. It validates required identifiers, rejects self-targeting, and delegates without reading relationship state. Actor identity is a trusted internal input until authenticated-principal integration is implemented.

`FriendManagementTransactionService.unfriend` owns one `REQUIRED`, `READ_COMMITTED` transaction:

1. Validate required identifiers and reject self-targeting.
2. Build the canonical `UserPair`.
3. Acquire the shared transaction-level relationship advisory lock.
4. Verify that the actor exists.
5. Load the active friendship after locking.
6. Return successfully when no active lifecycle exists, without reading the clock or flushing.
7. Read the application clock and truncate it to PostgreSQL microseconds.
8. End the managed friendship with the actor, `UNFRIENDED`, and that timestamp.
9. Flush the dirty-checked update and commit.

Either canonical participant may end the friendship. No target lookup, verified-email check, profile check, block query, request mutation, save, merge, delete, replacement row, retry, or alternate lock is involved.

Idempotency applies to the current relationship state. A repeated call after one lifecycle has ended is a no-op, but a later accepted request creates a new active lifecycle that can itself be ended. Unfriend preserves the original friendship UUID, canonical participants, creation timestamp, request history, and directional decline history. A future friendship requires a new request and explicit acceptance. Direct Ping access implications remain deferred to the relevant module, and group membership is unchanged.

## Block Contract

`FriendManagementService.block(actorId, targetId)` is a `Propagation.NEVER` facade. The transactional worker uses one `REQUIRED`, `READ_COMMITTED` transaction:

1. Validate required identifiers, reject self-targeting, and acquire the canonical pair advisory lock.
2. Require the actor and target accounts to exist, without requiring verified email or profiles.
3. Check only the exact outgoing `UserBlockId(actorId, targetId)`.
4. Return without reading the clock or flushing when that exact block already exists.
5. Load the active friendship and unordered pending request after locking.
6. Read and microsecond-truncate the application clock once.
7. End an active friendship with `BLOCKED` and mark a pending request `BLOCKED` using the same timestamp.
8. Persist the new directional block, flush all managed changes, and commit atomically.

Block ownership is directional, while its restrictions are bilateral. A reverse block neither prevents creation of the actor's outgoing block nor gets modified by that creation. Repeated exact-direction Block preserves the original block timestamp and historical rows. Terminal requests, earlier declines, and their cooldown timestamps are unchanged. An unexpected duplicate-key or persistence failure propagates and rolls back the transaction; there is no repair, conflict translation, or retry.

## Unblock Contract

`FriendManagementService.unblock(actorId, targetId)` is a `Propagation.NEVER` facade. The transactional worker acquires the canonical pair lock, requires only that the actor account exists, and loads the exact managed `UserBlockId(actorId, targetId)`. A missing row is an idempotent success. An existing row is deleted and explicitly flushed in the same `REQUIRED`, `READ_COMMITTED` transaction.

Unblock performs no target lookup or clock read. It never deletes the reverse block, clears the persistence context, restores an ended friendship or blocked request, or changes decline history. Removing both directional blocks only removes the block restriction; every other Send eligibility rule continues to apply.

## Atomicity and History

Block's friendship termination, pending-request resolution, and block insertion form one atomic transaction. Unblock deletion is likewise transactional. Friendship and request rows remain as immutable lifecycle history rather than being deleted or reopened. Group membership is unchanged, and Direct Ping implications remain deferred.

## Own-list Query Contracts

`FriendManagementQueryService.getOwnFriends` requires an existing, verified actor with a profile. It selects active friend UUIDs whose accounts have profiles before applying offset and limit, then batch-loads `User` and `UserProfile` rows and reconstructs the repository order. A selected friend missing an account or profile during enrichment is treated as an invariant failure rather than silently removed. `FriendSummary` contains only `userId`, `username`, `displayName`, and `avatarObjectKey`.

`FriendManagementQueryService.getOwnBlockedUsers` requires only an existing actor account. It selects the actor's outgoing blocks, batch-loads required accounts and optional profiles, and preserves entries for blocked accounts without profiles. Such entries retain `userId` and `displayName` while `username` and `avatarObjectKey` are null. Incoming-only blocks are excluded, and mutual blocks produce one entry for the actor's outgoing direction. `BlockedUserSummary` exposes the same four minimal fields and no authentication data or managed entities.

Both workflows reject unpaged, sorted, or invalid `Pageable` inputs before actor queries. They preserve fixed repository ordering and `Slice` `hasNext` metadata, run no total-count query, short-circuit enrichment for empty pages, and acquire no relationship advisory lock. Friend ordering is friendship `createdAt DESC, id ASC`; blocked-user ordering is block `createdAt DESC, blockedId ASC`.

Each public query method declares a read-only `REPEATABLE_READ` transaction with default `REQUIRED` propagation. A local entry check rejects an active transaction unless Spring reports both read-only mode and `REPEATABLE_READ`, preventing silent joins to weaker or writable caller transactions. Direct entry from a non-transactional caller creates the intended transaction. PostgreSQL integration coverage observed `transaction_isolation = repeatable read` and `transaction_read_only = on`; compatible caller-owned transactions succeed while `READ_COMMITTED` callers fail before repository access. No global transaction-manager change or `REQUIRES_NEW` workaround is used.

Hibernate prepared-statement statistics measured five statements for non-empty own-friend pages and four for non-empty own-blocked-user pages. The counts were unchanged between page sizes 1 and 6, confirming batch enrichment rather than per-member queries. These are test-environment statement counts, not production latency or PostgreSQL planner claims.

## Third-party List and Count Contracts

`getFriendList(viewerId, ownerId, pageable)` requires a verified, onboarded viewer and an available verified, onboarded owner. Owners bypass their own visibility setting. For third parties, `PRIVATE` denies access, `FRIENDS_ONLY` requires an active viewer-owner friendship, and `PUBLIC` permits any eligible viewer. Either viewer-owner block direction denies access before member selection. Every inaccessible third-party case returns `FRIEND_LIST_NOT_ACCESSIBLE`.

The repository applies member privacy before offset and limit. It requires a member profile, excludes a member when either viewer-member block direction exists, and preserves the viewer's own member row when the viewer is an active friend of the owner. The list retains friendship `createdAt DESC, id ASC` ordering and `pageSize + 1` `Slice` behavior. The same profile and bilateral-block predicate is used by the filtered count query.

The synchronized snapshot tests invoke the concrete production `FriendshipQueriesImpl` selection through a transaction-scoped `EntityManager` proxy before pausing the query service at the enrichment boundary. They therefore exercise the real Criteria query and database-side filtering rather than a test-only SQL reconstruction.

`getFriendCount` requires an eligible viewer. The owner receives the raw active friendship count, including friends without profiles. An eligible active friend receives the filtered visible-member count regardless of the owner's `PRIVATE`, `FRIENDS_ONLY`, or `PUBLIC` setting. Strangers, either blocked viewer-owner direction, and unavailable third-party owners receive `OptionalLong.empty()`; an allowed filtered count may return `OptionalLong.of(0)`. Counts are never added to list metadata.

Non-empty third-party `PUBLIC` list reads measured eight prepared statements for both page sizes 1 and 6, including authorization, selection, and two batch-enrichment queries. Ordinary list reads execute no count query. These measurements describe the Testcontainers verification environment, not production latency.

## Visibility Update Contract

`FriendManagementService.updateFriendListVisibility` is a `Propagation.NEVER` facade. Its worker requires a verified account, locks the actor's `UserProfile` with `PESSIMISTIC_WRITE`, returns without reading the clock or flushing when the value is unchanged, and otherwise reads and microsecond-truncates the application clock after the lock. It applies the existing domain transition, uses managed dirty checking, explicitly flushes, and commits in one `READ_COMMITTED` transaction. It acquires no relationship advisory lock. PostgreSQL integration coverage independently verifies the committed visibility and unchanged `updatedAt` on no-op calls. Future profile writers that can modify the same row must follow this profile-row locking protocol or provide equivalent lost-update protection.

## Concurrency Hardening

Step 06.G coordinates independent service transactions around the production canonical advisory lock and records both backend PIDs. `pg_blocking_pids` must report the holder PID for every advisory-lock waiter before the holder is released. The verified serialized outcomes are:

- Block before Send leaves the directional block and makes Send fail as unavailable; Send before Block creates a request that the waiting Block observes and resolves as `BLOCKED`.
- Block before Accept resolves the pending request as `BLOCKED` and makes Accept fail as no longer pending; Accept before Block preserves the accepted request and leaves one historical friendship ended as `BLOCKED` by the blocker.
- Block before Decline or Cancel wins the terminal transition; Decline or Cancel before Block retains that terminal state while Block still creates its direction.
- Unfriend before Send ends the active lifecycle and permits a new pending request; Send while the friendship is still active fails as already friends, after which the waiting Unfriend ends the lifecycle.
- Unblock before Block permits a newly timestamped directional block; an idempotent exact-direction Block before Unblock leaves Unblock free to remove that row.
- Same-direction Blocks both complete with one row and the first timestamp. Reverse-direction Blocks both complete with two independent rows and their respective timestamps.

The waiter re-reads committed relationship state after acquiring the shared lock. A controllable thread-safe application clock is advanced only after the waiter has acquired the lock; successful waiting Block and Send mutations persist that post-lock time. JDBC verification covers exact directional blocks, request immutable fields and terminal timestamps, active and historical friendship counts, termination reason, actor and time, and the absence of automatic lifecycle restoration. A forced advisory-lock timeout during Unblock leaves both directional rows and timestamps unchanged.

Two deterministic read interleavings pause an authorized third-party reader after database selection and before batch enrichment. A concurrent profile update is invisible to the running read but visible to the next read. A concurrent `PUBLIC` to `PRIVATE` visibility commit likewise does not revoke the already-running authorized snapshot, while a new transaction is denied. Authorization, selection, and enrichment therefore use one `REPEATABLE_READ` snapshot; visibility changes affect new snapshots after commit and are not retroactively injected into an existing snapshot.

Profile-lock coverage holds the same profile row in an independent `READ_COMMITTED` transaction and requires `pg_blocking_pids` evidence before release. The real visibility service waiter then reads the holder's committed value. A waiter that becomes a no-op preserves the committed `updatedAt`; a waiter that still changes visibility uses the application time set after blocking. Updating an unrelated profile completes while the first row remains locked. No relationship advisory lock is introduced for visibility updates.

## Verification

Targeted Step 06.C verification passed 23 tests with zero failures, errors, or skipped tests, and Maven reported `BUILD SUCCESS`:

- `FriendManagementServiceTest`: 6 tests.
- `FriendManagementTransactionServiceTest`: 8 tests.
- `FriendManagementUnfriendIntegrationTest`: 9 tests.

The integration suite ran Flyway V1-V4 with Hibernate schema validation against a disposable PostgreSQL 17 Testcontainer. Real Send and Accept calls established a friendship before Unfriend. Database assertions cover both participant directions, lifecycle history, idempotent repetition, missing-target and missing-actor behavior, unverified and non-onboarded actors, unchanged request and decline history, and a new explicitly accepted friendship lifecycle after Unfriend.

Rollback coverage flushed the managed friendship update, observed `ended_at`, `ended_by`, and `UNFRIENDED` from PostgreSQL inside the transaction, then raised a controlled persistence failure. Independent post-rollback JDBC verification observed the original active row with all end metadata null.

Targeted Step 06.D verification passed 59 tests with zero failures, errors, or skipped tests, and Maven reported `BUILD SUCCESS`:

- `FriendManagementServiceTest`: 15 tests.
- `FriendManagementTransactionServiceTest`: 21 tests.
- `FriendManagementUnfriendIntegrationTest`: 10 tests.
- `FriendManagementBlockIntegrationTest`: 13 tests.

The Block integration coverage verifies stranger, friend, pending-request, terminal-history, mutual-direction, account-existence, idempotency, Send restriction, Unblock, re-send, and directional cooldown behavior against disposable PostgreSQL 17 databases. Active-friendship and pending-request rollback fixtures are separate. Each fixture flushes and observes the expected `BLOCKED` database mutations before a controlled failure, then independently verifies restoration of the original row and absence of a partial outgoing block. Unblock rollback coverage observes the exact DELETE before failure and verifies that the outgoing, reverse-direction, and unrelated rows retain their original timestamps after rollback.

Targeted Step 06.E verification passed 45 tests with zero failures, errors, or skipped tests, and Maven reported `BUILD SUCCESS`:

- `FriendshipRepositoryIntegrationTest`: 29 tests.
- `FriendManagementQueryServiceTest`: 8 tests.
- `FriendManagementQueryIntegrationTest`: 8 tests.

The query integration suite used disposable PostgreSQL 17 Testcontainers with Flyway V1-V4 and Hibernate schema validation. It verifies real Send/Accept/Unfriend/Block/Unblock effects, owner eligibility differences, canonical participant positions, pre-pagination profile filtering, minimal projections, missing-profile blocked accounts, directional blocks, deterministic slices, actual transaction isolation/read-only state, and bounded statement counts.

Targeted Step 06.F verification passed 117 tests with zero failures, errors, or skipped tests:

- `FriendshipRepositoryIntegrationTest`: 33 tests.
- `UserProfileRepositoryIntegrationTest`: 13 tests.
- `FriendManagementQueryServiceTest`: 14 tests.
- `FriendManagementQueryIntegrationTest`: 8 tests.
- `FriendManagementPrivacyIntegrationTest`: 8 tests.
- `FriendManagementServiceTest`: 17 tests.
- `FriendManagementTransactionServiceTest`: 24 tests.

The privacy integration coverage verifies the complete visibility matrix, owner bypass, bilateral viewer-owner and viewer-member blocks, filtering before pagination, viewer self-membership, raw and filtered counts, hidden versus actual-zero semantics, committed visibility changes, no-op timestamp preservation, fail-fast transaction compatibility, actual PostgreSQL read/write transaction settings, and bounded third-party list statement counts.

Targeted Step 06.G verification passed 35 tests with zero failures, errors, or skipped tests, and Maven reported `BUILD SUCCESS`:

- `FriendManagementConcurrencyIntegrationTest`: 13 tests.
- `FriendManagementBlockIntegrationTest`: 14 tests.
- `FriendManagementPrivacyIntegrationTest`: 8 tests.

The new PostgreSQL 17 Testcontainers coverage verifies advisory-lock blocking by backend PID, all listed cross-service outcomes, post-lock state and clock reads, snapshot-consistent enrichment and authorization, profile-row serialization, unrelated-row independence, and lock-timeout rollback invariants. Existing Block rollback coverage now compares every friendship field, repeated exact-direction Block preserves all termination metadata, and the paginated visible-list fixture explicitly reconciles its distinct member set with the filtered count.

Final Step 06 verification completed Maven Wrapper `clean verify` against disposable PostgreSQL 17 Testcontainers. All 1,213 tests passed across 86 Surefire XML reports, with zero failures, errors, or skipped tests. The build produced the Spring Boot executable `backend-0.0.1-SNAPSHOT.jar` at 67,690,745 bytes (64.555 MiB), SHA-256 `784b8b635f5dc10a27e868d493ff3365d39d26dd2f062767bf2b48ab297d6a40`. Remote CI remained pending at commit time.

## Remaining Limitations

- Public controllers, DTOs, authenticated-principal derivation, and HTTP pagination/error mappings are not implemented.
- Notifications, groups, and Direct Ping behavior are outside this step.
- The unauthorized-request timing and relationship-lock-contention side-channel concern remains deferred to the Step 09 security review.
- Relationship advisory locks protect only cooperating application paths; direct or future writers that omit the protocol can violate service assumptions.
- The two-key advisory-lock mapping has a theoretical hash-collision risk even though fixed vectors and runtime serialization coverage pass.
- The deterministic suite proves selected pairwise interleavings, not every possible multi-pair workload, deadlock topology, or production latency characteristic.
- A read authorized in an older `REPEATABLE_READ` snapshot may finish with that snapshot's visibility after a concurrent restriction commits; the restriction applies to new transactions.
- PostgreSQL planner behavior and production performance have not been measured.
- Remote CI for the final Step 06 commit must be verified separately.
