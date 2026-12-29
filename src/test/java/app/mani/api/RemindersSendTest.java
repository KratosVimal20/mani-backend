package app.mani.api;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

/** Who gets a reminder and when, with a stand-in push service. Writes to the database, so it only runs where that is said to be fine. */
@SpringBootTest(properties = "mani.push-hosts=http://localhost:18099")
@EnabledIfEnvironmentVariable(named = "MANI_TEST_DB", matches = "true")
class RemindersSendTest {
  static final String CAT = "cccccccc-0000-4000-8000-000000000003", DAN = "dddddddd-0000-4000-8000-000000000004";
  @Autowired JdbcTemplate jdbc;
  @Autowired StateRepository repo;
  @Autowired Reminders reminders;
  final List<String> got = new CopyOnWriteArrayList<>();
  volatile int answer = 201;
  HttpServer server;

  @BeforeEach
  void start() throws Exception {
    if (jdbc.queryForObject("select to_regclass('neon_auth.user')::text", String.class) == null) {
      jdbc.execute("create schema if not exists neon_auth");
      jdbc.execute("create table neon_auth.\"user\" (id uuid primary key, name text not null, email text not null, \"emailVerified\" boolean not null, banned boolean)");
    }
    stop();
    for (String id : List.of(CAT, DAN)) {
      jdbc.update("insert into neon_auth.\"user\" (id, name, email, \"emailVerified\") values (?::uuid, 'T', ?, false)", id, id + "@mani.test");
      repo.replace(id, new java.util.HashMap<>(Map.of("settings", Map.of("currency", "MYR", "tz", "Asia/Kuala_Lumpur"), "wallets", List.of(Map.of("id", "w", "name", "Bank", "currency", "MYR", "start", 0)), "categories", List.of(), "txs", List.of(),
          "recurring", id.equals(CAT) ? List.of(Map.of("id", "r", "type", "expense", "walletId", "w", "catId", "", "amount", 55, "note", "Netflix", "next", "2027-01-05", "freq", "monthly")) : List.of())));
    }
    server = HttpServer.create(new InetSocketAddress("localhost", 18099), 0);
    server.createContext("/", x -> {
      x.getRequestBody().readAllBytes();
      got.add(x.getRequestURI().getPath() + " " + x.getRequestHeaders().getFirst("Content-Encoding") + " " + x.getRequestHeaders().getFirst("Authorization").startsWith("vapid t="));
      x.sendResponseHeaders(answer, -1);
      x.close();
    });
    server.start();
  }

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
    for (String id : List.of(CAT, DAN)) {
      repo.erase(id);
      for (String t : List.of("push_sub", "account_rev")) jdbc.update("delete from " + t + " where user_id = ?", id);
      jdbc.update("delete from neon_auth.\"user\" where id::text = ?", id);
    }
  }

  Reminders.Device device(String name, boolean hello) throws Exception {
    String key = Base64.getUrlEncoder().withoutPadding().encodeToString(WebPush.raw((ECPublicKey) WebPush.newKeys().getPublic()));
    return new Reminders.Device("http://localhost:18099/" + name, Map.of("p256dh", key, "auth", Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16])), hello);
  }
  static Jwt as(String id) { return Jwt.withTokenValue("t").header("alg", "none").subject(id).build(); }

  @Test
  void onceADayInTheMorningAndOnlyToTheOwner() throws Exception {
    reminders.on(as(CAT), device("cat", true));
    reminders.on(as(DAN), device("dan", false));
    assertEquals(List.of("/cat aes128gcm true"), got); // the hello
    got.clear();
    reminders.run(Instant.parse("2027-01-03T02:00:00Z")); // two days before
    reminders.run(Instant.parse("2027-01-04T00:30:00Z")); // 8:30 in Kuala Lumpur, too early
    assertEquals(List.of(), got);
    reminders.run(Instant.parse("2027-01-04T01:05:00Z")); // 9:05 the day before
    reminders.run(Instant.parse("2027-01-04T02:05:00Z"));
    assertEquals(List.of("/cat aes128gcm true"), got);
    reminders.run(Instant.parse("2027-01-05T01:05:00Z")); // on the day
    assertEquals(2, got.size());

    reminders.off(as(DAN), device("cat", false)); // someone else cannot switch it off
    answer = 410; // notifications removed on the phone
    reminders.run(Instant.parse("2027-02-04T01:05:00Z"));
    assertEquals(3, got.size());
    assertEquals(0, jdbc.queryForObject("select count(*) from push_sub where user_id = ?", Integer.class, CAT));
  }

  @Test
  void refusesOtherAddresses() throws Exception {
    Reminders.Device d = device("x", false);
    assertThrows(ResponseStatusException.class, () -> reminders.on(as(CAT), new Reminders.Device("http://localhost:8080/api", d.keys(), false)));
    assertThrows(ResponseStatusException.class, () -> reminders.on(as(CAT), new Reminders.Device(d.endpoint(), Map.of("p256dh", "AAAA", "auth", "AAAA"), false)));
  }
}
