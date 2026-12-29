package app.mani.api;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Lets a person connect Claude to their own account (OAuth 2.1 with PKCE, as MCP asks). Claude sends them to
 * /oauth/authorize, the web app shows who is asking and has them log in and press Allow, and Claude swaps the
 * one-time code it gets back for its own pass. It never sees the password or the web app's token.
 */
@RestController
public class OAuthController {
  private final McpAuth auth;
  private final String appUrl;
  private final List<String> redirects;

  public OAuthController(McpAuth auth, @Value("${mani.app-url}") String appUrl, @Value("${mani.mcp-redirects}") List<String> redirects) {
    this.auth = auth;
    this.appUrl = appUrl.replaceAll("/+$", "");
    this.redirects = redirects;
  }

  /* ---------------- how Claude finds its way ---------------- */

  @GetMapping({ "/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp" })
  Map<String, Object> resource() {
    return Map.of("resource", auth.resource, "authorization_servers", List.of(auth.issuer), "bearer_methods_supported", List.of("header"), "resource_name", "MANI");
  }

  @GetMapping("/.well-known/oauth-authorization-server")
  Map<String, Object> server() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("issuer", auth.issuer);
    m.put("authorization_endpoint", auth.issuer + "/oauth/authorize");
    m.put("token_endpoint", auth.issuer + "/oauth/token");
    m.put("registration_endpoint", auth.issuer + "/oauth/register");
    m.put("response_types_supported", List.of("code"));
    m.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
    m.put("code_challenge_methods_supported", List.of("S256"));
    m.put("token_endpoint_auth_methods_supported", List.of("none"));
    m.put("authorization_response_iss_parameter_supported", true);
    return m;
  }

  /** An app introduces itself. Nothing is stored: the client id is our signed note of what it said. */
  @PostMapping("/oauth/register")
  ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, Object> body) {
    if (!(body.get("redirect_uris") instanceof List<?> l) || l.isEmpty() || l.size() > 5) return error("invalid_redirect_uri", "redirect_uris is required");
    List<String> uris = l.stream().map(String::valueOf).toList();
    if (!uris.stream().allMatch(this::allowed)) return error("invalid_redirect_uri", "this app may not connect to MANI");
    String name = String.valueOf(body.getOrDefault("client_name", "")).replaceAll("[^\\p{L}\\p{N} ._()-]", "").strip();
    if (name.length() > 40) name = name.substring(0, 40);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("client_id", auth.sign(McpAuth.CLIENT, "client", null, Map.of("ru", uris, "name", name)));
    out.put("client_id_issued_at", Instant.now().getEpochSecond());
    out.put("client_name", name);
    out.put("redirect_uris", uris);
    out.put("token_endpoint_auth_method", "none");
    out.put("grant_types", List.of("authorization_code", "refresh_token"));
    out.put("response_types", List.of("code"));
    return ResponseEntity.status(HttpStatus.CREATED).header("Cache-Control", "no-store").body(out);
  }

  /* ---------------- the person says yes or no ---------------- */

  @GetMapping("/oauth/authorize")
  ResponseEntity<?> authorize(@RequestParam Map<String, String> q) {
    Jwt client;
    String uri = q.getOrDefault("redirect_uri", "");
    try { client = auth.read(McpAuth.CLIENT, q.getOrDefault("client_id", "")); } catch (JwtException e) { client = null; }
    // Until the app and its return address check out, nobody is sent anywhere.
    if (client == null || !allowed(uri) || client.getClaimAsStringList("ru").stream().noneMatch(r -> samePlace(r, uri)))
      return ResponseEntity.badRequest().contentType(MediaType.TEXT_PLAIN).body("This link is not valid. Go back to the app and connect MANI again.");
    String state = q.getOrDefault("state", "");
    if (!"code".equals(q.get("response_type"))) return back(uri, state, "error", "unsupported_response_type");
    if (!"S256".equals(q.get("code_challenge_method")) || !q.getOrDefault("code_challenge", "").matches("[A-Za-z0-9_-]{43}") || state.length() > 2000) return back(uri, state, "error", "invalid_request");
    if (q.containsKey("resource") && !auth.resource.equals(q.get("resource"))) return back(uri, state, "error", "invalid_target");
    // The signed request travels through the web app and back, so it cannot be altered on the way.
    String request = auth.sign(McpAuth.REQUEST, "request", Duration.ofMinutes(30), Map.of("cid", q.get("client_id"), "name", shownName(client, uri), "uri", uri, "cc", q.get("code_challenge"), "state", state));
    return to(appUrl + "/#/connect?request=" + request);
  }

  @PostMapping("/api/oauth/request")
  Map<String, Object> info(@RequestBody Map<String, String> body) {
    Jwt r = request(body);
    return Map.of("name", r.getClaimAsString("name"), "host", URI.create(r.getClaimAsString("uri")).getHost());
  }

  /** Needs the web app's own login, which is what ties the pass to this person and nobody else. */
  @PostMapping("/api/oauth/decide")
  Map<String, Object> decide(@AuthenticationPrincipal Jwt me, @RequestBody Map<String, String> body) {
    Jwt r = request(body);
    String uri = r.getClaimAsString("uri"), state = r.getClaimAsString("state");
    if (!"yes".equals(body.get("answer"))) return Map.of("redirect", answer(uri, state, "error", "access_denied"));
    return Map.of("redirect", answer(uri, state, "code", auth.newCode(me.getSubject(), r.getClaimAsString("cid"), r.getClaimAsString("name"), uri, r.getClaimAsString("cc"))));
  }

  @GetMapping("/api/oauth/apps")
  Map<String, Object> apps(@AuthenticationPrincipal Jwt me) { return Map.of("url", auth.resource, "apps", auth.grants(me.getSubject())); }

  @DeleteMapping("/api/oauth/apps/{id}")
  Map<String, Object> disconnect(@AuthenticationPrincipal Jwt me, @PathVariable String id) {
    if (!auth.revoke(me.getSubject(), id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "not connected");
    return Map.of("status", "disconnected");
  }

  /* ---------------- codes and refresh tokens for passes ---------------- */

  @PostMapping(path = "/oauth/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
  ResponseEntity<Map<String, Object>> token(@RequestParam Map<String, String> f) {
    String client = f.getOrDefault("client_id", "");
    try { auth.read(McpAuth.CLIENT, client); } catch (JwtException e) { return error("invalid_client", "unknown client"); }
    if (f.containsKey("resource") && !auth.resource.equals(f.get("resource"))) return error("invalid_target", "unknown resource");
    McpAuth.Tokens t = switch (f.getOrDefault("grant_type", "")) {
      case "authorization_code" -> auth.useCode(f.getOrDefault("code", ""), client, f.getOrDefault("redirect_uri", ""), f.getOrDefault("code_verifier", ""));
      case "refresh_token" -> auth.refresh(f.getOrDefault("refresh_token", ""), client);
      default -> null;
    };
    if (t == null) return error(List.of("authorization_code", "refresh_token").contains(f.getOrDefault("grant_type", "")) ? "invalid_grant" : "unsupported_grant_type", "connect MANI again");
    return ResponseEntity.ok().header("Cache-Control", "no-store").body(Map.of("access_token", t.access(), "token_type", "Bearer", "expires_in", t.expiresIn(), "refresh_token", t.refresh()));
  }

  /* ---------------- helpers ---------------- */

  private Jwt request(Map<String, String> body) {
    try { return auth.read(McpAuth.REQUEST, String.valueOf(body.get("request"))); }
    catch (JwtException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "this request has expired. Go back to the app and connect MANI again."); }
  }

  /** Only Claude's own return address, or a program on the person's own computer (such as Claude Code). */
  private boolean allowed(String uri) { return redirects.contains(uri) || loopback(uri) != null; }

  private static URI loopback(String uri) {
    try {
      URI u = URI.create(uri);
      return "http".equals(u.getScheme()) && u.getHost() != null && List.of("localhost", "127.0.0.1").contains(u.getHost()) && u.getRawUserInfo() == null && u.getRawFragment() == null ? u : null;
    } catch (IllegalArgumentException e) { return null; }
  }
  private static boolean samePlace(String registered, String asked) {
    if (registered.equals(asked)) return true;
    URI a = loopback(registered), b = loopback(asked); // a program on the computer may listen on a different port each time
    return a != null && b != null && a.getHost().equals(b.getHost()) && a.getRawPath().equals(b.getRawPath());
  }
  /** The app names itself, so only the address decides whether it is shown as Claude. */
  private String shownName(Jwt client, String uri) {
    if (redirects.contains(uri)) return "Claude";
    String name = client.getClaimAsString("name");
    return (name == null || name.isEmpty() ? "A program" : name) + " on this computer";
  }

  private String answer(String uri, String state, String key, String value) {
    UriComponentsBuilder b = UriComponentsBuilder.fromUriString(uri).queryParam(key, "{v}").queryParam("iss", "{i}");
    if (state.isEmpty()) return b.encode().buildAndExpand(value, auth.issuer).toUriString();
    return b.queryParam("state", "{s}").encode().buildAndExpand(value, auth.issuer, state).toUriString();
  }
  private ResponseEntity<Void> back(String uri, String state, String key, String value) { return to(answer(uri, state, key, value)); }
  private static ResponseEntity<Void> to(String url) { return ResponseEntity.status(HttpStatus.FOUND).header("Cache-Control", "no-store").location(URI.create(url)).build(); }
  private static ResponseEntity<Map<String, Object>> error(String code, String why) {
    return ResponseEntity.badRequest().header("Cache-Control", "no-store").body(Map.of("error", code, "error_description", why));
  }
}
