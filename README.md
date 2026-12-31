# Invites for your Keycloak 💌 🗝

[![CI](https://github.com/hu553in/invites-keycloak/actions/workflows/ci.yml/badge.svg)](https://github.com/hu553in/invites-keycloak/actions/workflows/ci.yml)

Spring Boot service for issuing and consuming invitation links for Keycloak.

Administrators create invite links with limited lifetime, usage count, and predefined realm roles.
Recipients redeem those links to get a Keycloak account, required-actions email, and assigned roles.

Used in production to manage invitations for an admin panel with dozens of users.

## What it does

- Admin UI for creating, resending, revoking, and deleting invites
- Invite status tracking: active, expired, overused, or revoked
- Daily cleanup of expired invites after the configured retention period
- Opening the confirmation page does not redeem the invite or create an account
- CSRF-protected redeem flow with one-time confirmation challenge
- Failure-safe Keycloak provisioning with compensating user deletion
- Localized UI and mail text via `APP_LOCALE` and message bundles

## Requirements

- JDK 17 or newer on `PATH` or configured through `JAVA_HOME` to start Gradle
- Make
- Docker
- Docker Compose plugin

Gradle downloads the JDK configured in `build.gradle.kts` automatically if it is missing locally.

## Setup

1. Create `.env` for local development if needed.

   ```bash
   if [ ! -e .env ] && [ ! -L .env ]; then
     (umask 077 && cp .env.example.local .env)
   fi
   ```

2. Replace placeholders, especially `KEYCLOAK_URL`, `KEYCLOAK_CLIENT_SECRET`, `INVITE_TOKEN_SECRET`,
   and `INVITE_PUBLIC_BASE_URL`.
3. Run `make run-local`.

## Configuration

Configuration is externalized through environment variables using Spring relaxed binding. Prefer
`.env` files over editing `application.yml`; Docker Compose loads `.env` automatically.

Required values:

- `KEYCLOAK_URL`
- `KEYCLOAK_CLIENT_SECRET`
- `INVITE_PUBLIC_BASE_URL`
- `INVITE_TOKEN_SECRET`

Useful defaults:

- Spring profile: `prod`; local examples set `SPRING_PROFILES_ACTIVE=local`
- Keycloak realm: `master`
- Keycloak client ID: `invites-keycloak`
- Required admin role: `invite-admin`
- App locale: `en` (`ru` is also bundled)
- PostgreSQL host/database/user/password: `db` / `invites-keycloak`

Docker Compose accepts `POSTGRES_DB`, `POSTGRES_USER`, and `POSTGRES_PASSWORD` overrides for the
database container. Local app connections can override the default database host with
`POSTGRES_HOSTNAME`.

Both run targets reuse `.env`. When switching between them with the bundled database, set
`POSTGRES_HOSTNAME` to `localhost` for `make run-local` or `db` for `make run-docker`.

`KEYCLOAK_URL` must be the Keycloak base URL without `/realms/{realm}`, for example
`https://sso.example.com` or `https://sso.example.com/auth`.

`invite.realms` controls realms shown in the admin UI. Default roles can be set with env variables:

```env
INVITE_REALMS_MASTER_ROLES_0=invite-admin
INVITE_REALMS_MASTER_ROLES_1=another-role
INVITE_REALMS_PARTNERS_ROLES_0=partner-user
```

Mail is enabled by setting `SPRING_MAIL_HOST` and related `SPRING_MAIL_*` variables. `MAIL_FROM`
sets the optional sender address. API docs and Swagger UI are disabled by default; enable them with:

```env
SPRINGDOC_API_DOCS_ENABLED=true
SPRINGDOC_SWAGGER_UI_ENABLED=true
```

## Keycloak setup

- Use the `master` realm or set `KEYCLOAK_REALM`.
- Create a confidential client named `invites-keycloak` or set `KEYCLOAK_CLIENT_ID`.
- Enable Standard Flow and service account.
- Set redirect URI to `<app-base-url>/login/oauth2/code/keycloak`.
- Set Web Origins to `<app-base-url>`.
- Copy the client secret to `KEYCLOAK_CLIENT_SECRET`.
- Create realm role `invite-admin` or set `KEYCLOAK_REQUIRED_ROLE`.
- Grant `invite-admin` to users who should access the admin UI.
- Include realm roles in the ID token via the built-in `roles` client scope or a
  `realm_access.roles` mapper.
- Grant the service account `manage-users`, `view-realm`, and `manage-realm` realm-management roles.

Missing service-account roles result in 403 errors when listing roles or creating users.

## Invite flow

- `GET /invite/{realm}/{token}` validates the token and renders a confirmation page.
- `POST /invite/{realm}/{token}` redeems the invite, creates the user, assigns realm roles, sends
  the required-actions email, marks the invite as used, and redirects to `/invite/success`.
- `POST` requires a valid CSRF token and a one-time confirmation challenge from the latest `GET`
  page in the current browser session.
- Confirmation challenges expire after 10 minutes and are stored in the server-side HTTP session.
  For multi-instance deployments, use sticky sessions or shared session state.
- If provisioning fails after user creation, the service tries to delete the new Keycloak user. A
  Keycloak 4xx response (including 429) revokes the invite. A 5xx response leaves it retryable.

## Routes

- `/` redirects to `/admin/invite`.
- `/admin/invite/**` is the authenticated admin UI.
- `/invite/{realm}/{token}` is the public invite page and redeem endpoint.
- `/invite/success` is the public success page after successful redemption.
- `/actuator/health` and `/actuator/prometheus` are public; other actuator endpoints require the
  admin role.

Reverse proxies must send `Host`, `X-Forwarded-Proto`, `X-Forwarded-Port`, and `X-Forwarded-For`
because the app uses forwarded headers for OAuth redirects.

## Development

Requires Make, Bun, `lefthook`, `actionlint`, `shellcheck`, and `cog`.

```bash
lefthook install
make check
```

Run `make check-fix` to apply supported fixes before the full check. For static checks only, use
`make check-static` or `make check-static-fix`.

For Docker, copy `.env.example.docker` to `.env` if needed and configure Keycloak and the database
before starting the stack. Run `make run-docker-rebuild` to build the Linux AMD64 image and start
Compose. `make run-docker` reuses the local image. Run `make build-image` to rebuild
`hu553in/invites-keycloak:local` separately or `make stop-docker` to stop the stack.

## Deployment

CI publishes `ghcr.io/hu553in/invites-keycloak`:

- `sha-*` on pushes to `main`, plus `latest` if the commit is still the head of `main`
- the Git tag on version tags such as `v1.2.3` or `v1.2.3-rc.1` (maximum 128 characters, no build
  metadata)

Manual CI runs check the image by default. Set `publish` when dispatching CI on `main` or a version
tag to publish the image. A publishing run on a tag also creates a GitHub release. Tags such as
`v1.2.3-rc.1` create prereleases.

The `sha-*` tag identifies the source commit; rebuilding that commit can replace the tagged image.
Pin the image by its `@sha256:...` digest when an immutable reference is required. Images are pushed
only after passing the blocking Trivy scan.

For releases, CI uses the tag without the leading `v` as the version in the JAR and image metadata.
Other builds default to `SNAPSHOT`.

Install a version of [Node.js](https://github.com/release-it/release-it/blob/main/package.json) that
`release-it` supports. Run a release helper from a clean `main` checkout tracking `origin/main`.
`release-it` runs `make check`, tags the current commit, and runs `git push --follow-tags`. This
also pushes any local commits on `main`, which must have verified signatures. You need permission to
create `v*` tags. The tag starts the publishing workflow.

```bash
make release-patch
```

Use `make release-minor` or `make release-major` instead for a larger version change.

Deployment steps:

1. Provision `.env` with Keycloak, invite, mail, and database settings.
2. Point `compose.yaml` or an override file at the desired image tag.
3. Run:
   ```bash
   docker compose pull && docker compose up -d --wait
   ```
4. Verify `/actuator/health`.

## Tech stack

- Java, Kotlin, Gradle, Spring Boot
- PostgreSQL, Flyway, Spring Data JPA
- Spring Security OAuth2 Client, Thymeleaf
- WebClient, Micrometer, Prometheus, optional OTLP tracing
- Detekt, Kover, Testcontainers, WireMock

## License

[MIT](LICENSE)
