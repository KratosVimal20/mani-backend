-- MANI schema. Safe to run on every start.
-- Single user for now: no user column yet. Add user_id to every table when login is introduced.

create table if not exists wallet (
  id            text primary key,
  name          text not null,
  currency      text not null,
  start_balance numeric(18,4) not null default 0,
  color         text,
  icon          text,
  pos           int not null default 0
);

create table if not exists category (
  id    text primary key,
  name  text not null,
  type  text not null check (type in ('income','expense')),
  icon  text,
  color text,
  pos   int not null default 0
);

create table if not exists tx (
  id           text primary key,
  type         text not null check (type in ('income','expense','transfer')),
  wallet_id    text not null,
  category_id  text,
  amount       numeric(18,4) not null check (amount > 0),
  date         date not null,
  note         text not null default '',
  labels       jsonb not null default '[]'::jsonb,
  to_wallet_id text,
  to_amount    numeric(18,4),
  created_at   timestamptz not null default now()
);
create index if not exists tx_date_idx on tx (date desc);
create index if not exists tx_wallet_idx on tx (wallet_id);

-- Budgets, recurring schedules and saving goals keep their app-defined shape as JSON.
create table if not exists doc (
  kind text not null check (kind in ('budget','recurring','goal')),
  id   text not null,
  pos  int not null default 0,
  data jsonb not null,
  primary key (kind, id)
);

create table if not exists setting (
  id   int primary key check (id = 1),
  data jsonb not null
);
