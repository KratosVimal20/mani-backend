-- MANI schema for a fresh database. Safe to run on every start.
-- Databases created by the single-user version are upgraded by Migrations.java (user_id columns, indexes).

-- Accounts are not here: Neon Auth keeps them in the neon_auth schema, and user_id below is its user id.

create table if not exists wallet (
  user_id       text not null default 'legacy',
  id            text not null,
  name          text not null,
  currency      text not null,
  start_balance numeric(18,4) not null default 0,
  color         text,
  icon          text,
  pos           int not null default 0,
  primary key (user_id, id)
);

create table if not exists category (
  user_id text not null default 'legacy',
  id      text not null,
  name    text not null,
  type    text not null check (type in ('income','expense')),
  icon    text,
  color   text,
  pos     int not null default 0,
  primary key (user_id, id)
);

create table if not exists tx (
  user_id      text not null default 'legacy',
  id           text not null,
  type         text not null check (type in ('income','expense','transfer')),
  wallet_id    text not null,
  category_id  text,
  amount       numeric(18,4) not null check (amount > 0),
  date         date not null,
  note         text not null default '',
  labels       jsonb not null default '[]'::jsonb,
  to_wallet_id text,
  to_amount    numeric(18,4),
  created_at   timestamptz not null default now(),
  primary key (user_id, id)
);

-- Budgets, recurring schedules and saving goals keep their app-defined shape as JSON.
create table if not exists doc (
  user_id text not null default 'legacy',
  kind    text not null check (kind in ('budget','recurring','goal')),
  id      text not null,
  pos     int not null default 0,
  data    jsonb not null,
  primary key (user_id, kind, id)
);

create table if not exists setting (
  user_id text primary key default 'legacy',
  data    jsonb not null
);

-- Counts changes made outside the web app (by Claude). The web app saves everything at once, so the server uses
-- this to notice transactions an open tab has not seen yet, and keeps them.
create table if not exists account_rev (
  user_id text primary key,
  rev     bigint not null
);
alter table tx add column if not exists rev bigint not null default 0;
-- Set when the person deleted their account: nobody can log in to it. Set it back to null to restore the account. After 30 days, Eraser.java removes everything for good.
alter table account_rev add column if not exists deleted_at timestamptz;

-- One row per app (such as Claude) that a person allowed to use their account. Deleting the row cuts it off at once.
create table if not exists mcp_grant (
  id          text primary key,
  user_id     text not null,
  client_hash text not null,
  client_name text not null,
  token_hash  text not null,
  prev_hash   text,
  rotated_at  timestamptz not null default now(),
  created_at  timestamptz not null default now(),
  last_used   timestamptz not null default now()
);
create index if not exists mcp_grant_user_idx on mcp_grant (user_id);

-- Phones and browsers that want bill reminders. last_day: the last day (in the person's time zone) a reminder was sent.
create table if not exists push_sub (
  endpoint   text primary key,
  user_id    text not null,
  p256dh     text not null,
  auth       text not null,
  last_day   date,
  created_at timestamptz not null default now()
);
create index if not exists push_sub_user_idx on push_sub (user_id);
-- The key pair that identifies this server to the push services. Made by itself on first use; it gives no access to any data.
create table if not exists push_key (
  id          int primary key check (id = 1),
  private_key text not null,
  public_key  text not null
);
