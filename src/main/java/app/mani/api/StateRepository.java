package app.mani.api;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** All SQL lives here. Wallets, categories and transactions are real columns; budgets, schedules and goals are JSON documents. */
@Repository
public class StateRepository {
  private static final TypeReference<List<Object>> LIST = new TypeReference<>() {};
  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

  private final JdbcTemplate jdbc;
  private final JsonMapper json;

  public StateRepository(JdbcTemplate jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /* ---------------- whole app state (what the Angular store holds) ---------------- */

  public Map<String, Object> load() {
    Map<String, Object> s = new LinkedHashMap<>();
    List<Map<String, Object>> settings = jdbc.query("select data from setting where id = 1", (rs, i) -> parse(rs.getString(1)));
    s.put("settings", settings.isEmpty() ? new LinkedHashMap<>() : settings.get(0));
    s.put("wallets", wallets());
    s.put("categories", categories());
    s.put("txs", transactions(null, null, null, null, 0));
    s.put("budgets", docs("budget"));
    s.put("recurring", docs("recurring"));
    s.put("goals", docs("goal"));
    return s;
  }

  /** Replaces everything with the given state, atomically. */
  @Transactional
  public void replace(Map<String, Object> s) {
    jdbc.query("select pg_advisory_xact_lock(4242)", rs -> { }); // concurrent saves queue up instead of colliding
    jdbc.update("delete from tx");
    jdbc.update("delete from wallet");
    jdbc.update("delete from category");
    jdbc.update("delete from doc");
    jdbc.update("delete from setting");

    int pos = 0;
    for (Map<String, Object> w : list(s.get("wallets")))
      jdbc.update("insert into wallet (id, name, currency, start_balance, color, icon, pos) values (?,?,?,?,?,?,?)",
          str(w.get("id")), str(w.get("name")), str(w.get("currency")), num(w.get("start")), str(w.get("color")), str(w.get("icon")), pos++);
    pos = 0;
    for (Map<String, Object> c : list(s.get("categories")))
      jdbc.update("insert into category (id, name, type, icon, color, pos) values (?,?,?,?,?,?)",
          str(c.get("id")), str(c.get("name")), str(c.get("type")), str(c.get("icon")), str(c.get("color")), pos++);
    for (Map<String, Object> t : list(s.get("txs"))) insertTx(t);
    putDocs("budget", list(s.get("budgets")));
    putDocs("recurring", list(s.get("recurring")));
    putDocs("goal", list(s.get("goals")));
    Object settings = s.get("settings");
    jdbc.update("insert into setting (id, data) values (1, ?::jsonb)", json.writeValueAsString(settings == null ? Map.of() : settings));
  }

  @Transactional
  public void erase() {
    for (String t : List.of("tx", "wallet", "category", "doc", "setting")) jdbc.update("delete from " + t);
  }

  /* ---------------- reads ---------------- */

  public List<Map<String, Object>> wallets() {
    return jdbc.query("select id, name, currency, start_balance, color, icon from wallet order by pos, name", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getString("id"));
      m.put("name", rs.getString("name"));
      m.put("currency", rs.getString("currency"));
      m.put("start", rs.getBigDecimal("start_balance"));
      m.put("color", rs.getString("color"));
      m.put("icon", rs.getString("icon"));
      return m;
    });
  }

  public List<Map<String, Object>> categories() {
    return jdbc.query("select id, name, type, icon, color from category order by pos, name", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getString("id"));
      m.put("name", rs.getString("name"));
      m.put("type", rs.getString("type"));
      m.put("icon", rs.getString("icon"));
      m.put("color", rs.getString("color"));
      return m;
    });
  }

  /** Newest first. Any filter may be null; limit 0 means no limit. Dates are ISO yyyy-mm-dd. */
  public List<Map<String, Object>> transactions(String from, String to, String walletId, String type, int limit) {
    StringBuilder sql = new StringBuilder("select * from tx where 1=1");
    List<Object> args = new ArrayList<>();
    if (from != null) { sql.append(" and date >= ?"); args.add(Date.valueOf(from)); }
    if (to != null) { sql.append(" and date <= ?"); args.add(Date.valueOf(to)); }
    if (walletId != null) { sql.append(" and (wallet_id = ? or to_wallet_id = ?)"); args.add(walletId); args.add(walletId); }
    if (type != null) { sql.append(" and type = ?"); args.add(type); }
    sql.append(" order by date desc, created_at desc, id desc");
    if (limit > 0) { sql.append(" limit ?"); args.add(limit); }
    return jdbc.query(sql.toString(), this::txRow, args.toArray());
  }

  public Map<String, Object> transaction(String id) {
    List<Map<String, Object>> found = jdbc.query("select * from tx where id = ?", this::txRow, id);
    return found.isEmpty() ? null : found.get(0);
  }

  private Map<String, Object> txRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", rs.getString("id"));
    m.put("type", rs.getString("type"));
    m.put("walletId", rs.getString("wallet_id"));
    if (rs.getString("category_id") != null) m.put("catId", rs.getString("category_id"));
    m.put("amount", rs.getBigDecimal("amount"));
    m.put("date", rs.getDate("date").toString());
    m.put("note", rs.getString("note"));
    m.put("labels", json.readValue(rs.getString("labels"), LIST));
    if (rs.getString("to_wallet_id") != null) {
      m.put("toWalletId", rs.getString("to_wallet_id"));
      m.put("toAmount", rs.getBigDecimal("to_amount"));
    }
    return m;
  }

  /* ---------------- single transaction writes (used by the assistant and API clients) ---------------- */

  /** Inserts or updates one transaction and returns it. */
  @Transactional
  public Map<String, Object> saveTx(Map<String, Object> t) {
    String id = str(t.get("id"));
    if (id == null || id.isBlank()) { id = UUID.randomUUID().toString().replace("-", "").substring(0, 12); t.put("id", id); }
    jdbc.update("delete from tx where id = ?", id);
    insertTx(t);
    return transaction(id);
  }

  public boolean deleteTx(String id) {
    return jdbc.update("delete from tx where id = ?", id) > 0;
  }

  /* ---------------- helpers ---------------- */

  private void insertTx(Map<String, Object> t) {
    Object labels = t.get("labels");
    jdbc.update("insert into tx (id, type, wallet_id, category_id, amount, date, note, labels, to_wallet_id, to_amount) values (?,?,?,?,?,?,?,?::jsonb,?,?)",
        str(t.get("id")), str(t.get("type")), str(t.get("walletId")), blankToNull(str(t.get("catId"))), num(t.get("amount")),
        Date.valueOf(str(t.get("date"))), t.get("note") == null ? "" : str(t.get("note")),
        json.writeValueAsString(labels == null ? List.of() : labels),
        blankToNull(str(t.get("toWalletId"))), t.get("toAmount") == null ? null : num(t.get("toAmount")));
  }

  private List<Map<String, Object>> docs(String kind) {
    return jdbc.query("select data from doc where kind = ? order by pos", (rs, i) -> parse(rs.getString(1)), kind);
  }

  private void putDocs(String kind, List<Map<String, Object>> items) {
    int pos = 0;
    for (Map<String, Object> d : items)
      jdbc.update("insert into doc (kind, id, pos, data) values (?,?,?,?::jsonb)", kind, str(d.get("id")), pos++, json.writeValueAsString(d));
  }

  private Map<String, Object> parse(String text) {
    return json.readValue(text, MAP);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> list(Object o) {
    return o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
  }

  private static String str(Object o) { return o == null ? null : String.valueOf(o); }
  private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }
  private static BigDecimal num(Object o) {
    if (o == null || String.valueOf(o).isBlank()) return BigDecimal.ZERO;
    return new BigDecimal(String.valueOf(o));
  }
}
