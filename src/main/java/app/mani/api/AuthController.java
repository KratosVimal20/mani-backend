package app.mani.api;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Email + password accounts, held by Neon Auth. A successful login returns our own signed token for the data endpoints. */
@RestController
@RequestMapping("/api/auth")
@DependsOn("migrations")
public class AuthController {
  private static final Logger log = LoggerFactory.getLogger(AuthController.class);
  private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

  private final JdbcTemplate jdbc;
  private final StateRepository repo;
  private final NeonAuth neon;
  private final JwtEncoder jwt;
  private final boolean registrationOpen;
  private final long tokenDays;
  private final String appUrl;

  public AuthController(JdbcTemplate jdbc, StateRepository repo, NeonAuth neon, JwtEncoder jwt,
      @Value("${mani.registration-open:true}") boolean registrationOpen, @Value("${mani.token-days:30}") long tokenDays,
      @Value("${mani.app-url:http://localhost:4200}") String appUrl) {
    this.jdbc = jdbc;
    this.repo = repo;
    this.neon = neon;
    this.jwt = jwt;
    this.registrationOpen = registrationOpen;
    this.tokenDays = tokenDays;
    this.appUrl = appUrl;
  }

  @PostMapping("/register")
  public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, String> body) {
    if (!registrationOpen) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "registration is closed");
    String email = clean(body.get("email")).toLowerCase();
    String password = password(body);
    String name = clean(body.get("name"));
    if (!EMAIL.matcher(email).matches()) throw bad("enter a valid email address");
    checkNewPassword(password);
    if (name.length() > 60) throw bad("the name is too long");

    NeonAuth.Reply r = neon.post("/sign-up/email", Map.of("email", email, "password", password, "name", name.isEmpty() ? email.substring(0, email.indexOf('@')) : name));
    if (!r.ok()) {
      if (r.code().contains("ALREADY_EXISTS")) throw new ResponseStatusException(HttpStatus.CONFLICT, "an account with this email already exists");
      throw refused("sign-up", r);
    }
    return ResponseEntity.status(HttpStatus.CREATED).body(session(r));
  }

  @PostMapping("/login")
  Map<String, Object> login(@RequestBody Map<String, String> body) {
    NeonAuth.Reply r = neon.post("/sign-in/email", Map.of("email", clean(body.get("email")).toLowerCase(), "password", password(body)));
    if (r.status() == 400 || r.status() == 401) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "wrong email or password");
    if (!r.ok()) throw refused("sign-in", r);
    return session(r);
  }

  /** Neon Auth emails the link. Always answers the same way, so nobody can find out which emails have accounts. */
  @PostMapping("/forgot")
  Map<String, Object> forgot(@RequestBody Map<String, String> body) {
    String email = clean(body.get("email")).toLowerCase();
    if (EMAIL.matcher(email).matches()) {
      NeonAuth.Reply r = neon.post("/request-password-reset", Map.of("email", email, "redirectTo", appUrl.replaceAll("/+$", "") + "/?reset=1"));
      if (!r.ok()) log.error("Neon Auth refused the reset request ({}): {} {}", r.status(), r.code(), r.message());
    }
    return Map.of("ok", true);
  }

  @PostMapping("/reset")
  Map<String, Object> reset(@RequestBody Map<String, String> body) {
    String password = password(body);
    checkNewPassword(password);
    NeonAuth.Reply r = neon.post("/reset-password", Map.of("token", clean(body.get("token")), "newPassword", password));
    if (!r.ok()) throw bad("this reset link is invalid or has expired. Ask for a new one.");
    return Map.of("ok", true);
  }

  @GetMapping("/me")
  Map<String, Object> me(@AuthenticationPrincipal Jwt me) {
    List<Map<String, Object>> rows = jdbc.queryForList("select id::text as id, email, name from neon_auth.\"user\" where id::text = ?", me.getSubject());
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "this account no longer exists");
    return user(rows.get(0).get("id"), rows.get(0).get("email"), rows.get(0).get("name"));
  }

  /** Closes the account. Its data is erased later (see Eraser). The person types their email, so it cannot happen by a stray click. */
  @PostMapping("/delete")
  Map<String, Object> delete(@AuthenticationPrincipal Jwt me, @RequestBody Map<String, String> body) {
    if (!clean(body.get("email")).equalsIgnoreCase(String.valueOf(me(me).get("email")))) throw bad("that is not the email of this account");
    repo.deleteAccount(me.getSubject());
    return Map.of("status", "deleted");
  }

  /* ---------------- helpers ---------------- */

  Map<String, Object> session(NeonAuth.Reply r) {
    String id = r.body().path("user").path("id").asString("");
    String email = r.body().path("user").path("email").asString("");
    if (id.isEmpty()) throw refused("login", r);
    if (repo.deleted(id)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This account was deleted. You can get it back within " + Eraser.DAYS + " days of deleting it: write to the address in the privacy policy.");
    Instant now = Instant.now();
    JwtClaimsSet claims = JwtClaimsSet.builder().subject(id).issuedAt(now).expiresAt(now.plus(Duration.ofDays(tokenDays))).claim("email", email).build();
    String token = jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("token", token);
    out.put("user", user(id, email, r.body().path("user").path("name").asString("")));
    return out;
  }

  private static Map<String, Object> user(Object id, Object email, Object name) {
    Map<String, Object> u = new LinkedHashMap<>();
    u.put("id", id);
    u.put("email", email);
    u.put("name", name);
    return u;
  }

  private ResponseStatusException refused(String what, NeonAuth.Reply r) {
    log.error("Neon Auth {} failed ({}): {} {}", what, r.status(), r.code(), r.message());
    return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "the login service refused the request" + (r.message().isEmpty() ? "" : ": " + r.message()));
  }

  private static void checkNewPassword(String p) {
    if (p.length() < 8) throw bad("the password must be at least 8 characters");
    if (p.length() > 72) throw bad("the password must be at most 72 characters");
  }
  private static String password(Map<String, String> body) { return body.get("password") == null ? "" : body.get("password"); }
  private static String clean(String s) { return s == null ? "" : s.trim(); }
  private static ResponseStatusException bad(String why) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, why); }
}
