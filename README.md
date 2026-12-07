# MANI API

Spring Boot 4 / Java 21 REST API for the MANI money manager. It stores everything in a [Neon](https://neon.com) Postgres database. The Angular frontend lives in a separate repository (`money-manager`, folder `mani-angular`).

> **Status:** single user, no login yet. Set `MANI_API_KEY` before exposing it publicly.

## Run it

Requires JDK 21 and a Neon project.

1. `neon init` in this folder links the Neon project and writes `DATABASE_URL` and `DATABASE_URL_UNPOOLED` to `.env.local` (git ignores it).
2. Start the API:

```powershell
.\mvnw.cmd spring-boot:run      # http://localhost:8080/api/health
```

The tables are created on start (`src/main/resources/schema.sql`).

## Endpoints

| Endpoint | Purpose |
|---|---|
| `GET /api/health` | Checks the database connection |
| `GET /api/state`, `PUT /api/state` | The whole app data (what the Angular app syncs). `PUT` replaces everything and refuses an empty wallet list |
| `DELETE /api/state?confirm=erase` | Erase all data |
| `GET /api/transactions` | List, newest first. Filters: `from`, `to`, `walletId`, `type`, `limit` |
| `POST /api/transactions`, `GET/PUT/DELETE /api/transactions/{id}` | One transaction at a time (for the chat assistant) |
| `GET /api/wallets`, `GET /api/categories` | Lookups |

A transaction looks like `{ "type": "expense", "walletId": "…", "catId": "…", "amount": 12.5, "date": "2026-12-07", "note": "", "labels": [] }`. Transfers use `toWalletId` and `toAmount` instead of `catId`.

## Configuration

| Variable | Meaning |
|---|---|
| `DATABASE_URL_UNPOOLED` / `DATABASE_URL` | Neon connection string (the unpooled one is preferred) |
| `MANI_CORS_ORIGINS` | Comma separated browser origins allowed to call the API (default: `http://localhost:4200,http://localhost:4201`) |
| `MANI_API_KEY` | Optional shared secret; when set, clients must send it as the `X-API-Key` header |
| `PORT` | HTTP port (default 8080) |

## Layout

```
src/main/java/app/mani/api/
  ApiController.java        REST endpoints and error handling
  StateRepository.java      All SQL (JdbcTemplate)
  config/DataSourceConfig   Builds the Neon connection from DATABASE_URL
  config/WebConfig          CORS and the optional API key filter
src/main/resources/
  schema.sql                Tables (wallet, category, tx, doc, setting)
neon.ts                     Neon project config
```

Wallets, categories and transactions are real columns. Budgets, schedules and saving goals are stored as JSON documents (`doc`).

## Roadmap

- Login (per-user data)
- Telegram / WhatsApp assistant that records spending through `POST /api/transactions`
- Deploy to Render
