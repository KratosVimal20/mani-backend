-- MANI schema for a fresh database. Safe to run on every start.
-- Databases created by the single-user version are upgraded by Migrations.java (user_id columns, indexes).

create table if not exists app_user (
  id            text primary key,
  email         text not null unique,
  name          text not null default '',
  password_hash text not null,
  created_at    timestamptz not null default now()
);

-- Password reset links: only a hash of the token is stored, so a leaked table cannot be used to reset anyone.
create table if not exists password_reset (
  token_hash text primary key,
  user_id    text not null,
  expires_at timestamptz not null,
  created_at timestamptz not null default now()
);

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
