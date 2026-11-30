# PING — User & Friend System

- Milestone: M2.6
- Step 01: Product Requirements & Business Rules
- Date: 2026-11-30
- Status: Core product decisions confirmed; implementation pending
- Baseline: 640 passing local tests, 57 test classes, 7 REST endpoints, 3 migrations; preceding CI pass reported by developer.

## 1. Scope

Enable authenticated users to complete a social profile, discover friends, send/accept/decline/cancel requests, manage friendships, block/unblock users, and configure friend-list visibility. Define notification behavior now; implement notification infrastructure in its own milestone. No contact synchronization, recommendations, complex chat, fuzzy search or advanced group blocking in this scope.

## 2. Confirmed business decisions

| ID | Decision |
|---|---|
| BR-01 | Search by username and display name, not email. |
| BR-01.1 | Username is immutable after initial creation; supersedes the earlier 30-day change policy. |
| BR-01.2 | Choose username after authentication, during profile onboarding. |
| BR-02 | Basic social profile visible to authenticated users, subject to blocking and onboarding. |
| BR-03 | No business quota for total friends, daily requests or pending requests; anti-spam rate limiting before public beta. |
| BR-04 | Explicit acceptance; no automatic acceptance of crossed requests. |
| BR-05 | Sender may resend 24 hours after recipient declines. |
| BR-06 | Sender may resend immediately after cancellation. |
| BR-07 | Either party may send a new request immediately after unfriend. |
| BR-08 | Basic Block, with shared-group exceptions. |
| BR-09 | Configurable friend-list visibility, private by default. |
| BR-10 | In-app notifications and independently configurable push notifications for incoming and accepted requests. |

## 3. Identity and onboarding

- UUID remains the stable internal identity. Email remains private and used for authentication.
- Username: unique, lowercase, 3–24 characters, ASCII letters/digits/underscore/period; case-insensitive; starts and ends with a letter or digit; no consecutive separators; reserved names prohibited. The `@` prefix is for presentation.
- Username cannot be edited after creation. No username-change timestamp, cooldown, or reservation system for username changes is required. Account-deletion reuse policy remains open.
- Display name is editable, can contain Vietnamese accents and need not be unique. Keep the existing single displayName field rather than separate first/last names.
- Registration contract stays unchanged. Register → verify email → login → choose username if missing → home. Onboarding can resume after exit and does not require reauthentication on completion.
- Users without a username remain authenticated but cannot appear in discovery or send/receive friend requests. Server-side authorization must enforce eligibility.
- Proposed implementation: derive onboarding status from username presence instead of storing a redundant boolean. Exact API contract and migration approach remain open.
- Clearly warn users before confirming their immutable username.

## 4. Profile and discovery

| Field | Self | Friend | Non-friend |
|---|---|---|---|
| Username, display name, avatar, bio | Yes | Yes | Yes |
| Email, email verification status | Yes | No | No |
| Friend count | Yes | Yes | No |
| Friend list | Yes | Configurable | Configurable |
| Active Pings | Subject to Ping authorization | Subject to Ping authorization | No under this profile policy |

Block overrides direct profile visibility. Anonymous users cannot browse profiles. Online status, last active and mutual friends are not included in this MVP. Use dedicated response DTOs rather than exposing user entities.

Search rules (EC-03, revised): exact username matching only, case-insensitive, optional leading @; partial display-name matching, case-insensitive and accent-insensitive (including Vietnamese đ/Đ). An incomplete username must not match via the username field; it may independently match a display name. No email search, fuzzy search, self-results, blocked users (either direction), or incomplete profiles. Exact username matches should rank first; remaining display-name ranking and stable pagination are proposed technical details. An explicit @ query's treatment of display-name matches remains to be specified.

Profile editing (EC-04): display name editable; bio and avatar optional, add/edit/remove supported. Default avatar uses the first character of display name. Cloud Object Storage holds image files; PostgreSQL stores an image reference. Provider, file limits, access policy, image validation and cleanup strategy remain open. Phone, birth date, gender and location are outside current profile scope.

## 5. Friend request lifecycle

Eligibility: authenticated sender; both accounts exist, are email-verified and have completed onboarding; not self, not already friends, no pending request between the pair, and no block in either direction. No business quotas. Security throttling remains a pre-public-beta requirement.

| Action | Actor | Outcome |
|---|---|---|
| Send | Eligible sender | Create pending request |
| Accept | Recipient of pending request | Create symmetric friendship; close request |
| Decline | Recipient of pending request | Close request; start directional 24-hour resend cooldown |
| Cancel | Sender of pending request | Close request; resend immediately allowed |
| Unfriend | Either friend | Remove active friendship; new request allowed immediately |
| Block | Either user | Remove active friendship, invalidate pending requests, restrict direct interaction |
| Unblock | Owner of block | Remove that block only; do not restore friendship or requests |

Only one pending request per unordered user pair, including simultaneous sends. Crossed sends must not create a second request or automatically accept the first. UI shows Accept/Decline for incoming requests. Terminal requests cannot be accepted or declined again. Friend requests never expire automatically (EC-01). No scheduled expiration job or expiresAt required for requests.

Decline: no notification to sender, no explicit Declined status exposed to sender. Sender may resend at or after 24 hours from decline; recipient may initiate a reverse request immediately. Cancellation: no notification to recipient; remove pending request from inbox. Preserve request and relationship history internally as discussed; exact schema and retention policy remain open. Unfriend is unilateral and silent. New friendship always requires explicit acceptance.

Direct Ping access based on friendship is revoked upon unfriend/block. Group membership remains independent; existing Direct Ping participation edge cases are deferred to Ping System. Historical participation is not automatically erased.

## 6. Blocking and privacy

Basic Block is directional in ownership but restricts direct interactions in both directions. Any user may block a friend or non-friend. Block immediately removes active friendship and invalidates pending requests, hides both users from each other's search and direct profiles, and prevents friend requests and Direct Pings. No block/unblock notification. Only the blocker may undo their own block; if both block each other, one unblock leaves the other block effective. Settings provides the user's blocked-users list. Unblock does not restore former friendship or requests.

Shared-group exception: membership, member-list visibility and Group Ping access are not automatically changed by Basic Block. Communicate this limitation to users. Detailed group and Ping interaction behavior belongs to later milestones.

Friend-list visibility: PRIVATE (default), FRIENDS_ONLY or PUBLIC (authenticated users). Owner can change the setting at any time; no re-login; backend enforces the setting and owner always sees own list. Blocking takes priority over visibility. EC-05: when viewing a third party's friend list, filter any users blocked in either direction relative to viewer, before pagination. Counts and pagination metadata must be designed consistently with filtering to avoid leaking hidden entries. Friend count visibility remains as in section 4; exact count semantics still open.

## 7. Notifications

| Event | In-app | Push default |
|---|---|---|
| Incoming friend request | Yes | On |
| Request accepted | Yes | On |
| Decline, cancel, unfriend, block/unblock, profile update | No new notification | Off |

Each of the two push categories is independently configurable. Disabling push does not disable in-app notifications. Push delivery requires user settings and device permission. Implement Expo push infrastructure later, not in the Friend System milestone.

EC-06 — context-based lifecycle:
- Pending: show Accept/Decline actions.
- Accepted: retain notification with Accepted status.
- Declined/cancelled: remove request notification from recipient's Notification Center.
- Blocked: hide related notifications between both users.
- Unfriend: retain accepted history; no new notification.
- Unblock: do not restore hidden notifications.

Previously delivered device push notifications cannot reliably be recalled. Revalidate current request state when opening or acting on stale notifications. Publish notifications only for committed state transitions, avoid duplicate notifications on retry. Reliable delivery/event mechanism is a later technical decision.

## 8. Edge case decision register

| ID | Outcome |
|---|---|
| EC-01 | Requests never expire automatically. |
| EC-02 | Username immutable; account deletion/reuse remains separate. |
| EC-03 | Exact username + partial accent-insensitive display name. |
| EC-04 | Cloud Object Storage + default initial avatar. |
| EC-05 | Bidirectional block filtering in third-party friend lists. |
| EC-06 | Context-based notification lifecycle. |

## 9. Open technical and product details

Do not treat the following as finalized implementation choices:

- Review current User entity, migrations, registration validation, current-user API, repository and security configuration before schema design.
- Existing account migration and onboarding API contracts; strict input validation and reserved username list.
- Relationship/request/block schema, history retention, concurrency locking, database constraints, transaction boundaries, retry/idempotency and error contracts.
- Search query limits, @ semantics, ranking tie-breakers, pagination and filtered count semantics.
- Cooldown interaction with block/unblock and later request history; non-leaking error/UI behavior after decline.
- Avatar provider, secure access and image lifecycle; account deletion and username reuse.
- Notification delivery mechanism and settings persistence; stale notification and unread count behavior.
- Direct Ping participants affected by unfriend/block; group exception details.
- Pre-beta anti-spam rate limiting, production configuration, email deep linking, Resend smoke test and other outstanding authentication security backlog.

## 10. Next step

Step 02 — Database Schema Design. Inspect actual backend source and existing Flyway migrations; compare schema alternatives and agree constraints before writing migration V4 or editing Java code. No source code, schema or tech stack changes are made by this requirements document.
