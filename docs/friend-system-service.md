# PING Friend System Service Layer

## Scope

Steps 05.A through 05.G are complete. This document records the approved M2.6 friend-service contracts, the relationship advisory-lock infrastructure, the Send, Accept, Decline, and Cancel workflows, and their deterministic concurrency hardening. Subsequent Steps 06.C-G implemented and verified Block, Unblock, Unfriend, friend-management queries, privacy, and concurrency without changing the Step 05 contracts recorded here.

## Approved Service Decisions

- **SR-01:** Public service orchestration uses a `NEVER` facade and a `REQUIRED`, `READ_COMMITTED` transactional worker.
- **SR-02:** Send returns the request UUID; accept returns the friendship UUID; decline and cancel return `void`.
- **SR-03:** Every relationship mutation uses the approved PostgreSQL transaction-level advisory-lock protocol.
- **SR-04:** Advisory-lock acquisition has a three-second timeout, rolls back on timeout, and performs no automatic retry.
- **SR-05:** Relationship workflows use `UUID.randomUUID()`, an injected `Clock`, and timestamps truncated to microseconds after locking.
- **SR-06:** Friendship creation supersedes an earlier directional decline cooldown, including when the timestamps are equal.
- **SR-07:** Block and unblock preserve the original decline-cooldown timeline.
- **SR-08:** Repeated terminal operations are strict failures rather than idempotent successes.
- **SR-09:** Duplicate and crossed sends fail with `PENDING_REQUEST_EXISTS`; they neither auto-accept nor return an existing request ID.
- **SR-10:** `REQUEST_NOT_ACCESSIBLE` and `TARGET_UNAVAILABLE` are non-leaking failures. Actor authorization precedes terminal-state disclosure.
- **SR-11:** Send and accept require both users to be eligible. Decline and cancel require a valid actor in the correct role but do not require both users to remain eligible.
- **SR-12:** Friend-request business failures use `FriendRequestException` with a failure-reason enum. Relationship lock contention uses a separate reusable exception.

Step 05.C implements SR-03 and the lock-specific part of SR-04 and SR-12. Steps 05.D through 05.F implement the send-, accept-, decline-, and cancel-specific parts of SR-01, SR-02, and SR-05 through SR-12. Step 05.G hardens concurrency and fresh-state evidence for all four workflows. The remaining relationship workflows are still deferred.

## Lock-Key Protocol

`RelationshipLockKeyGenerator` is a deterministic, thread-safe pure component. It accepts a canonical `UserPair`, serializes the UTF-8 namespace `ping:relationship:v1`, one zero byte, the low UUID's 16 RFC network-order bytes, and the high UUID's 16 RFC network-order bytes. SHA-256 is calculated over exactly 53 bytes. The first eight digest bytes are interpreted as a signed, big-endian Java `long` and passed to PostgreSQL as `bigint`.

Approved known-answer vectors:

| Canonical pair | SHA-256 | Signed key |
| --- | --- | ---: |
| `00000000-0000-0000-0000-000000000001`, `00000000-0000-0000-0000-000000000002` | `4b79952842305a81fd86ab43337cc41d0b6af0379abaeae4dfb0b737c7f8260f` | `5438542025168280193` |
| `00000000-0000-0000-0000-000000000001`, `00000000-0000-0000-0000-000000000006` | `9ca4e11ca9e70046d84ef57da7a9a3d5fc890c90ed676aba71d090f125ff088c` | `-7159349994386423738` |
| `7fffffff-ffff-ffff-ffff-ffffffffffff`, `80000000-0000-0000-0000-000000000000` | `4124be6a70c9235dab36651c06ab45793b08d78bd937df9df7ee5d61abdc77a1` | `4694086075994940253` |

Hash truncation permits a theoretical collision. A collision can unnecessarily serialize unrelated pairs, but it does not merge their data.

## Advisory-Lock Component

`RelationshipAdvisoryLock.acquire(UserPair)` requires an active caller-owned transaction through `Propagation.MANDATORY`. `PostgresRelationshipAdvisoryLock` unwraps the transaction-bound Hibernate `Session` and executes JDBC work on the same physical connection used by JPA repositories. It does not create a transaction or connection, use `REQUIRES_NEW`, acquire a session-level lock, or manually unlock.

Acquisition executes `SELECT pg_advisory_xact_lock(?)` with the generated signed `bigint` key. PostgreSQL releases the lock automatically when the caller transaction commits or rolls back.

The component reads the transaction's current `lock_timeout`, sets it transaction-locally to three seconds, acquires the lock, and restores the previous value transaction-locally after successful acquisition. If acquisition times out, PostgreSQL aborts the transaction; the component performs no recovery SQL in that aborted transaction. Rollback removes the local setting and releases acquired transaction-level locks, so no setting or lock leaks into a pooled connection.

Only SQLSTATE `55P03` raised by the advisory-lock acquisition statement is translated to `RelationshipLockContentionException`, preserving the `SQLException` cause. Setting-management failures and unrelated database failures propagate without contention classification. There is no automatic retry or public HTTP mapping.

## Send Friend Request

`FriendRequestService.send(actorId, targetId)` is the non-transactional facade and uses `Propagation.NEVER`. It rejects null and self-directed input before delegating to the transactional worker. The actor ID is a trusted service input; a future controller must derive it from the authenticated principal rather than client-supplied identity data.

`FriendRequestTransactionService.send` owns a `REQUIRED`, `READ_COMMITTED` transaction. After rejecting null and `SELF_REQUEST`, it checks actor eligibility (`existsByIdAndEmailVerifiedAtIsNotNull` and `userProfileRepository.existsById`) without loading `User` into Hibernate's L1 cache before acquiring the relationship advisory lock. It then canonicalizes the pair and acquires the relationship advisory lock before reading mutable relationship state. Under the lock it revalidates actor eligibility freshly (`findById` and `existsById`), then validates target user eligibility, bilateral blocks, an active friendship, and an existing pending request in either direction. It then reads the application `Clock`, truncates the timestamp to PostgreSQL microsecond precision, evaluates the exact-direction decline cooldown, and creates, persists, and flushes the request.

The 24-hour cooldown applies only to the same requester-to-recipient direction. A cancellation does not start a cooldown. A friendship lifecycle created at or after the decline timestamp supersedes the decline, including equal timestamps; ended friendship rows count for this historical check. Expired cooldowns do not require a friendship-history query.

Business failures use `FriendRequestException` with a stable `FriendRequestFailureReason`. The facade translates only a PostgreSQL unique violation with SQLSTATE `23505` and constraint `uq_friend_requests_pending_pair` to `PENDING_REQUEST_EXISTS`, preserving the database cause. This translation occurs outside the failed worker transaction. Other integrity failures propagate unchanged.

## Accept Friend Request

`FriendRequestService.accept(actorId, requestId)` uses `Propagation.NEVER`, validates required identifiers, delegates without reading relationship state, and returns the newly created friendship UUID. The actor ID remains a trusted service input pending authenticated-principal integration.

`FriendRequestTransactionService.accept` owns one `REQUIRED`, `READ_COMMITTED` transaction. It first reads the scalar requester and recipient IDs for the request, verifies pre-lock that the actor is the recipient (`REQUEST_NOT_ACCESSIBLE` otherwise, without locking), builds the canonical pair, and acquires the pair advisory lock. Only after locking does it load the managed request and verify that its participants still match the scalar projection and that the actor is still the recipient. A missing request, wrong role, or participant mismatch fails as `REQUEST_NOT_ACCESSIBLE` without mutation.

The fresh post-lock entity is evaluated in this order: recipient authorization, pending state, recipient eligibility, requester eligibility, bilateral block, and active friendship. Authorization precedes terminal-state disclosure, so a requester or unrelated actor receives `REQUEST_NOT_ACCESSIBLE`; only the authorized recipient can receive `REQUEST_NOT_PENDING`. Actor ineligibility produces `ACTOR_NOT_ELIGIBLE`; unavailable requester or a block produces `TARGET_UNAVAILABLE`; an active friendship produces `ALREADY_FRIENDS`.

After validation, the worker reads and microsecond-truncates the application clock once. Managed-entity dirty checking transitions the request to `ACCEPTED`, and a new canonical friendship with a random UUID is explicitly persisted using the same timestamp. One flush writes both changes in the same transaction. Acceptance does not evaluate decline cooldown, reopen an ended lifecycle, or modify friendship history.

The facade translates only SQLSTATE `23505` for `uq_friendships_active_pair` to `ALREADY_FRIENDS` after the worker transaction has rolled back, preserving the database cause. Other persistence failures propagate unchanged. PostgreSQL integration coverage forces the request update to flush before an active-pair conflict, then independently verifies that rollback restores the request to `PENDING` and leaves no friendship from the failed transaction.

## Decline and Cancel Friend Request

`FriendRequestService.decline(actorId, requestId)` and `cancel(actorId, requestId)` use `Propagation.NEVER`, validate required identifiers, delegate without reading relationship state, and return `void`. They add no persistence-conflict translation and propagate business, lock, and unexpected persistence failures unchanged.

Accept, decline, and cancel share a private lookup-and-lock path inside the transactional worker. It reads only the scalar participants before locking, verifies the operation-specific actor role before acquiring the relationship advisory lock (accept and decline require the recipient; cancel requires the requester; unauthorized or missing requests fail with `REQUEST_NOT_ACCESSIBLE` without locking), builds the canonical pair, acquires the relationship advisory lock, and then fresh-loads the managed request. Post-lock it revalidates participant identity and actor role (`REQUEST_NOT_ACCESSIBLE` on mismatch) before checking `isPending()` (`REQUEST_NOT_PENDING` for terminal states). An unauthorized actor cannot learn whether the request is terminal or wait on another relationship's lock; an authorized actor receives `REQUEST_NOT_PENDING` for any terminal status.

Decline and cancel each run in one `REQUIRED`, `READ_COMMITTED` transaction. After authorization and pending validation, they require only that the actor still exists. They do not require verified email, a user profile, or continued eligibility of the other participant, and they do not query blocks, friendships, profiles, or cooldown history. Authenticated-principal enforcement was deferred during Step 05 service implementation and subsequently added at the REST boundary via `AuthenticatedActorResolver` in Steps 08.C–08.I.

The application clock is read once after validation and truncated to microseconds. Managed-entity dirty checking changes the existing request to `DECLINED` or `CANCELLED`, preserves its identity, participants, and creation timestamp, and sets `resolvedAt` before an explicit repository flush. Repeated or cross-terminal operations are strict failures and do not modify the original resolution timestamp.

A decline's `resolvedAt` starts the existing directional 24-hour send cooldown. Reverse-direction send remains independent, and the original direction becomes eligible at the exact 24-hour boundary. Cancellation creates no cooldown, permits immediate resend when no other restriction exists, and does not erase or reset earlier decline history. PostgreSQL integration coverage flushes a real terminal update, observes it in the transaction, injects a controlled runtime failure, and independently verifies rollback to `PENDING` with null `resolvedAt`.

## Incoming and Outgoing Request Queries

`FriendRequestQueries` preserves `findIncomingPending` and `findOutgoingPending` unchanged and adds privacy-safe scalar `Slice<PendingFriendRequestCandidate>` queries (`findVisibleIncomingPending` and `findVisibleOutgoingPending`). Both filter in Criteria API before pagination for `PENDING` status, counterpart `User` existence with non-null `email_verified_at`, counterpart `UserProfile` existence, and absence of bilateral `user_blocks`, ordered deterministically by `createdAt DESC, id ASC` with `pageSize + 1` lookahead and no total count query.

`FriendRequestQueryService` exposes `getIncomingRequests(actorId, pageable)` and `getOutgoingRequests(actorId, pageable)` returning `Slice<FriendRequestSummary>` (`requestId`, counterpart `userId`, `username`, `displayName`, `createdAt`). Both enforce `UserDiscoveryPageableValidator` (paged, unsorted, size 1–50, offset 0–10000), run under `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)` with `requireCompatibleReadTransaction()`, require an existing, email-verified, socially onboarded actor (`FriendRequestException(ACTOR_NOT_ELIGIBLE)`), skip batch enrichment on empty pages, and load counterparts in two bounded `findAllById` batches while preserving candidate order and failing closed (`IllegalStateException`) if enrichment data is missing or unverified.

## Safety and Remaining Work

- Advisory locks protect only cooperating workflows. Send, accept, decline, cancel, Block, Unblock, and Unfriend use the approved canonical-pair protocol.
- Lock acquisition does not replace authorization, post-lock state validation, database constraints, or unique indexes.
- Different hash inputs can theoretically share a 64-bit key and serialize unnecessarily.
- Pre-lock authorization for Send and request-ID resolution (accept, decline, cancel) was added and approved in Step 08.F.1–F.2 so unauthorized actors and ineligible senders do not acquire or wait on another relationship's advisory lock, while retaining post-lock fresh revalidation. Lock-contention and timing side-channel review across remaining protective/social endpoints remains subject to Step 09 review.
- Incoming/outgoing request list queries (`FriendRequestQueryService`) were implemented in Step 08.F.3–F.6 under read-only `REPEATABLE_READ` snapshots without relationship advisory locks, and public REST DTOs and controllers (`FriendRequestController`) were subsequently completed in Step 08.G.
- Semantic authorization is enforced inside the service workflows, including actor direction and authorization-before-terminal-state disclosure. Authenticated-principal derivation (`AuthenticatedActorResolver`) and REST API security integration were completed in Steps 08.C–08.I (see `docs/friend-system-api.md`), while broader Step 09 security review remains pending.
- In-app/push notifications and Ping integration remain deferred to later milestones.

## Verification

Step 05.C targeted verification completed successfully with PostgreSQL 17 Testcontainers. Step 05.G now deterministically reserves every alternative pool connection while the timeout holder remains active, proving that the timed-out physical connection is the one checked out again. The test verifies the same backend PID, restored `lock_timeout`, and absence of leaked advisory locks. Different-pair acquisition uses a five-second bounded wait and independently confirms that the holder still owns its advisory lock. The original three-second timeout, SQLSTATE `55P03` classification, cancellation classification, and commit/rollback release evidence remain covered.

Step 05.G also adds deterministic service-level concurrency coverage using real service calls and independent transactions. A test-only decorator pauses immediately after the production PostgreSQL advisory lock is acquired and records each transaction's backend PID. `pg_blocking_pids` must identify the holder before any waiter is released; start latches or timing sleeps are not treated as contention evidence. The coverage includes same-direction and crossed sends, concurrent accepts, and both winner orders for accept versus decline, accept versus cancel, and decline versus cancel. Each terminal race independently verifies the final request row, immutable fields, microsecond timestamp, total and active friendship counts, one successful transition, and `REQUEST_NOT_PENDING` for the authorized loser.

Fresh-state coverage proves that a waiter sees a request or terminal state committed by the holder. The thread-safe application clock is advanced only after the waiter has acquired the lock to verify post-lock cooldown evaluation and resolution timestamps. Cancellation followed by a waiting resend creates a new pending request, while decline followed by a waiting resend applies the directional cooldown. A real service call also preserves `RelationshipLockContentionException` when the three-second lock timeout expires.

Finalization adds an exact cooldown-boundary scenario. An independent transaction holds the production relationship advisory lock while a real Send call waits with application time one microsecond before the boundary. PostgreSQL backend PIDs and `pg_blocking_pids` prove the wait. After the holder commits, the existing test-only gate pauses the Send call immediately after successful lock acquisition; the clock then advances to exactly `declinedAt + 24 hours`. The persisted pending request uses that post-lock timestamp, while the original decline row remains unchanged and no friendship is created. This test would fail if Send read the clock before acquiring the lock.

Targeted Step 05.G verification results:

- `RelationshipAdvisoryLockIntegrationTest`: 8 tests passed.
- `FriendRequestConcurrencyIntegrationTest`: 13 tests passed.
- `FriendRequestServiceTest`: 20 tests passed.
- `FriendRequestTransactionServiceTest`: 45 tests passed.
- The original Step 05.G command ran 86 tests. The final focused concurrency run executed 14 tests with zero failures, errors, or skipped tests; Maven reported `BUILD SUCCESS`.

Step 05.E coverage adds accept authorization, transaction ordering, lifecycle, rollback, constraint-classification, and the earlier bounded concurrent-accept check. Step 05.F coverage adds decline and cancel authorization, closing eligibility, timestamp, cooldown lifecycle, and flushed-update rollback evidence. Those broader integration classes were not rerun in the Step 05.G targeted command because the new concurrency class exercises the hardened race matrix directly.

The preceding Step 05.F targeted baseline remains historical evidence:

- `RelationshipLockKeyGeneratorTest`: 9 tests passed.
- `RelationshipAdvisoryLockIntegrationTest`: 8 tests passed.
- `FriendshipRepositoryIntegrationTest`: 23 tests passed.
- `FriendRequestServiceTest`: 20 tests passed.
- `FriendRequestTransactionServiceTest`: 45 tests passed.
- `FriendRequestSendIntegrationTest`: 13 tests passed.
- `FriendRequestAcceptIntegrationTest`: 11 tests passed.
- `FriendRequestResolutionIntegrationTest`: 9 tests passed.
- Total: 138 tests, zero failures, errors, or skipped tests; Maven reported `BUILD SUCCESS`.

The integration coverage verifies mandatory transaction participation, positive and negative signed keys, reversed-pair contention, different-pair independence, commit and rollback release, the three-second timeout and SQLSTATE `55P03` translation, transaction-local timeout restoration, absence of leaked advisory locks/settings, and non-contention propagation for a PostgreSQL query-cancellation failure.

Final local verification used Maven Wrapper `clean verify` with disposable PostgreSQL 17 Testcontainers:

- 1,095 tests passed across 78 Surefire XML reports.
- 0 failures, 0 errors, and 0 skipped tests.
- Maven reported `BUILD SUCCESS`.
- Friend-request and advisory-lock breakdown: `RelationshipLockKeyGeneratorTest` 9, `RelationshipAdvisoryLockIntegrationTest` 8, `FriendRequestServiceTest` 20, `FriendRequestTransactionServiceTest` 45, `FriendRequestSendIntegrationTest` 13, `FriendRequestAcceptIntegrationTest` 11, `FriendRequestResolutionIntegrationTest` 9, and `FriendRequestConcurrencyIntegrationTest` 14.
- Supporting `FriendshipRepositoryIntegrationTest`: 23 tests passed.
- Executable JAR: `backend-0.0.1-SNAPSHOT.jar`, 67,670,862 bytes (64.536 MiB), SHA-256 `01bdbcab5cf91576f3d345e5438d3ea035ad2568d0e757ffffa604e5dbf6f50f`.

Remote CI verification is pending at commit time. No deployment or CD is claimed, and no production query-performance or planner behavior has been measured.
