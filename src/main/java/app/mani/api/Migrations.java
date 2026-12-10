package app.mani.api;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Upgrades a database created by the single-user version. Runs once at startup, after schema.sql, and does nothing
 * when the database is already up to date. Old rows are kept under the user id 'legacy'; the first account that
 * registers takes them over.
 */
@Component("migrations")
public class Migrations {

  public Migrations(JdbcTemplate jdbc) {
    for (String table : new String[] { "wallet", "category", "tx" }) addUserId(jdbc, table, "(user_id, id)");
    addUserId(jdbc, "doc", "(user_id, kind, id)");

    // setting used to hold a single row keyed by a constant id
    jdbc.execute("""
        do $$
        begin
          if exists (select 1 from information_schema.columns where table_schema = current_schema() and table_name = 'setting' and column_name = 'id') then
            alter table setting add column user_id text not null default 'legacy';
            alter table setting drop constraint setting_pkey;
            alter table setting drop column id;
            alter table setting add primary key (user_id);
          end if;
        end $$
        """);

    jdbc.execute("create index if not exists tx_user_date_idx on tx (user_id, date desc)");
    jdbc.execute("create index if not exists tx_user_wallet_idx on tx (user_id, wallet_id)");
  }

  private static void addUserId(JdbcTemplate jdbc, String table, String newKey) {
    Boolean missing = jdbc.queryForObject(
        "select not exists (select 1 from information_schema.columns where table_schema = current_schema() and table_name = ? and column_name = 'user_id')",
        Boolean.class, table);
    if (Boolean.TRUE.equals(missing)) {
      jdbc.execute("alter table " + table + " add column user_id text not null default 'legacy'");
      jdbc.execute("alter table " + table + " drop constraint " + table + "_pkey");
      jdbc.execute("alter table " + table + " add primary key " + newKey);
    }
  }
}
