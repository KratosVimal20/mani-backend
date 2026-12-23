# MANI API

Spring Boot 4 / Java 21 REST API for the MANI money manager. It stores everything in a [Neon](https://neon.com) Postgres database. The Angular frontend lives in a separate repository (`money-manager`, folder `mani-angular`).

Every person has their own account (email + password). All data is stored per user, and one user can never read or change another user's data.

## Run it

Requires JDK 21 and a Neon project.

1. `neon init` in this folder links the Neon project and writes `DATABASE_URL` and `DATABASE_URL_UNPOOLED` to `.env.local` (git ignores it).
2. Add a signing secret for login tokens to `.env.local` (at least 32 characters, keep it private):

```
MANI_JWT_SECRET=<a long random string>
```

3. Start the API:

```powershell
.\mvnw.cmd spring-boot:run      # http://localhost:8080/api/health
```

The tables are created on start (`src/main/resources/schema.sql`). Databases from the single-user version are upgraded automatically: the existing rows are kept under a `legacy` owner, and the **first account that registers inherits them**.

## Authentication

`POST /api/auth/register` and `POST /api/auth/login` return `{ "token": "…", "user": { "id", "email", "name" } }`. Send the token on every other call as `Authorization: Bearer <token>`. Tokens last `MANI_TOKEN_DAYS` days.

Passwords are 8 to 72 characters and are stored as BCrypt hashes. Login errors never say whether the email exists.

**Forgot password:** `POST /api/auth/forgot` with `{ "email" }` emails a reset link (`<MANI_APP_URL>/#/reset?token=…`). It always answers `{ "ok": true }`, so it can't be used to find out which emails have accounts, and it sends at most one email a minute per account. `POST /api/auth/reset` with `{ "token", "password" }` sets the new password. A link works once and for 30 minutes, and only a hash of its token is stored.

Emails are sent from a Gmail account through a small Google Apps Script (Render's free plan blocks SMTP). Follow the setup steps at the top of [`mail/gmail-relay.gs`](mail/gmail-relay.gs), then set `MANI_MAIL_SCRIPT_URL` and `MANI_MAIL_SCRIPT_SECRET`. Gmail limits a free account to about 100 recipients a day this way. Without the two settings nothing is sent and the link is written to the server log, which is enough for local work.

## Endpoints

| Endpoint | Purpose |
|---|---|
| `GET /api/health` | Checks the database connection (open) |
| `POST /api/auth/register`, `POST /api/auth/login` | Create an account / log in (open) |
| `POST /api/auth/forgot`, `POST /api/auth/reset` | Email a password reset link / set a new password with it (open) |
| `GET /api/auth/me` | The logged-in user |
| `GET /api/state`, `PUT /api/state` | The whole app data of the logged-in user (what the Angular app syncs). `PUT` replaces everything and refuses an empty wallet list |
| `DELETE /api/state?confirm=erase` | Erase the logged-in user's data |
| `GET /api/transactions` | List, newest first. Filters: `from`, `to`, `walletId`, `type`, `limit` |
| `POST /api/transactions`, `GET/PUT/DELETE /api/transactions/{id}` | One transaction at a time (for the chat assistant) |
| `GET /api/wallets`, `GET /api/categories` | Lookups |

A transaction looks like `{ "type": "expense", "walletId": "…", "catId": "…", "amount": 12.5, "date": "2026-12-07", "note": "", "labels": [] }`. Transfers use `toWalletId` and `toAmount` instead of `catId`.

## Configuration

| Variable | Meaning |
|---|---|
| `DATABASE_URL_UNPOOLED` / `DATABASE_URL` | Neon connection string (the unpooled one is preferred) |
| `MANI_JWT_SECRET` | **Required.** Secret that signs login tokens (32+ characters). Set it as an environment variable when you deploy |
| `MANI_TOKEN_DAYS` | How long a login lasts (default 30) |
| `MANI_APP_URL` | Address of the web app, used in reset links (default `http://localhost:4200`) |
| `MANI_MAIL_SCRIPT_URL`, `MANI_MAIL_SCRIPT_SECRET` | Gmail relay web app URL and its shared secret, for password reset emails |
| `MANI_REGISTRATION_OPEN` | `false` closes sign-ups once everyone has an account (default `true`) |
| `MANI_CORS_ORIGINS` | Comma separated browser origins allowed to call the API (default: `http://localhost:4200,http://localhost:4201`) |
| `PORT` | HTTP port (default 8080) |

## Layout

```
src/main/java/app/mani/api/
  ApiController.java        REST endpoints (scoped to the logged-in user)
  AuthController.java       Register, login, me
  ApiErrors.java            Error responses as { "error": "…" }
  StateRepository.java      All SQL (JdbcTemplate), every query filtered by user
  Migrations.java           Upgrades databases from the single-user version
  config/DataSourceConfig   Builds the Neon connection from DATABASE_URL
  config/SecurityConfig     JWT login, CORS, which endpoints are open
src/main/resources/
  schema.sql                Tables (app_user, wallet, category, tx, doc, setting)
neon.ts                     Neon project config
```

Wallets, categories and transactions are real columns. Budgets, schedules and saving goals are stored as JSON documents (`doc`).

## Roadmap

- Rate limiting on login
- Telegram / WhatsApp assistant that records spending through `POST /api/transactions`
- Deploy to Render
