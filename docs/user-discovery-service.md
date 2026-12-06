# PING Social Onboarding and User Discovery

## Scope

This document records the approved M2.6 social-onboarding, profile, discovery, and relationship-context decisions. Step 07.C implements username onboarding and the internal onboarding-status query. Step 07.D adds internal own and privacy-authorized social-profile reads plus permitted display-name and bio mutations. Step 07.E adds search-input handling and PostgreSQL candidate selection. Step 07.F implements internal discovery orchestration, viewer eligibility, and batched relationship-context enrichment. Step 07.G adds deterministic PostgreSQL concurrency, rollback, and snapshot-consistency evidence for those contracts. Public API contracts and avatar storage remain future work.

## Approved Decisions

- **UD-01:** Social onboarding requires verified email and username; existing authentication sessions remain usable.
- **UD-02:** Strip boundary whitespace, validate ASCII before lowercase, normalize with `Locale.ROOT`, preserve the existing username constraints, and reject leading `@` during onboarding.
- **UD-03:** Match reserved usernames by exact canonical value against an application-level list.
- **UD-04:** Repeated onboarding with the same canonical username succeeds without mutation; a different username fails.
- **UD-05:** Username reuse remains deferred to Account Deletion; V4 is unchanged.
- **UD-06:** The mutation facade uses `NEVER`; its transactional worker uses `REQUIRED`.
- **UD-07:** A user-row lock serializes same-account onboarding; database uniqueness governs concurrent username claims.
- **UD-08:** Onboarding uses dedicated failures and constraint-specific persistence-conflict translation.
- **UD-09:** Onboarding status is a dedicated internal query; `/api/v1/users/me` remains unchanged.
- **UD-10:** Social reads and updates require verified and onboarded users, preserving approved protective-operation exceptions.
- **UD-11:** Own and third-party social profiles use separate projections.
- **UD-12:** Bilateral block override and non-leaking failures govern third-party profile access.
- **UD-13:** Display-name and bio updates are separate; unchanged normalized values are no-ops.
- **UD-14:** Cooperating profile writers use the existing profile-row lock; future cross-entity workflows must review lock order.
- **UD-15:** Avatar object keys may appear in internal read models only; uploads, arbitrary client keys, and storage ownership are deferred.
- **UD-16:** Search input is 2-100 Unicode code points after stripping. Blank or short input returns empty; excessive input fails; internal whitespace is preserved.
- **UD-17:** Leading `@` selects exact username-only search. Unprefixed input supports exact username or partial display-name matching.
- **UD-18:** Display-name search uses PostgreSQL case- and accent-insensitive Vietnamese matching, including `đ` and `Đ`, with literal wildcard escaping.
- **UD-19:** Search orders exact username first, then username ascending and user ID ascending. It uses `Slice`, maximum page size 50, maximum offset 10000, no arbitrary sort, and no total count. A future API default size of 20 is proposed.
- **UD-20:** Search uses a narrow parameterized native PostgreSQL query.
- **UD-21:** Relationship context is `NONE`, `FRIEND`, `OUTGOING_PENDING`, or `INCOMING_PENDING`.
- **UD-22:** Relationship enrichment is batched within consistent read-only `REPEATABLE_READ` snapshots.

UD-01 through UD-22 are approved architecture and product decisions. Steps 07.C-G implement the internal service and persistence scope described below; they do not introduce public API contracts or the separately deferred capabilities.

## Implemented Social Onboarding Contract

`SocialOnboardingService.completeOnboarding(actorId, rawUsername)` is a `Propagation.NEVER` facade. It requires an actor ID, normalizes and validates the username without reading mutable account state, and delegates to `SocialOnboardingTransactionService`.

Normalization uses `String.strip()`, validates the stripped input against ASCII letters, digits, dots, and underscores before case conversion, and lowercases with `Locale.ROOT`. It does not transliterate Unicode, accept a leading `@`, rewrite internal whitespace, or alter separators. The canonical value is then validated by the same `UserProfile` domain validator used during profile creation. Invalid input fails with `INVALID_USERNAME`.

The immutable reserved set is exactly `ping`, `admin`, `administrator`, `support`, `official`, `system`, `moderator`, `root`, `security`, and `help`. Matching is exact after canonical normalization. A new claim fails with `USERNAME_RESERVED`; a valid username merely containing reserved text remains eligible. An existing same-username retry succeeds before the reserved-name check, preserving users whose existing canonical username later becomes reserved.

## Transaction Ownership and Locking

The worker owns one `REQUIRED`, `READ_COMMITTED` transaction:

1. Defensively validate internal arguments.
2. Lock the account through `UserRepository.findByIdForUpdate`.
3. Require the account to exist and have verified email.
4. Read `UserProfile` only after acquiring the account lock.
5. Return without clock, persistence, or flush activity when the canonical username matches the existing profile.
6. Fail with `ALREADY_ONBOARDED` when an existing profile has a different username.
7. Reject an exact reserved username for a new profile.
8. Read the application `Clock` and truncate to PostgreSQL microseconds.
9. Create through `UserProfile.create`, explicitly persist, and flush.

The user-row lock is the serialization boundary while no profile row exists. Existing profile mutations continue to use the profile-row lock. Future workflows that need both rows must define and verify one consistent cross-entity lock order before implementation. No relationship advisory lock is used.

V4 `uq_user_profiles_username` remains the authority for different accounts racing to claim one username. The facade translates only SQLSTATE `23505` with the exact constraint `uq_user_profiles_username` to `USERNAME_TAKEN`, after the worker transaction rolls back. `pk_user_profiles`, unknown constraints, other SQL states, and unrelated persistence failures propagate unchanged. There is no pre-insert availability check, retry, overwrite, `save`, or `merge`.

A new profile uses the existing defaults: `PRIVATE` friend-list visibility, null bio and avatar object key, and equal explicit `createdAt` and `updatedAt`. A same-username retry preserves every field and timestamp. Onboarding neither creates, revokes, rotates, nor updates authentication sessions or tokens.

## Onboarding Status

`SocialOnboardingQueryService.isOnboardingCompleted(actorId)` is an internal read-only `REPEATABLE_READ` contract. A missing account fails with `ACTOR_NOT_ELIGIBLE`. An existing unverified account returns false without a profile query; a verified account returns whether its `UserProfile` exists. It performs no mutation, clock read, advisory lock, or authentication-contract change. Entry from an active transaction is accepted only when Spring reports both read-only mode and `REPEATABLE_READ`.

## Social Profile Reads

`SocialProfileQueryService` owns read-only `REPEATABLE_READ` transactions and rejects active caller transactions that are writable or use another isolation level. Every authorization read, projection read, block check, friendship decision, and count therefore uses one database snapshot. Queries acquire no relationship advisory lock and perform no mutation or clock read.

The viewer must be an existing, email-verified, onboarded account. `getOwnSocialProfile` returns the internal immutable `OwnSocialProfile`: user ID, username, display name, nullable bio, nullable avatar object key, friend-list visibility, and the raw active-friend count. The raw count deliberately includes active friendships whose other member has no profile.

`getVisibleSocialProfile` returns the distinct immutable `VisibleSocialProfile`: user ID, username, display name, nullable bio, nullable avatar object key, and `OptionalLong` friend count. It exposes neither friend-list visibility nor authentication or managed-entity state. Missing, unverified, non-onboarded, and bilaterally blocked targets all fail with `PROFILE_NOT_ACCESSIBLE`, without disclosing target or block details. `PRIVATE` visibility does not hide basic profile fields. Active friends receive the existing viewer-filtered FM-12 count, strangers receive an empty count, and a self-target receives the raw count through the restricted visible projection.

## Permitted Profile Mutations

`SocialProfileService` is a `Propagation.NEVER` facade. It validates and normalizes input before database locks, then delegates to a `REQUIRED`, writable `READ_COMMITTED` worker. Invalid display names and bios use `INVALID_DISPLAY_NAME` and `INVALID_BIO`, preserving validation causes; missing, unverified, or non-onboarded actors use `ACTOR_NOT_ELIGIBLE`. Unexpected persistence and invariant failures propagate unchanged.

Display names follow the existing registration semantics: boundary `String.trim()`, nonblank, at most 100 Java UTF-16 code units, Unicode and meaningful internal whitespace preserved, and no lowercase conversion. The worker locks `UserProfile` before locking `User`, compares the normalized value, and returns without a clock read or flush when unchanged. A changed value uses the application clock truncated to microseconds, updates only `users.display_name` and `users.updated_at`, then flushes.

Bio input reuses the `UserProfile` domain normalization and validation: null or Unicode-blank clears to null, nonblank text is preserved exactly, and the maximum is 160 Unicode code points. The worker locks `UserProfile`, verifies the current account, and returns without clock or flush when the normalized value is unchanged. A changed value updates only `user_profiles.bio` and `user_profiles.updated_at` with the microsecond-truncated application timestamp, then flushes. Username, avatar object key, visibility, authentication state, and unaffected entity timestamps remain unchanged.

The cross-entity lock review found no opposing existing profile-to-user dependency. Social Onboarding and email-verification workflows lock `User` but do not wait for a `UserProfile` write lock; authentication writers do not lock profiles; the existing visibility writer locks only `UserProfile`. The approved display-name order is therefore `UserProfile` then `User`. Bio remains a profile-row-only writer. Step 07.G deterministically verifies cooperating profile-writer serialization, post-lock state, no-op timestamps, and independence across distinct accounts.

Step 07.E strengthens display-name normalization by validating blankness again after `String.trim()`, covering control-character input that was not initially `isBlank()` but trims to empty. Integration no-op evidence now advances the application clock before repeating normalized display-name and bio values, proving that their original committed timestamps remain unchanged rather than coincidentally matching a fixed clock.

## User Search Input

`UserSearchInputNormalizer` requires a non-null input, applies `String.strip()`, preserves meaningful and repeated internal whitespace, and measures the stripped value in Unicode code points. Blank and effective terms shorter than two code points produce `UserSearchCriteria.Mode.EMPTY`; more than 100 code points fails with `QUERY_TOO_LONG`.

A leading `@` selects `USERNAME_ONLY`. The effective term after `@` is validated as ASCII before `Locale.ROOT` lowercase and then against the existing canonical username rules. `@` and `@a` are empty outcomes; `@ab` is an invalid username search because it reaches the search minimum but not the username-domain minimum; malformed values such as `@minh anh` or Unicode username candidates fail with `INVALID_USERNAME_SEARCH`. Reserved creation names remain searchable. Ordinary input uses `ORDINARY`: a syntactically valid complete username supplies an exact canonical branch, while invalid username syntax simply omits that branch and retains partial display-name matching.

The normalizer retains the stripped display-name term instead of prebuilding a `LIKE` pattern. PostgreSQL 17 integration evidence showed that the installed `unaccent` dictionary converts fullwidth percent, underscore, and reverse solidus (`％＿＼`) to ASCII `%_\`. The repository therefore applies lowercase, `public.unaccent`, and explicit `đ` folding to the bound term first, then escapes backslash, percent, and underscore in SQL and finally adds substring wildcards. Literal ASCII and normalized fullwidth metacharacters cannot expand the match. Raw input remains a bound parameter and is never concatenated into SQL.

## Discovery Candidate Repository

`UserRepository` exposes the narrow `UserDiscoveryQueries.searchCandidates(viewerId, criteria, pageable)` custom fragment. `DiscoveryCandidate` contains only user ID, username, display name, and nullable avatar object key. It contains no email, verification state, password or authentication data, bio, counts, blocks, relationship state, or managed entities. An `EMPTY` criterion returns an empty `Slice` before creating a selection query.

The parameterized native PostgreSQL scalar query joins `users` and `user_profiles`, excludes the viewer, unverified and profileless accounts, and both block directions before pagination. A block involving only a candidate and an unrelated third party does not hide that candidate from the viewer. `USERNAME_ONLY` evaluates only canonical username equality. `ORDINARY` evaluates exact canonical username when available or partial display name. Display names are compared through lowercase, `public.unaccent`, and explicit `đ` folding; wildcard escaping occurs after database normalization. `NOT EXISTS` block filtering and a single joined candidate row prevent duplicates.

Ordering is fixed: exact username first, canonical C-collated username ascending, then user UUID ascending. The fragment rejects null, unpaged, sorted, non-positive, over-50 page sizes, negative offsets, and offsets above 10000. It retrieves `pageSize + 1`, derives `hasNext`, returns no total count, and performs no Java-side eligibility filtering or enrichment.

## Discovery Service

`UserDiscoveryService.searchUsers(viewerId, rawQuery, pageable)` is an internal read contract returning `Slice<DiscoveryResult>`. `DiscoveryResult` contains only user ID, username, display name, nullable avatar object key, and `RelationshipContext`; it is not a REST DTO. The context values are `NONE`, `FRIEND`, `OUTGOING_PENDING`, and `INCOMING_PENDING`.

Validation precedence is required IDs and input, transaction-entry compatibility, search normalization, pagination, then viewer eligibility. Search-input failures retain their dedicated reasons. Pagination uses the same validator as candidate selection, including for `EMPTY` criteria. A viewer must exist, have verified email, and have a completed profile; otherwise discovery fails with the dedicated `ACTOR_NOT_ELIGIBLE`. Eligibility is evaluated before an `EMPTY` result, so blank or short input cannot bypass it.

For an eligible non-empty search, candidate privacy and pagination remain database-side. Only IDs in the returned page content are enriched; the extra lookahead row used for `hasNext` is never enriched. An empty candidate slice skips both relationship queries. Candidate ordering, the caller `Pageable`, and `hasNext` are preserved without reloading candidate users or profiles.

`FriendshipQueries.findActiveFriendIds` uses one Criteria API scalar query for active friendships in either canonical participant position, restricted to at most 50 supplied candidate IDs. `FriendRequestQueries.findPendingParticipants` uses one Criteria constructor projection, preserves requester/recipient direction, and returns only pending requests involving the viewer and at most 50 supplied candidates. Both methods validate nulls and size bounds, return without SQL for an empty candidate collection, exclude unrelated and historical rows, and load no managed relationship entities.

An active friendship maps to `FRIEND`; viewer-to-candidate pending requests map to `OUTGOING_PENDING`; reverse pending requests map to `INCOMING_PENDING`; terminal history and no active relationship map to `NONE`. Decline cooldown remains mutation-only information and is not exposed. A friendship plus pending request, duplicate/conflicting pending direction, or a batch row outside the requested viewer/candidate set raises an unexpected `IllegalStateException`; discovery does not invent precedence or repair data.

The service owns a read-only `REPEATABLE_READ` transaction and accepts an existing transaction only when Spring reports the same read-only and isolation contract. Writable or weaker caller transactions are rejected. Candidate selection and both relationship batches therefore share one PostgreSQL snapshot. Step 07.G verifies this with service-owned Spring and PostgreSQL transaction settings and deterministic concurrent Accept and Block interleavings using the production candidate query and relationship batches.

## Verification

Step 07.C targeted verification completed successfully against a disposable PostgreSQL 17 Testcontainers database. The five focused test classes executed 58 tests with zero failures, errors, or skipped tests:

- `UsernameNormalizerTest`: 17
- `SocialOnboardingServiceTest`: 8
- `SocialOnboardingTransactionServiceTest`: 19
- `SocialOnboardingQueryServiceTest`: 5
- `SocialOnboardingIntegrationTest`: 9

Integration coverage verifies successful normalized onboarding, database defaults and timestamps, missing and unverified account rejection, idempotent same-username retry, overwrite prevention, reserved-name rejection, exact PostgreSQL uniqueness-conflict translation, rollback after an actual flush, status transitions, and preservation and continued use of an existing authentication session and refresh token. Final regression evidence is recorded below.

Step 07.D targeted verification completed successfully against a disposable PostgreSQL 17 Testcontainers database. The focused domain, unit, and integration classes executed 104 tests with zero failures, errors, or skipped tests:

- `UserTest`: 10
- `UserProfileTest`: 57
- `SocialProfileServiceTest`: 10
- `SocialProfileTransactionServiceTest`: 8
- `SocialProfileQueryServiceTest`: 10
- `SocialProfileIntegrationTest`: 9

Integration coverage verifies raw and filtered friend counts, hidden stranger counts, projection boundaries, PRIVATE basic-profile access, both block directions, uniform inaccessible-target failures, display-name and bio persistence and field isolation, no-op timestamps, blank and null bio clearing, unchanged database state after invalid and ineligible mutations, actual PostgreSQL read-only `REPEATABLE_READ` and writable `READ_COMMITTED` settings, incompatible caller rejection, and complete rollback after an actual flushed update followed by a controlled failure. Final regression evidence is recorded below.

Step 07.E targeted verification completed successfully against disposable PostgreSQL 17 Testcontainers databases. Four focused classes executed 50 tests with zero failures, errors, or skipped tests:

- `UserTest`: 11
- `UserSearchInputNormalizerTest`: 21
- `UserDiscoveryRepositoryIntegrationTest`: 9
- `SocialProfileIntegrationTest`: 9

Repository integration coverage verifies exact and display-name modes, case/accent-insensitive Vietnamese matching including `đ`/`Đ`, literal backslash/percent/underscore matching, email non-searchability, viewer and eligibility filtering, both block directions, exact-first and canonical ordering, filtering before offset/limit, `Slice` boundaries, projection shape, and pagination validation. A representative non-empty page measured one prepared statement, zero managed entity loads, and zero entity fetches; this is test-environment query-count evidence, not a planner or production-latency claim. Final regression evidence is recorded below.

Step 07.F targeted verification completed successfully against disposable PostgreSQL 17 Testcontainers databases. Six focused classes executed 103 tests with zero failures, errors, or skipped tests:

- `UserSearchInputNormalizerTest`: 21
- `UserDiscoveryRepositoryIntegrationTest`: 10
- `FriendshipRepositoryIntegrationTest`: 35
- `FriendRequestRepositoryIntegrationTest`: 20
- `UserDiscoveryServiceTest`: 10
- `UserDiscoveryIntegrationTest`: 7

The PostgreSQL dictionary observation reproduced fullwidth-to-ASCII wildcard conversion and the corrected search matched the normalized wildcard characters literally. Repository batch tests measured one statement per non-empty batch and zero statements for empty collections, with zero managed relationship entity loads. End-to-end discovery measured five prepared statements for both one-result and six-result non-empty pages: two viewer eligibility reads, one candidate selection, one friendship batch, and one pending-request batch. `EMPTY` criteria measured two eligibility statements; an eligible non-empty search with no candidates measured three statements and skipped relationship enrichment. Actual PostgreSQL settings were `transaction_read_only = on` and `transaction_isolation = repeatable read`; incompatible caller transactions were rejected. These are test-environment statement counts, not production latency or planner claims. Final regression evidence is recorded below.

Step 07.G targeted verification completed successfully against disposable PostgreSQL 17 Testcontainers databases. Seven focused classes executed 51 tests with zero failures, errors, or skipped tests across seven fresh Surefire XML reports:

- `UserDiscoveryServiceTest`: 10
- `UserDiscoveryRepositoryIntegrationTest`: 13
- `SocialProfileIntegrationTest`: 10
- `SocialOnboardingConcurrencyIntegrationTest`: 3
- `UserDiscoveryConcurrencyIntegrationTest`: 3
- `SocialProfileConcurrencyIntegrationTest`: 5
- `UserDiscoveryIntegrationTest`: 7

The search fixtures now pass raw display-name terms rather than prebuilt patterns. Independent fullwidth percent, underscore, and reverse-solidus cases each include a nonmatching control and verify literal matching after PostgreSQL normalization. A service-owned discovery call observed Spring read-only `REPEATABLE_READ` and PostgreSQL `transaction_read_only = on` with `transaction_isolation = repeatable read` while delegating candidate selection to the concrete production query implementation.

The onboarding races use independent production service transactions, actual user-row `PESSIMISTIC_WRITE` locks, PostgreSQL backend PIDs, and `pg_blocking_pids`. Equivalent canonical usernames on one account both succeed with exactly one unchanged profile. Different usernames on one account preserve the first committed value and return `ALREADY_ONBOARDED` to the waiter. Different accounts claiming one canonical username exhibit database uniqueness contention; exactly one profile is committed, the loser has no partial profile, and the translated failure retains SQLSTATE `23505` and constraint `uq_user_profiles_username` evidence.

Profile-writer races verify actual profile-row blocking for bio versus visibility and display name versus bio, with the display-name path also holding the user-row lock. Waiting writers observe committed state, use the post-lock clock for successful mutation, and preserve independent fields. A waiting equivalent bio becomes a no-op and retains the committed timestamp. Distinct-account mutations complete independently. The runtime profile test seam preserves a real `PESSIMISTIC_WRITE` profile lock, and a flushed bio mutation followed by a controlled failure restores the original bio, timestamp, avatar, visibility, username, and user state after rollback.

Discovery snapshot tests pause after actual production candidate selection. A concurrent Accept leaves the running result at `OUTGOING_PENDING` while a new discovery returns `FRIEND`; a concurrent Block leaves the running result internally consistent as `FRIEND` while a new discovery excludes the candidate. The social-profile snapshot test pauses after profile selection, commits a production Block, and verifies that the running read retains its original authorized fields and friend count while a new read fails specifically with `PROFILE_NOT_ACCESSIBLE`. These selected deterministic scenarios establish the approved snapshot contract but do not prove every workload topology.

Step 07.H targeted verification completed successfully against disposable PostgreSQL 17 Testcontainers databases. `UserDiscoveryRepositoryIntegrationTest` executed 14 tests and `SocialProfileConcurrencyIntegrationTest` executed 6 tests, for 20 tests with zero failures, errors, or skipped tests. Direct repository integration coverage invokes the production `UserRepository.findByIdForUpdate` and `UserProfileRepository.findByIdForUpdate` methods and observes `PESSIMISTIC_WRITE` on the returned managed entities. A display-name race holds the production user-row lock in an independent transaction, proves the service waiter through PostgreSQL backend PIDs and `pg_blocking_pids`, advances a controllable clock while blocked, and verifies through independent JDBC that the committed `users.updated_at` uses the post-lock instant.

The deterministic profile concurrency seam intercepts the repository call site so the test can expose the waiter backend PID at a precise boundary; it then acquires a real thread-bound `EntityManager` `PESSIMISTIC_WRITE` lock. This proves PostgreSQL blocking, service ordering, post-lock state, and timestamp behavior, but the intercepted invocation does not execute the repository method body in that same scenario. The separate direct repository integration test supplies the complementary evidence that the actual repository methods request `PESSIMISTIC_WRITE`; neither test claims universal behavior outside cooperating transaction paths.

Final local verification used `mvnw.cmd --batch-mode clean verify` with disposable PostgreSQL 17 Testcontainers databases. All 1,388 tests across 103 Surefire XML reports passed with zero failures, errors, or skipped tests, and Maven reported `BUILD SUCCESS`. Spring Boot produced `backend-0.0.1-SNAPSHOT.jar` at 67,738,153 bytes (64.60 MiB), SHA-256 `D3F18B508400785B3ECDB2943311E94C8BF3C1D02D59CE9EFD793CEBC205ECCA`. Remote CI verification was pending at commit time.

## Remaining Limitations

- The selected concurrency scenarios do not prove every workload topology. Older snapshots may finish with their original authorized state after a concurrent privacy or relationship change commits.
- Future account deletion and other cross-entity writers require a fresh lock-order review against the approved profile-to-user order.
- PostgreSQL search planner behavior and production latency remain unmeasured.
- Unauthorized-request timing and lock-contention side-channel review remains deferred to Step 09.
- No public onboarding or status endpoint, HTTP error mapping, or change to `/api/v1/users/me` is included.
- Avatar upload, ownership, object validation, signed access, replacement, and cleanup are deferred.
- Username change, account deletion, and username reuse remain deferred.
- Notifications, groups, and Direct Ping behavior remain outside this step.
