package app.mani.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Bill reminders: one notification from 9 in the morning, the person's own time, when a repeating payment is due today or tomorrow. */
@RestController
@RequestMapping("/api/push")
public class Reminders {
  private static final Logger log = LoggerFactory.getLogger(Reminders.class);
  private static final int FROM = 9, UNTIL = 21, DEVICES = 10;
  private final JdbcTemplate jdbc;
  private final StateRepository repo;
  private final WebPush push;
  private final JsonMapper json;

  public Reminders(JdbcTemplate jdbc, StateRepository repo, WebPush push, JsonMapper json) {
    this.jdbc = jdbc;
    this.repo = repo;
    this.push = push;
    this.json = json;
  }

  /* ---------------- switching on and off ---------------- */

  @GetMapping
  Map<String, Object> key() { return Map.of("key", push.publicKey()); }

  record Device(String endpoint, Map<String, String> keys, Boolean hello) {}

  /** Remembers this phone or browser. With "hello", sends a first notification so the person sees that it works. */
  @PostMapping
  Map<String, Object> on(@AuthenticationPrincipal Jwt me, @RequestBody Device d) {
    String p256dh = d.keys() == null ? null : d.keys().get("p256dh"), auth = d.keys() == null ? null : d.keys().get("auth");
    if (d.endpoint() == null || p256dh == null || auth == null || !push.allowed(d.endpoint()) || !WebPush.validKeys(p256dh, auth))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "this browser's notifications are not supported");
    jdbc.update("""
        insert into push_sub (endpoint, user_id, p256dh, auth) values (?, ?, ?, ?)
        on conflict (endpoint) do update set last_day = case when push_sub.user_id = excluded.user_id then push_sub.last_day end,
          user_id = excluded.user_id, p256dh = excluded.p256dh, auth = excluded.auth""", d.endpoint(), me.getSubject(), p256dh, auth);
    jdbc.update("delete from push_sub where user_id = ? and endpoint not in (select endpoint from push_sub where user_id = ? order by created_at desc limit " + DEVICES + ")", me.getSubject(), me.getSubject());
    if (Boolean.TRUE.equals(d.hello()) && !send(d.endpoint(), p256dh, auth, "Reminders are on", "MANI will tell you the day before a bill is due, and on the day."))
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "the notification service did not accept the message. Try again.");
    return Map.of("status", "on");
  }

  @PostMapping("/off")
  Map<String, Object> off(@AuthenticationPrincipal Jwt me, @RequestBody Device d) {
    jdbc.update("delete from push_sub where user_id = ? and endpoint = ?", me.getSubject(), d.endpoint());
    return Map.of("status", "off");
  }

  /* ---------------- sending ---------------- */

  /** Hourly, not more often: every look wakes the database, and its free hours are limited. */
  @Scheduled(cron = "0 5 * * * *")
  void hourly() { run(Instant.now()); }

  void run(Instant now) {
    List<Map<String, Object>> subs = jdbc.queryForList("""
        select p.endpoint, p.user_id, p.p256dh, p.auth, p.last_day, s.data->>'tz' as tz
        from push_sub p join neon_auth."user" u on u.id::text = p.user_id left join setting s on s.user_id = p.user_id
        where u.banned is not true order by p.user_id""");
    String uid = null;
    List<String> lines = List.of();
    for (Map<String, Object> s : subs) {
      try {
        ZonedDateTime local = now.atZone(zone((String) s.get("tz")));
        LocalDate today = local.toLocalDate();
        if (local.getHour() < FROM || local.getHour() >= UNTIL || s.get("last_day") instanceof Date d && !d.toLocalDate().isBefore(today)) continue;
        if (!s.get("user_id").equals(uid)) { lines = due(repo.load((String) s.get("user_id")), today); uid = (String) s.get("user_id"); }
        // Marked first: better one reminder missed than the same one every hour. If another copy of the server was faster, it sends.
        if (jdbc.update("update push_sub set last_day = ? where endpoint = ? and (last_day is null or last_day < ?)", Date.valueOf(today), s.get("endpoint"), Date.valueOf(today)) == 0) continue;
        if (!lines.isEmpty()) send((String) s.get("endpoint"), (String) s.get("p256dh"), (String) s.get("auth"), lines.size() == 1 ? "Bill coming up" : lines.size() + " bills coming up", text(lines));
      } catch (RuntimeException e) {
        log.warn("A reminder could not be prepared: {}", e.toString()); // the others still get theirs
      }
    }
  }

  private boolean send(String endpoint, String p256dh, String auth, String title, String body) {
    try {
      Map<String, String> m = new LinkedHashMap<>();
      m.put("title", title);
      m.put("body", body);
      int status = push.send(endpoint, p256dh, auth, json.writeValueAsString(m));
      if (status / 100 == 2) return true;
      if (status == 404 || status == 410) jdbc.update("delete from push_sub where endpoint = ?", endpoint);
      else log.warn("The push service answered {}", status);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      log.warn("A notification could not be sent: {}", e.toString());
    }
    return false;
  }

  /** One line per payment due today or tomorrow. Daily ones are left out: nobody needs telling every day. */
  @SuppressWarnings("unchecked")
  static List<String> due(Map<String, Object> state, LocalDate today) {
    List<String> now = new ArrayList<>(), next = new ArrayList<>();
    for (Map<String, Object> r : (List<Map<String, Object>>) state.getOrDefault("recurring", List.of())) {
      if (!"expense".equals(r.get("type")) || Boolean.TRUE.equals(r.get("paused")) || "daily".equals(r.get("freq"))) continue;
      Map<String, Object> wallet = byId(state.get("wallets"), r.get("walletId")), cat = byId(state.get("categories"), r.get("catId"));
      if (wallet == null) continue; // the app does not add these either
      LocalDate d = LocalDate.parse(String.valueOf(r.get("next")));
      // The app moves the date on when it is opened, so it may lie behind.
      for (LocalDate base = r.get("base") == null ? d : LocalDate.parse(String.valueOf(r.get("base"))); d.isBefore(today); base = d) d = step(base, String.valueOf(r.get("freq")));
      String name = r.get("note") == null || String.valueOf(r.get("note")).isBlank() ? cat == null ? "Payment" : String.valueOf(cat.get("name")) : String.valueOf(r.get("note")).trim();
      String line = (name.length() > 60 ? name.substring(0, 60) + "…" : name) + ", " + wallet.get("currency") + " " + String.format(java.util.Locale.ENGLISH, "%,.2f", new BigDecimal(String.valueOf(r.get("amount"))).setScale(2, RoundingMode.HALF_UP));
      if (d.equals(today)) now.add("Today: " + line);
      else if (d.equals(today.plusDays(1))) next.add("Tomorrow: " + line);
    }
    now.addAll(next);
    return now;
  }

  private static String text(List<String> lines) {
    return lines.size() <= 4 ? String.join("\n", lines) : String.join("\n", lines.subList(0, 3)) + "\nand " + (lines.size() - 3) + " more";
  }

  private static LocalDate step(LocalDate d, String freq) {
    return switch (freq) { case "daily" -> d.plusDays(1); case "weekly" -> d.plusWeeks(1); case "monthly" -> d.plusMonths(1); default -> d.plusYears(1); };
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> byId(Object list, Object id) {
    return ((List<Map<String, Object>>) list).stream().filter(m -> String.valueOf(m.get("id")).equals(String.valueOf(id))).findFirst().orElse(null);
  }

  private static ZoneId zone(String tz) {
    try { return tz == null ? ZoneOffset.UTC : ZoneId.of(tz); } catch (java.time.DateTimeException e) { return ZoneOffset.UTC; }
  }
}
