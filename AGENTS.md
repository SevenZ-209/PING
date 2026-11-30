# PING Repository Instructions

## Project Context

- Project: PING — **Less planning. More hanging out.**
- PING is a mobile social application that helps friends organize spontaneous activities.
- The project aims to become both a product with real users and a strong engineering portfolio.
- The developer is a Computer Science student with approximately 2–3 hours per day for the project.
- Primary development environment: Windows, PowerShell, and iPhone.

## Technology Stack

- Backend: Java 17, Spring Boot 4.2.0, Spring Security, Spring Data JPA, Criteria API, and JDBC where appropriate.
- Database: PostgreSQL 17 with Flyway migrations.
- Build and infrastructure: Maven Wrapper 3.3.4 using Maven 3.10.1, Docker Compose, and GitHub Actions.
- Testing: JUnit, Mockito, MockMvc, and PostgreSQL Testcontainers.
- Planned mobile application: React Native, Expo, and TypeScript.
- Inspect the current source and `backend/pom.xml` before relying on dependency details. Do not upgrade dependencies or change the approved stack without explicit approval.

## Source of Truth

- Read this file and the relevant documents under `docs/` before starting a task.
- Approved product decisions define requirements; source code defines the current implementation; Flyway migrations define the intended database schema.
- Do not guess when requirements, documentation, migrations, and source code conflict. Report the conflict and request confirmation before changing behavior.

## Development Workflow

- Work only on the assigned milestone and step.
- Check `git status` before changing source code and inspect all relevant code first.
- Do not implement future milestones, expand scope, or refactor unrelated modules.
- Preserve the developer's uncommitted work and never overwrite it.
- Prefer small, reviewable changes. Diagnose and explain root causes instead of merely making tests pass.

## Coding Standards

- Follow the existing package structure, naming conventions, and constructor-injection style.
- Favor clear, maintainable code. Do not add redundant comments or explanatory notes to new Java code.
- Use dedicated REST DTOs; never expose JPA entities directly through APIs.
- Name custom Criteria API implementations `*QueriesImpl`.
- Do not change approved API contracts or add abstractions or dependencies without a demonstrated need and required approval.

## Database & Transaction Standards

- PostgreSQL is the authoritative database, and Flyway owns schema evolution.
- Never edit an applied migration. Add a new migration for every schema change.
- Keep Hibernate `ddl-auto` set to `validate`; never use `update` or `create-drop` to bypass migration failures.
- Use database constraints to protect data integrity.
- Define transaction boundaries explicitly and analyze concurrency and race conditions for state-changing operations.
- Do not introduce Redis, distributed locks, or other infrastructure without explicit approval.
- Base database architecture on approved documentation.

## Security Standards

- Do not read, expose, log, document, or persist secret values in source code or test artifacts.
- Never log raw passwords, JWTs, refresh tokens, or verification tokens.
- Enforce authorization on the backend. Do not trust a client-supplied user ID to identify the authenticated actor.
- Never disable security or validation to make tests pass.
- Protect personal data and apply data minimization.

## Testing Standards

- Use risk-based testing and inspect existing coverage before adding tests; do not target an arbitrary test count.
- Use unit tests for business logic and integration tests for database behavior, repositories, transactions, and APIs.
- Use real PostgreSQL through Testcontainers for persistence, schema-specific, and concurrency tests; do not substitute H2.
- Never delete, skip, or weaken existing tests to obtain a successful build.
- Run targeted tests first and the full regression suite when appropriate for the completed implementation step.
- Report the actual counts of tests, failures, errors, and skipped tests. Never claim a pass without execution evidence.

## Git & CI Standards

- Do not commit or push without an explicit developer request.
- Do not run reset, clean, rebase, force-push, or checkout operations that can lose work.
- Review `git diff` and check whitespace errors before handoff.
- Never commit generated build artifacts or secrets.
- Use Conventional Commits when a commit is explicitly requested.
- Distinguish CI from CD; never claim deployment without a verified deployment workflow.

## Safety & Approval

Obtain explicit approval before:

- Changing architecture or business requirements.
- Adding dependencies.
- Changing public API contracts.
- Deleting data or running destructive commands.
- Running migrations against development or production databases.
- Changing infrastructure or deployment configuration.
- Committing or pushing.

These approval requirements do not prohibit automated tests that use disposable Testcontainers databases when the task permits testing.

## Task Completion Report

After each implementation task, report:

- Objective.
- Files inspected.
- Files created or modified.
- Implementation summary and technical decisions.
- Tests executed and their actual results.
- Git diff summary.
- Risks, limitations, and unresolved questions.
- Recommended next step.

Explain results in Vietnamese while preserving English technical terminology. Write source code and repository technical documentation in English unless established repository conventions require otherwise.
