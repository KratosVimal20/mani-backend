package app.mani.api;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * All data SQL lives here. Every method takes the user id and only ever touches that user's rows.
 * Wallets, categories and transactions are real columns; budgets, schedules and goals are JSON documents.
 */
@Repository
@DependsOn("migrations")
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

  public Map<String, Object> load(String uid) {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("rev", rev(uid)); // read first: anything added while the rest loads counts as not seen yet
    List<Map<String, Object>> settings = jdbc.query("select data from setting where user_id = ?", (rs, i) -> parse(rs.getString(1)), uid);
    s.put("settings", settings.isEmpty() ? new LinkedHashMap<>() : settings.get(0));
    s.put("wallets", wallets(uid));
    s.put("categories", categories(uid));
    s.put("txs", transactions(uid, null, null, null, null, 0));
    s.put("budgets", docs(uid, "budget"));
    s.put("recurring", docs(uid, "recurring"));
    s.put("goals", docs(uid, "goal"));
    return s;
  }

  /**
   * Replaces all of this user's data with the given state, atomically. The web app sends the "rev" it last loaded; transactions
   * that an AI app added or changed after that are kept and sent back, because an open tab would otherwise wipe them out.
   * The same goes for how someone chose to catch up on a goal's plan ("answers").
   */
  @Transactional
  public Map<String, Object> replace(String uid, Map<String, Object> s) {
    startWriting(uid);
    long seen = s.get("rev") instanceof Number n ? n.longValue() : 0, now = rev(uid);
    Map<String, Long> revs = new HashMap<>();
    jdbc.query("select id, rev from tx where user_id = ? and rev > 0", rs -> { revs.put(rs.getString(1), rs.getLong(2)); }, uid);
    Set<Object> walletIds = list(s.get("wallets")).stream().map(w -> w.get("id")).collect(Collectors.toSet());
    List<Map<String, Object>> kept = revs.entrySet().stream().filter(e -> e.getValue() > seen).map(e -> transaction(uid, e.getKey()))
        .filter(t -> walletIds.contains(t.get("walletId")) && (t.get("toWalletId") == null || walletIds.contains(t.get("toWalletId")))).toList();
    Set<Object> keptIds = kept.stream().map(t -> t.get("id")).collect(Collectors.toSet());
    Map<Object, Map<String, Object>> before = docs(uid, "goal").stream().collect(Collectors.toMap(g -> str(g.get("id")), g -> g, (x, y) -> y));
    List<Map<String, Object>> goals = new ArrayList<>(), answers = new ArrayList<>();
    for (Map<String, Object> g : list(s.get("goals"))) {
      Map<String, Object> merged = withAnswers(g, before.get(str(g.get("id"))));
      goals.add(merged);
      if (merged != g) answers.add(Map.of("id", str(g.get("id")), "catchUps", ((Map<?, ?>) merged.get("plan")).get("catchUps")));
    }
    for (String t : List.of("tx", "wallet", "category", "doc", "setting")) jdbc.update("delete from " + t + " where user_id = ?", uid);

    int pos = 0;
    for (Map<String, Object> w : list(s.get("wallets")))
      jdbc.update("insert into wallet (user_id, id, name, currency, start_balance, color, icon, pos) values (?,?,?,?,?,?,?,?)",
          uid, str(w.get("id")), str(w.get("name")), str(w.get("currency")), num(w.get("start")), str(w.get("color")), str(w.get("icon")), pos++);
    pos = 0;
    for (Map<String, Object> c : list(s.get("categories")))
      jdbc.update("insert into category (user_id, id, name, type, icon, color, pos) values (?,?,?,?,?,?,?)",
          uid, str(c.get("id")), str(c.get("name")), str(c.get("type")), str(c.get("icon")), str(c.get("color")), pos++);
    for (Map<String, Object> t : list(s.get("txs"))) if (!keptIds.contains(t.get("id"))) insertTx(uid, t, revs.getOrDefault(str(t.get("id")), 0L));
    for (Map<String, Object> t : kept) insertTx(uid, t, revs.get(str(t.get("id"))));
    putDocs(uid, "budget", list(s.get("budgets")));
    putDocs(uid, "recurring", list(s.get("recurring")));
    putDocs(uid, "goal", goals);
    Object settings = s.get("settings");
    jdbc.update("insert into setting (user_id, data) values (?, ?::jsonb)", uid, json.writeValueAsString(settings == null ? Map.of() : settings));
    return Map.of("status", "saved", "rev", now, "kept", kept, "answers", answers);
  }

  /** The goal as sent, with the catch-up answers that only the saved one has. For the same day, the newest answer wins. The same object if nothing was missing. */
  static Map<String, Object> withAnswers(Map<String, Object> sent, Map<String, Object> saved) {
    if (saved == null || !(sent.get("plan") instanceof Map<?, ?> plan) || !(saved.get("plan") instanceof Map<?, ?> old) || !Objects.equals(plan.get("start"), old.get("start"))) return sent;
    Map<String, Map<?, ?>> byDay = new TreeMap<>();
    for (Object x : plan.get("catchUps") instanceof List<?> l ? l : List.of()) if (x instanceof Map<?, ?> m) byDay.put(str(m.get("on")), m);
    boolean added = false;
    for (Object x : old.get("catchUps") instanceof List<?> l ? l : List.of()) {
      if (!(x instanceof Map<?, ?> m)) continue;
      Map<?, ?> mine = byDay.get(str(m.get("on")));
      if (mine != null && num(mine.get("at")).compareTo(num(m.get("at"))) >= 0) continue;
      byDay.put(str(m.get("on")), m);
      added = true;
    }
    if (!added) return sent;
    Map<String, Object> out = new LinkedHashMap<>(sent), p = new LinkedHashMap<>();
    plan.forEach((k, v) -> p.put(str(k), v));
    p.put("catchUps", new ArrayList<>(byDay.values()));
    out.put("plan", p);
    return out;
  }

  private long rev(String uid) {
    return jdbc.query("select rev from account_rev where user_id = ?", rs -> rs.next() ? rs.getLong(1) : 0L, uid);
  }

  @Transactional
  public void erase(String uid) {
    for (String t : List.of("tx", "wallet", "category", "doc", "setting")) jdbc.update("delete from " + t + " where user_id = ?", uid);
  }

  /** For an account "u" in neon_auth."user" that may be used: not banned, and not deleted by its owner. */
  public static final String ACTIVE = "u.banned is not true and not exists (select 1 from account_rev d where d.user_id = u.id::text and d.deleted_at is not null)";

  public boolean active(String uid) {
    Integer n = jdbc.queryForObject("select count(*) from neon_auth.\"user\" u where u.id::text = ? and " + ACTIVE, Integer.class, uid);
    return n != null && n > 0;
  }

  public boolean deleted(String uid) {
    Integer n = jdbc.queryForObject("select count(*) from account_rev where user_id = ? and deleted_at is not null", Integer.class, uid);
    return n != null && n > 0;
  }

  /** Locks everyone out, including connected apps, but keeps the data so the account can be restored until Eraser removes it. */
  @Transactional
  public void deleteAccount(String uid) {
    jdbc.query("select pg_advisory_xact_lock(hashtext(?))", rs -> { }, uid);
    jdbc.update("insert into account_rev (user_id, rev, deleted_at) values (?, 0, now()) on conflict (user_id) do update set deleted_at = now()", uid);
    for (String t : List.of("mcp_grant", "push_sub")) jdbc.update("delete from " + t + " where user_id = ?", uid);
  }

  private static final String LONG_DELETED = "deleted_at < now() - make_interval(days => ?)";

  public List<String> deletedBefore(int days) {
    return jdbc.queryForList("select user_id from account_rev where " + LONG_DELETED, String.class, days);
  }

  /** Removes the account and everything in it, all or nothing. There is no way back. False if it was restored in the meantime. */
  @Transactional
  public boolean eraseForGood(String uid, int days) {
    jdbc.query("select pg_advisory_xact_lock(hashtext(?))", rs -> { }, uid);
    if (jdbc.queryForList("select user_id from account_rev where user_id = ? and " + LONG_DELETED + " for update", String.class, uid, days).isEmpty()) return false;
    erase(uid);
    for (String t : List.of("mcp_grant", "push_sub", "account_rev")) jdbc.update("delete from " + t + " where user_id = ?", uid);
    jdbc.update("delete from neon_auth.verification where value = ?", uid); // unused password reset links
    jdbc.update("delete from neon_auth.\"user\" where id::text = ?", uid); // takes the password, sessions and Google link with it
    return true;
  }

  /* ---------------- reads ---------------- */

  public List<Map<String, Object>> wallets(String uid) {
    return jdbc.query("select id, name, currency, start_balance, color, icon from wallet where user_id = ? order by pos, name", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getString("id"));
      m.put("name", rs.getString("name"));
      m.put("currency", rs.getString("currency"));
      m.put("start", rs.getBigDecimal("start_balance"));
      m.put("color", rs.getString("color"));
      m.put("icon", rs.getString("icon"));
      return m;
    }, uid);
  }

  public List<Map<String, Object>> categories(String uid) {
    return jdbc.query("select id, name, type, icon, color from category where user_id = ? order by pos, name", (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getString("id"));
      m.put("name", rs.getString("name"));
      m.put("type", rs.getString("type"));
      m.put("icon", rs.getString("icon"));
      m.put("color", rs.getString("color"));
      return m;
    }, uid);
  }

  /** Newest first. Any filter may be null; limit 0 means no limit. Dates are ISO yyyy-mm-dd. */
  public List<Map<String, Object>> transactions(String uid, String from, String to, String walletId, String type, int limit) {
    StringBuilder sql = new StringBuilder("select * from tx where user_id = ?");
    List<Object> args = new ArrayList<>();
    args.add(uid);
    if (from != null) { sql.append(" and date >= ?"); args.add(Date.valueOf(from)); }
    if (to != null) { sql.append(" and date <= ?"); args.add(Date.valueOf(to)); }
    if (walletId != null) { sql.append(" and (wallet_id = ? or to_wallet_id = ?)"); args.add(walletId); args.add(walletId); }
    if (type != null) { sql.append(" and type = ?"); args.add(type); }
    sql.append(" order by date desc, created_at desc, id desc");
    if (limit > 0) { sql.append(" limit ?"); args.add(limit); }
    return jdbc.query(sql.toString(), this::txRow, args.toArray());
  }

  public Map<String, Object> transaction(String uid, String id) {
    List<Map<String, Object>> found = jdbc.query("select * from tx where user_id = ? and id = ?", this::txRow, uid, id);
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

  /** Inserts or updates one of this user's transactions and returns it. */
  @Transactional
  public Map<String, Object> saveTx(String uid, Map<String, Object> t) {
    startWriting(uid);
    Long rev = jdbc.queryForObject("insert into account_rev (user_id, rev) values (?, 1) on conflict (user_id) do update set rev = account_rev.rev + 1 returning rev", Long.class, uid);
    String id = str(t.get("id"));
    // Same shape as the web app's ids, which sort by creation time.
    if (id == null || id.isBlank()) { id = Long.toString(System.currentTimeMillis(), 36) + "00" + UUID.randomUUID().toString().substring(0, 5); t.put("id", id); }
    jdbc.update("delete from tx where user_id = ? and id = ?", uid, id);
    insertTx(uid, t, rev);
    return transaction(uid, id);
  }

  /** Saves how the person wants to catch up on what they missed of this goal's plan; by = null spreads it. Nothing else of the goal changes. */
  @Transactional
  public void saveCatchUp(String uid, String goalId, LocalDate today, LocalDate by) {
    startWriting(uid);
    Map<String, Object> goal = docs(uid, "goal").stream().filter(g -> goalId.equals(str(g.get("id"))) && g.get("plan") instanceof Map).findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "This goal has no plan any more."));
    jdbc.update("update doc set data = ?::jsonb where user_id = ? and kind = 'goal' and id = ?", json.writeValueAsString(Plan.answered(goal, today, by)), uid, goalId);
  }

  public boolean deleteTx(String uid, String id) {
    return jdbc.update("delete from tx where user_id = ? and id = ?", uid, id) > 0;
  }

  /* ---------------- helpers ---------------- */

  /** One write at a time per person. A save that was still waiting when the account got deleted must not change it. */
  private void startWriting(String uid) {
    jdbc.query("select pg_advisory_xact_lock(hashtext(?))", rs -> { }, uid);
    if (!active(uid)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "this account no longer exists");
  }

  private void insertTx(String uid, Map<String, Object> t, long rev) {
    Object labels = t.get("labels");
    jdbc.update("insert into tx (user_id, id, type, wallet_id, category_id, amount, date, note, labels, to_wallet_id, to_amount, rev) values (?,?,?,?,?,?,?,?,?::jsonb,?,?,?)",
        uid, str(t.get("id")), str(t.get("type")), str(t.get("walletId")), blankToNull(str(t.get("catId"))), num(t.get("amount")),
        Date.valueOf(str(t.get("date"))), t.get("note") == null ? "" : str(t.get("note")),
        json.writeValueAsString(labels == null ? List.of() : labels),
        blankToNull(str(t.get("toWalletId"))), t.get("toAmount") == null ? null : num(t.get("toAmount")), rev);
  }

  private List<Map<String, Object>> docs(String uid, String kind) {
    return jdbc.query("select data from doc where user_id = ? and kind = ? order by pos", (rs, i) -> parse(rs.getString(1)), uid, kind);
  }

  private void putDocs(String uid, String kind, List<Map<String, Object>> items) {
    int pos = 0;
    for (Map<String, Object> d : items)
      jdbc.update("insert into doc (user_id, kind, id, pos, data) values (?,?,?,?,?::jsonb)", uid, kind, str(d.get("id")), pos++, json.writeValueAsString(d));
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
