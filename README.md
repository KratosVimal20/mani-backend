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

Accounts are held by [Neon Auth](https://neon.com/docs/auth/overview) (managed Better Auth) in the `neon_auth` schema. `neon.ts` declares `auth: true`; `neon deploy` turns it on and writes `NEON_AUTH_BASE_URL` to `.env.local`. This API calls Neon Auth on the browser's behalf, so the web app never depends on third-party cookies.

`POST /api/auth/register` and `POST /api/auth/login` return `{ "token", "user": { "id", "email", "name" } }`. Send the token on every other call as `Authorization: Bearer <token>`. Tokens last `MANI_TOKEN_DAYS` days and stop working as soon as the account is deleted or banned.

**Deleted accounts** are only marked: `account_rev.deleted_at` is set, nobody can log in and connected apps are cut off, but the data stays for 30 days. To restore one in that time: `update account_rev set deleted_at = null where user_id = '<id>'`. The email cannot be used for a new account meanwhile. After 30 days, `Eraser.java` removes the account and everything in it for good; it looks once an hour. If someone asks to be erased sooner, set `deleted_at` to 31 days ago and the next round does it. The privacy policy in the web app names the same 30 days.

**Google:** the browser visits `GET /api/auth/google?state=<random>`; after Google, the API redirects to `<MANI_APP_URL>/#/google?token=...&state=...`. Put your own Google client in Neon Auth, and trust the API's address too: `neon neon-auth domain add https://your-api`. `MANI_REGISTRATION_OPEN=false` does not stop new Google accounts.

**Forgot password:** `POST /api/auth/forgot` makes Neon Auth email a reset link that returns to `<MANI_APP_URL>/?reset=1&token=...`; `POST /api/auth/reset` with `{ "token", "password" }` sets the new password.

Before going live, trust the web app's address: `neon neon-auth domain add https://your-app`. Neon's shared email sender is meant for getting started; for production set up custom SMTP in the Neon console.

## MCP server (use MANI from an AI app)

`/mcp` lets an AI app such as Claude, ChatGPT or Gemini look things up (including what a goal's plan asks for today), add transactions and correct them, and save how the person wants to catch up on a plan. It cannot delete. It is part of this API, so there is nothing extra to host.

When it connects, the AI is told to work only with the person's data. If MANI cannot do something, it says so and gives the contact address (`MANI_CONTACT_EMAIL`), and it leaves MANI's code alone. That is guidance, not a lock: what keeps an AI out of the code is not giving it access to the repositories.

In the AI app, add a custom connector (or "MCP server") with the address `https://your-api/mcp`. The app registers itself and sends the person to the web app, where they log in and press Allow. It then holds a pass (1 hour, renewed while in use) that works only on `/mcp` and only for that person's data. The web app lists connected apps under Settings and can disconnect them.

How the parts fit: `OAuthController` (sign-in steps), `McpAuth` (passes), `McpController` (protocol), `McpTools` (what an AI app can do), `Plan` (today's target; the same calculation as `core/plan.ts` in the web app, so change both together). `AiApps` decides who may ask: any app with an `https://` return address, and programs on the person's own computer. An app can call itself anything, so only Claude, ChatGPT, Gemini and Cursor are shown by name, recognised by their return address. Any other app is shown by its web address, with a warning.

The web app saves its whole state at once, so `GET /api/state` returns a `rev` that `PUT` sends back. Transactions an AI app changed after that are kept and returned as `kept`. How someone chose to catch up on a plan is combined too, newest answer first, and returned as `answers`.

## Bill reminders

A phone or browser that turns on reminders gets one notification from 9:00 its owner's time when a repeating payment is due today or tomorrow. `Reminders` looks once an hour (more often would keep the free database awake) and `WebPush` encrypts and sends. The server's push keys are made on first use and kept in `push_key`; there is nothing to set up. iPhones only allow this for apps on the home screen.

## Endpoints

| Endpoint | Purpose |
|---|---|
| `GET /api/health` | Says the API is up (open). On Render the API visits it every 10 minutes to stay awake, so it must not use the database |
| `POST /api/auth/register`, `POST /api/auth/login` | Create an account / log in (open) |
| `POST /api/auth/forgot`, `POST /api/auth/reset` | Email a password reset link / set a new password with it (open) |
| `GET /api/auth/me` | The logged-in user |
| `GET /api/push` | The key browsers need to subscribe |
| `POST /api/push` | Turn on reminders for a device: the browser's subscription, plus `hello: true` for a first notification |
| `POST /api/push/off` | Turn them off: `{ "endpoint" }` |
| `POST /api/auth/delete` | Close the logged-in user's account. Needs `{ "email" }` to match. The data is erased after 30 days |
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
| `NEON_AUTH_BASE_URL` | **Required.** Address of the branch's Neon Auth service |
| `MANI_APP_URL` | Address of the web app, used as the trusted origin and for reset links (default `http://localhost:4200`) |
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
