package app.mani.api;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The whole way from "connect" to using the tools, with two people. Writes to the database, so it only runs where that is said to be fine. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = { "mani.api-url=https://api.test", "mani.app-url=https://app.test" })
@EnabledIfEnvironmentVariable(named = "MANI_TEST_DB", matches = "true")
class McpTest {
  static final String ANN = "aaaaaaaa-0000-4000-8000-000000000001", BEN = "bbbbbbbb-0000-4000-8000-000000000002";
  static final String BACK = "https://claude.ai/api/mcp/auth_callback", VERIFIER = "v".repeat(50);

  @Autowired JdbcTemplate jdbc;
  @Autowired JwtEncoder encoder;
  @Autowired Environment env;
  @Autowired StateRepository repo;
  @Autowired AuthController auth;
  @Autowired Eraser eraser;
  final JsonMapper json = new JsonMapper();
  final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void people() {
    // Neon Auth owns this table; CI's plain Postgres does not have it.
    if (jdbc.queryForObject("select to_regclass('neon_auth.user')::text", String.class) == null) {
      jdbc.execute("create schema if not exists neon_auth");
      jdbc.execute("create table neon_auth.\"user\" (id uuid primary key, name text not null, email text not null, \"emailVerified\" boolean not null, banned boolean)");
    }
    if (jdbc.queryForObject("select to_regclass('neon_auth.verification')::text", String.class) == null) {
      jdbc.execute("create table neon_auth.verification (id uuid primary key default gen_random_uuid(), identifier text not null, value text not null, \"expiresAt\" timestamptz not null)");
    }
    clean();
    for (String id : List.of(ANN, BEN)) {
      jdbc.update("insert into neon_auth.\"user\" (id, name, email, \"emailVerified\") values (?::uuid, 'T', ?, false)", id, id + "@mani.test");
      repo.replace(id, state(id.equals(ANN) ? 100 : 777));
    }
  }

  @AfterEach
  void clean() {
    for (String id : List.of(ANN, BEN)) {
      repo.erase(id);
      for (String t : List.of("mcp_grant", "push_sub")) jdbc.update("delete from " + t + " where user_id = ?", id);
      jdbc.update("delete from neon_auth.verification where value = ?", id);
      jdbc.update("delete from account_rev where user_id = ?", id);
      jdbc.update("delete from neon_auth.\"user\" where id::text = ?", id);
    }
  }

  static Map<String, Object> state(int start) {
    return new java.util.HashMap<>(Map.of("settings", Map.of("currency", "MYR", "tz", "Asia/Kuala_Lumpur"), "wallets", List.of(Map.of("id", "w1", "name", "Bank", "currency", "MYR", "start", start)),
        "categories", List.of(Map.of("id", "c1", "name", "Groceries", "type", "expense")), "txs", List.of()));
  }

  @Test
  void eachPersonReachesOnlyTheirOwnData() throws Exception {
    JsonNode ann = connect(ANN), ben = connect(BEN);
    assertEquals(100, tool(ann, "get_overview", "{}").path("total_balance").asDouble());
    assertEquals(777, tool(ben, "get_overview", "{}").path("total_balance").asDouble());

    JsonNode added = tool(ann, "add_transaction", "{\"type\":\"expense\",\"amount\":12.5,\"category\":\"groceries\",\"note\":\"milk\"}");
    assertEquals(87.5, added.path("wallet_balance").asDouble());
    String id = added.path("added").path("id").asString();
    assertEquals(0, tool(ben, "list_transactions", "{}").path("found").asInt());
    assertTrue(rawTool(ben, "update_transaction", "{\"id\":\"" + id + "\",\"amount\":1}").path("isError").asBoolean());
    assertEquals(777, tool(ben, "get_overview", "{\"user_id\":\"" + ANN + "\"}").path("total_balance").asDouble());
    assertEquals(80, tool(ann, "update_transaction", "{\"id\":\"" + id + "\",\"amount\":20}").path("wallet_balance").asDouble());
    assertTrue(send("POST", "/mcp", ann.path("access_token").asString(), "application/json", rpc("tools/list", "{}")).body().contains("get_goals"));
    assertFalse(send("POST", "/mcp", ann.path("access_token").asString(), "application/json", rpc("tools/list", "{}")).body().contains("delete_"));
  }

  @Test
  void todaysPlanFollowsWhatIsEntered() throws Exception {
    JsonNode ann = connect(ANN);
    assertTrue(tool(ann, "get_plan", "{}").path("note").asString().startsWith("No saving goal has a plan"));

    String today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kuala_Lumpur")).toString(), end = java.time.LocalDate.parse(today).plusDays(85).toString();
    Map<String, Object> s = state(100);
    s.put("categories", List.of(Map.of("id", "c1", "name", "Groceries", "type", "expense"), Map.of("id", "c2", "name", "Rent", "type", "expense"), Map.of("id", "c3", "name", "Side job", "type", "income")));
    s.put("recurring", List.of(Map.of("id", "r1", "type", "expense", "walletId", "w1", "catId", "c1", "amount", 55, "note", "Gym", "freq", "monthly", "next", end)));
    s.put("txs", List.of(Map.of("id", "t1", "type", "expense", "walletId", "w1", "catId", "c1", "amount", 7, "date", today, "note", "Put aside"), Map.of("id", "t2", "type", "expense", "walletId", "w1", "catId", "c1", "amount", 55, "date", today, "note", "Gym")));
    Map<String, Object> plan = Map.of("start", today, "prior", List.of("k1"), "pauses", List.of(), "rules", List.of(Map.of("from", today, "rhythm", "daily", "word", "grab", "limit", 30, "skip", List.of("c2"))));
    s.put("goals", List.of(Map.of("id", "g1", "name", "iPhone", "target", 4257, "deadline", end, "contribs", List.of(Map.of("id", "k1", "date", today, "amount", 7, "txId", "t1")), "plan", plan),
        Map.of("id", "g2", "name", "Car", "target", 9000, "deadline", "", "contribs", List.of()), Map.of("id", "g3", "name", "Done", "target", 5, "deadline", "", "contribs", List.of(Map.of("id", "k2", "date", today, "amount", 5)))));
    repo.replace(ANN, s);

    JsonNode all = tool(ann, "get_plan", "{}"), p = all.path("plans").path(0); // the gym bill and the money put aside are not spending
    assertEquals("[\"Car\"]", all.path("goals_without_a_plan").toString());
    assertEquals(List.of("iPhone", "running", "today"), List.of(p.path("goal").asString(), p.path("status").asString(), p.path("period").asString()));
    assertEquals(List.of(20.0, 0.0, 30.0), List.of(p.path("earn").path("amount").asDouble(), p.path("spend").path("spent").asDouble(), p.path("spend").path("at_most").asDouble()));

    tool(ann, "add_transaction", "{\"type\":\"expense\",\"amount\":5,\"category\":\"Groceries\"}"); // what to earn grows with what is spent
    p = tool(ann, "get_plan", "{}").path("plans").path(0);
    assertEquals(List.of(25.0, 25.0, 50.0), List.of(p.path("earn").path("amount").asDouble(), p.path("earn").path("to_go").asDouble(), p.path("earn").path("to_go_if_the_whole_limit_is_spent").asDouble()));
    tool(ann, "add_transaction", "{\"type\":\"expense\",\"amount\":40,\"category\":\"Groceries\"}");
    tool(ann, "add_transaction", "{\"type\":\"income\",\"amount\":20,\"category\":\"Side job\",\"labels\":[\"Grab\"]}");
    p = tool(ann, "get_plan", "{}").path("plans").path(0);
    assertEquals(List.of(65.0, 20.0, 45.0), List.of(p.path("earn").path("amount").asDouble(), p.path("earn").path("done").asDouble(), p.path("earn").path("to_go").asDouble()));
    assertEquals(15, p.path("spend").path("over").asDouble());
    tool(ann, "add_transaction", "{\"type\":\"income\",\"amount\":60,\"category\":\"Side job\",\"note\":\"grab\"}");
    p = tool(ann, "get_plan", "{}").path("plans").path(0);
    assertEquals(List.of(0.0, 15.0), List.of(p.path("earn").path("to_go").asDouble(), p.path("ahead_after_today").asDouble()));
    assertEquals("Done for today.", p.path("note").asString());
    assertTrue(tool(connect(BEN), "get_plan", "{}").path("plans").isEmpty());
  }

  @Test
  void passesOnlyWorkWhereTheyBelong() throws Exception {
    JsonNode ann = connect(ANN);
    String pass = ann.path("access_token").asString();
    HttpResponse<String> none = send("POST", "/mcp", null, "application/json", rpc("tools/list", "{}"));
    assertEquals(401, none.statusCode());
    assertEquals("Bearer resource_metadata=\"https://api.test/.well-known/oauth-protected-resource/mcp\"", none.headers().firstValue("WWW-Authenticate").orElse(""));
    assertEquals(401, send("POST", "/mcp", login(ANN), "application/json", rpc("tools/list", "{}")).statusCode());
    for (String path : List.of("/api/state", "/api/oauth/apps", "/api/auth/me")) assertEquals(401, send("GET", path, pass, null, null).statusCode(), path);
    assertEquals(401, send("GET", "/api/state", client(), null, null).statusCode());
    assertEquals(200, send("GET", "/api/state", login(ANN), null, null).statusCode());

    String gid = json.readTree(send("GET", "/api/oauth/apps", login(ANN), null, null).body()).path("apps").path(0).path("id").asString();
    assertEquals(404, send("DELETE", "/api/oauth/apps/" + gid, login(BEN), null, null).statusCode());
    assertEquals(200, send("DELETE", "/api/oauth/apps/" + gid, login(ANN), null, null).statusCode());
    assertEquals(401, send("POST", "/mcp", pass, "application/json", rpc("tools/list", "{}")).statusCode());
    assertEquals(400, refresh(ann.path("refresh_token").asString(), client()).statusCode());
  }

  @Test
  void saysWhereToLogIn() throws Exception {
    for (String path : List.of("/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp")) {
      JsonNode m = json.readTree(send("GET", path, null, null, null).body());
      assertEquals("https://api.test/mcp", m.path("resource").asString());
      assertEquals("https://api.test", m.path("authorization_servers").path(0).asString());
    }
    assertEquals("https://api.test/oauth/authorize", json.readTree(send("GET", "/.well-known/oauth-authorization-server", null, null, null).body()).path("authorization_endpoint").asString());
  }

  @Test
  void codesAndRefreshTokensWorkOnce() throws Exception {
    String client = client(), code = code(ANN, client);
    assertEquals(400, exchange(code, client, "w".repeat(50)).statusCode()); // someone who stole the code lacks the verifier
    assertEquals(400, exchange(code, client, VERIFIER).statusCode()); // and that try used it up
    String good = code(ANN, client);
    JsonNode first = json.readTree(exchange(good, client, VERIFIER).body());
    assertEquals(400, exchange(good, client, VERIFIER).statusCode());

    assertEquals(400, refresh(first.path("refresh_token").asString(), client()  + "x").statusCode());
    HttpResponse<String> second = refresh(first.path("refresh_token").asString(), client);
    assertEquals(200, second.statusCode());
    jdbc.update("update mcp_grant set rotated_at = now() - interval '5 minutes' where user_id = ?", ANN);
    assertEquals(400, refresh(first.path("refresh_token").asString(), client).statusCode()); // an old one again: copied, so the connection ends
    assertEquals(400, refresh(json.readTree(second.body()).path("refresh_token").asString(), client).statusCode());
  }

  @Test
  void remindersTakeWhatTheWebAppSends() throws Exception {
    String key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(WebPush.raw((java.security.interfaces.ECPublicKey) WebPush.newKeys().getPublic()));
    String at = "https://fcm.googleapis.com/fcm/send/mani-test", device = "{\"endpoint\":\"" + at + "\",\"expirationTime\":null,\"keys\":{\"p256dh\":\"" + key + "\",\"auth\":\"AAAAAAAAAAAAAAAAAAAAAA\"}}";
    assertEquals(401, send("POST", "/api/push", null, "application/json", device).statusCode());
    assertEquals(200, send("POST", "/api/push", login(ANN), "application/json", device).statusCode());
    assertEquals(ANN, jdbc.queryForObject("select user_id from push_sub where endpoint = ?", String.class, at));
    assertEquals(200, send("POST", "/api/push/off", login(ANN), "application/json", "{\"endpoint\":\"" + at + "\"}").statusCode());
    assertEquals(0, jdbc.queryForObject("select count(*) from push_sub where endpoint = ?", Integer.class, at));
  }

  @Test
  void onlyAppsWithASecureAddressMayAsk() throws Exception {
    for (String bad : List.of("http://evil.test/cb", "https://claude.ai@evil.test/api/mcp/auth_callback", "http://localhost@evil.test/cb", "http://192.168.0.5/cb", "javascript:alert(1)"))
      assertEquals(400, send("POST", "/oauth/register", null, "application/json", "{\"redirect_uris\":[\"" + bad + "\"]}").statusCode(), bad);
    HttpResponse<String> r = authorize(client(), "https://evil.test/cb");
    assertEquals(400, r.statusCode());
    assertTrue(r.headers().firstValue("Location").isEmpty());
    assertEquals(400, authorize("made-up", BACK).statusCode());
  }

  @Test
  void anyAiAppCanConnectAndIsShownForWhatItIs() throws Exception {
    String gemini = "https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-123-api_test";
    for (String[] app : new String[][] {{"https://chatgpt.com/connector_platform_oauth_redirect", "ChatGPT", "true"}, {"https://chatgpt.com/connector/oauth/abc123", "ChatGPT", "true"}, {gemini, "Gemini", "true"}, {"https://ai.example.test/cb?a=%2Fb", "ai.example.test", "false"}}) {
      String client = client(app[0]), to = authorize(client, app[0]).headers().firstValue("Location").orElseThrow(), ask = "\"request\":\"" + to.substring(to.indexOf('=') + 1) + "\"";
      JsonNode who = json.readTree(send("POST", "/api/oauth/request", login(ANN), "application/json", "{" + ask + "}").body());
      assertEquals(app[1], who.path("name").asString());
      assertEquals(app[2], who.path("known").asString());
      String back = json.readTree(send("POST", "/api/oauth/decide", login(ANN), "application/json", "{\"answer\":\"yes\"," + ask + "}").body()).path("redirect").asString();
      assertTrue(back.startsWith(app[0] + (app[0].contains("?") ? "&" : "?") + "code=") && back.contains("&iss=https%3A%2F%2Fapi.test&state="), back);
      HttpResponse<String> r = send("POST", "/oauth/token", null, "application/x-www-form-urlencoded", form(Map.of("grant_type", "authorization_code", "code", back.replaceAll(".*[?&]code=([^&]+).*", "$1"), "client_id", client, "redirect_uri", app[0], "code_verifier", VERIFIER, "resource", "https://api.test/mcp")));
      assertEquals(200, r.statusCode(), r.body());
      assertEquals(100, tool(json.readTree(r.body()), "get_overview", "{}").path("total_balance").asDouble());
    }
    assertEquals(List.of("ChatGPT", "ChatGPT", "Gemini", "ai.example.test"), jdbc.queryForList("select client_name from mcp_grant where user_id = ? order by client_name collate \"C\"", String.class, ANN));
  }

  @Test
  void anUnknownAppCannotUseMANIToSendPeopleToItsWebsite() throws Exception {
    String evil = "https://evil.test/cb", bad = "&response_type=token&state=s";
    HttpResponse<String> r = send("GET", "/oauth/authorize?" + form(Map.of("client_id", client(evil), "redirect_uri", evil)) + bad, null, null, null);
    assertEquals(400, r.statusCode());
    assertTrue(r.headers().firstValue("Location").isEmpty());
    r = send("GET", "/oauth/authorize?" + form(Map.of("client_id", client(), "redirect_uri", BACK)) + bad, null, null, null);
    assertEquals(BACK + "?error=unsupported_response_type&iss=https%3A%2F%2Fapi.test&state=s", r.headers().firstValue("Location").orElseThrow());
  }

  @Test
  void anOpenTabDoesNotWipeWhatClaudeAdded() throws Exception {
    Map<String, Object> tab = repo.load(ANN); // the web app loads
    JsonNode ann = connect(ANN);
    String id = tool(ann, "add_transaction", "{\"type\":\"expense\",\"amount\":5,\"category\":\"Groceries\"}").path("added").path("id").asString();
    Map<String, Object> saved = repo.replace(ANN, tab); // and saves something else without having seen the new one
    assertEquals(1, ((List<?>) saved.get("kept")).size());
    assertNotNull(repo.transaction(ANN, id));
    tab.put("rev", saved.get("rev")); // now it has seen it, so leaving it out means the person deleted it
    repo.replace(ANN, tab);
    assertNull(repo.transaction(ANN, id));
  }

  @Test
  void deletingAnAccountLocksItButKeepsTheData() throws Exception {
    JsonNode ann = connect(ANN), ben = connect(BEN);
    tool(ann, "add_transaction", "{\"type\":\"expense\",\"amount\":5,\"category\":\"Groceries\"}");
    assertEquals(400, send("POST", "/api/auth/delete", login(ANN), "application/json", "{\"email\":\"" + BEN + "@mani.test\"}").statusCode());
    assertEquals(401, send("POST", "/api/auth/delete", ann.path("access_token").asString(), "application/json", "{\"email\":\"" + ANN + "@mani.test\"}").statusCode());
    Map<String, Object> late = repo.load(ANN);
    assertEquals(200, send("POST", "/api/auth/delete", login(ANN), "application/json", "{\"email\":\" " + ANN.toUpperCase() + "@mani.test\"}").statusCode());
    assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> repo.replace(ANN, late)); // a save that was still on its way
    assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> auth.session(signedIn(ANN)));
    assertEquals(0, jdbc.queryForObject("select count(*) from mcp_grant where user_id = ?", Integer.class, ANN));
    assertEquals(1, jdbc.queryForObject("select count(*) from tx where user_id = ?", Integer.class, ANN)); // kept
    assertEquals(401, send("GET", "/api/state", login(ANN), null, null).statusCode());
    assertEquals(401, send("POST", "/mcp", ann.path("access_token").asString(), "application/json", rpc("tools/list", "{}")).statusCode());
    assertEquals(777, tool(ben, "get_overview", "{}").path("total_balance").asDouble());
    assertEquals(200, send("GET", "/api/state", login(BEN), null, null).statusCode());

    jdbc.update("update account_rev set deleted_at = null where user_id = ?", ANN); // restored
    assertNotNull(auth.session(signedIn(ANN)).get("token"));
    assertTrue(send("GET", "/api/state", login(ANN), null, null).body().contains("\"amount\":5"));
    assertEquals(401, send("POST", "/mcp", ann.path("access_token").asString(), "application/json", rpc("tools/list", "{}")).statusCode()); // apps must ask again
  }

  @Test
  void deletedAccountsAreErasedAfterThirtyDays() throws Exception {
    JsonNode ann = connect(ANN), ben = connect(BEN);
    for (JsonNode who : List.of(ann, ben)) tool(who, "add_transaction", "{\"type\":\"expense\",\"amount\":5,\"category\":\"Groceries\"}");
    for (String id : List.of(ANN, BEN)) {
      jdbc.update("insert into push_sub (endpoint, user_id, p256dh, auth) values (?, ?, 'x', 'x')", "https://push.test/" + id, id);
      jdbc.update("insert into neon_auth.verification (identifier, value, \"expiresAt\") values (?, ?, now())", "reset-password:" + id, id);
      if (neonSessions()) jdbc.update("insert into neon_auth.session (id, \"userId\", token, \"expiresAt\", \"createdAt\", \"updatedAt\") values (gen_random_uuid(), ?::uuid, ?, now(), now(), now())", id, "t-" + id);
    }
    Map<String, Integer> before = rows(BEN);
    Map<String, Object> late = repo.load(ANN);
    repo.deleteAccount(ANN);
    Map<String, Integer> waiting = rows(ANN);

    eraser.run();
    assertEquals(waiting, rows(ANN)); // just deleted
    deletedAgo("29 days 23 hours");
    eraser.run();
    assertEquals(waiting, rows(ANN)); // still time to change their mind
    jdbc.update("update account_rev set deleted_at = null where user_id = ?", ANN);
    assertFalse(repo.eraseForGood(ANN, Eraser.DAYS)); // restored at the last moment
    assertEquals(waiting, rows(ANN));

    deletedAgo("30 days 1 minute");
    eraser.run();
    assertEquals(Map.of(), rows(ANN)); // nothing left anywhere
    assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> repo.replace(ANN, late)); // and a very late save brings nothing back
    assertEquals(401, send("GET", "/api/state", login(ANN), null, null).statusCode());
    assertEquals(Map.of(), rows(ANN));
    assertEquals(before, rows(BEN));
    assertEquals(772, tool(ben, "get_overview", "{}").path("total_balance").asDouble());
  }

  /* ---------------- helpers ---------------- */

  void deletedAgo(String time) { jdbc.update("update account_rev set deleted_at = now() - ?::interval where user_id = ?", time, ANN); }

  boolean neonSessions() { return jdbc.queryForObject("select to_regclass('neon_auth.session')::text", String.class) != null; }

  /** How many rows each table holds about someone. Finds the tables by itself, so one that is added later and forgotten in eraseForGood shows up. */
  Map<String, Integer> rows(String user) {
    Map<String, Integer> out = new java.util.TreeMap<>();
    for (Map<String, Object> c : jdbc.queryForList("""
        select format('%I.%I', table_schema, table_name) as t, format('%I', column_name) as c from information_schema.columns
        where table_schema = current_schema() and column_name = 'user_id' or table_schema = 'neon_auth' and (column_name in ('userId', 'inviterId', 'value') or table_name = 'user' and column_name = 'id')""")) {
      int n = jdbc.queryForObject("select count(*) from " + c.get("t") + " where " + c.get("c") + "::text = ?", Integer.class, user);
      if (n > 0) out.put(c.get("t") + "." + c.get("c"), n);
    }
    return out;
  }

  /** What Neon Auth answers after a correct password. */
  NeonAuth.Reply signedIn(String user) { return new NeonAuth.Reply(200, json.readTree("{\"user\":{\"id\":\"" + user + "\",\"email\":\"" + user + "@mani.test\"}}"), null); }

  JsonNode connect(String user) throws Exception {
    String client = client();
    HttpResponse<String> r = exchange(code(user, client), client, VERIFIER);
    assertEquals(200, r.statusCode(), r.body());
    return json.readTree(r.body());
  }
  String client() throws Exception { return client(BACK); }
  String client(String back) throws Exception {
    HttpResponse<String> r = send("POST", "/oauth/register", null, "application/json", "{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + back + "\"]}");
    assertEquals(201, r.statusCode(), r.body());
    return json.readTree(r.body()).path("client_id").asString();
  }
  HttpResponse<String> authorize(String client, String back) throws Exception {
    return send("GET", "/oauth/authorize?" + form(Map.of("response_type", "code", "client_id", client, "redirect_uri", back, "code_challenge", McpAuth.sha256(VERIFIER), "code_challenge_method", "S256", "state", "a b&c=d", "resource", "https://api.test/mcp")), null, null, null);
  }
  String code(String user, String client) throws Exception {
    String to = authorize(client, BACK).headers().firstValue("Location").orElseThrow();
    assertTrue(to.startsWith("https://app.test/#/connect?request="), to);
    HttpResponse<String> r = send("POST", "/api/oauth/decide", login(user), "application/json", "{\"answer\":\"yes\",\"request\":\"" + to.substring(to.indexOf('=') + 1) + "\"}");
    String back = json.readTree(r.body()).path("redirect").asString();
    assertTrue(back.startsWith(BACK + "?code=") && back.endsWith("&state=a%20b%26c%3Dd"), back);
    return back.replaceAll(".*[?&]code=([^&]+).*", "$1");
  }
  HttpResponse<String> exchange(String code, String client, String verifier) throws Exception {
    return send("POST", "/oauth/token", null, "application/x-www-form-urlencoded", form(Map.of("grant_type", "authorization_code", "code", code, "client_id", client, "redirect_uri", BACK, "code_verifier", verifier)));
  }
  HttpResponse<String> refresh(String token, String client) throws Exception {
    return send("POST", "/oauth/token", null, "application/x-www-form-urlencoded", form(Map.of("grant_type", "refresh_token", "refresh_token", token, "client_id", client)));
  }
  JsonNode rawTool(JsonNode pass, String name, String args) throws Exception {
    HttpResponse<String> r = send("POST", "/mcp", pass.path("access_token").asString(), "application/json", rpc("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + args + "}"));
    assertEquals(200, r.statusCode(), r.body());
    return json.readTree(r.body()).path("result");
  }
  JsonNode tool(JsonNode pass, String name, String args) throws Exception {
    JsonNode r = rawTool(pass, name, args);
    assertFalse(r.path("isError").asBoolean(), r.toString());
    return json.readTree(r.path("content").path(0).path("text").asString());
  }
  static String rpc(String method, String params) { return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"; }
  String login(String user) {
    JwtClaimsSet c = JwtClaimsSet.builder().subject(user).expiresAt(Instant.now().plusSeconds(600)).build();
    return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), c)).getTokenValue();
  }
  static String form(Map<String, String> f) {
    return f.entrySet().stream().map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
  }
  HttpResponse<String> send(String method, String path, String bearer, String type, String body) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + env.getProperty("local.server.port") + path)).method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    if (bearer != null) b.header("Authorization", "Bearer " + bearer);
    if (type != null) b.header("Content-Type", type);
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void claudeAsksHowToCatchUpAndSavesTheAnswer() throws Exception {
    JsonNode ann = connect(ANN);
    java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kuala_Lumpur"));
    String start = today.minusDays(2).toString(), tomorrow = today.plusDays(1).toString();
    Map<String, Object> s = state(1000);
    s.put("txs", List.of(Map.of("id", "t1", "type", "expense", "walletId", "w1", "catId", "c1", "amount", 30, "date", start), Map.of("id", "t2", "type", "expense", "walletId", "w1", "catId", "c1", "amount", 30, "date", today.minusDays(1).toString())));
    s.put("goals", List.of(Map.of("id", "g1", "name", "Bike", "target", 900, "deadline", today.plusDays(28).toString(), "contribs", List.of(),
        "plan", Map.of("start", start, "prior", List.of(), "pauses", List.of(), "rules", List.of(Map.of("from", start, "rhythm", "daily", "word", "grab", "limit", 30, "skip", List.of()))))));
    repo.replace(ANN, s); // 30 a day for 30 days, and nothing was made on the first two

    JsonNode up = tool(ann, "get_plan", "{}").path("plans").path(0).path("catch_up");
    assertEquals(List.of("60.0", "false", "spread"), List.of(up.path("missed").asString(), up.path("answered").asString(), up.path("now").asString()));
    assertTrue(up.path("next_step").asString().startsWith("Ask the person"));
    assertEquals(List.of(2.14, 30.0), List.of(up.path("ways").path(0).path("more_today").asDouble(), up.path("ways").path(1).path("more_today").asDouble()));

    for (String wrong : List.of("{\"how\":\"by_date\"}", "{\"how\":\"by_date\",\"date\":\"" + today + "\"}", "{\"how\":\"by_date\",\"date\":\"" + today.plusDays(28) + "\"}", "{\"how\":\"later\"}", "{\"how\":\"spread\",\"goal\":\"Car\"}"))
      assertTrue(rawTool(ann, "choose_catch_up", wrong).path("isError").asBoolean(), wrong);
    JsonNode p = tool(ann, "choose_catch_up", "{\"how\":\"by_date\",\"date\":\"" + tomorrow + "\"}").path("plans").path(0);
    assertEquals(List.of("30.0", "true", "by " + tomorrow), List.of(p.path("extra_to_catch_up").asString(), p.path("catch_up").path("answered").asString(), p.path("catch_up").path("now").asString()));

    assertEquals(1, ((List<?>) repo.replace(ANN, s).get("answers")).size()); // a page that was open all along saves its old copy
    assertEquals("by " + tomorrow, tool(ann, "get_plan", "{}").path("plans").path(0).path("catch_up").path("now").asString());
    assertTrue(rawTool(connect(BEN), "choose_catch_up", "{\"how\":\"spread\"}").path("isError").asBoolean());
  }
}
