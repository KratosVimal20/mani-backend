package app.mani.api;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Email + password accounts. Passwords are stored as BCrypt hashes; a login returns a signed token. */
@RestController
@RequestMapping("/api/auth")
@DependsOn("migrations")
public class AuthController {
  private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
  /** Compared against when the email is unknown, so a wrong email and a wrong password take the same time. */
  private final String dummyHash;

  private final JdbcTemplate jdbc;
  private final PasswordEncoder encoder;
  private final JwtEncoder jwt;
  private final boolean registrationOpen;
  private final long tokenDays;

  public AuthController(JdbcTemplate jdbc, PasswordEncoder encoder, JwtEncoder jwt,
      @Value("${mani.registration-open:true}") boolean registrationOpen, @Value("${mani.token-days:30}") long tokenDays) {
    this.jdbc = jdbc;
    this.encoder = encoder;
    this.jwt = jwt;
    this.registrationOpen = registrationOpen;
    this.tokenDays = tokenDays;
    this.dummyHash = encoder.encode("not-a-real-password");
  }

  @PostMapping("/register")
  @Transactional
  public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, String> body) {
    if (!registrationOpen) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "registration is closed");
    String email = clean(body.get("email")).toLowerCase();
    String password = body.get("password") == null ? "" : body.get("password");
    String name = clean(body.get("name"));
    if (!EMAIL.matcher(email).matches()) throw bad("enter a valid email address");
    if (password.length() < 8) throw bad("the password must be at least 8 characters");
    if (password.length() > 72) throw bad("the password must be at most 72 characters");
    if (name.length() > 60) throw bad("the name is too long");

    jdbc.query("select pg_advisory_xact_lock(7001)", rs -> { }); // two first sign-ups cannot both claim the old data
    Integer taken = jdbc.queryForObject("select count(*) from app_user where email = ?", Integer.class, email);
    if (taken != null && taken > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "an account with this email already exists");

    Integer users = jdbc.queryForObject("select count(*) from app_user", Integer.class);
    String id = UUID.randomUUID().toString();
    jdbc.update("insert into app_user (id, email, name, password_hash) values (?,?,?,?)", id, email, name, encoder.encode(password));
    if (users != null && users == 0) {
      // The very first account takes over whatever the single-user version stored.
      for (String t : List.of("wallet", "category", "tx", "doc", "setting")) jdbc.update("update " + t + " set user_id = ? where user_id = 'legacy'", id);
    }
    return ResponseEntity.status(HttpStatus.CREATED).body(session(id, email, name));
  }

  @PostMapping("/login")
  Map<String, Object> login(@RequestBody Map<String, String> body) {
    String email = clean(body.get("email")).toLowerCase();
    String password = body.get("password") == null ? "" : body.get("password");
    List<Map<String, Object>> rows = jdbc.queryForList("select id, name, password_hash from app_user where email = ?", email);
    boolean ok = encoder.matches(password, rows.isEmpty() ? dummyHash : (String) rows.get(0).get("password_hash"));
    if (rows.isEmpty() || !ok) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "wrong email or password");
    return session((String) rows.get(0).get("id"), email, (String) rows.get(0).get("name"));
  }

  @GetMapping("/me")
  Map<String, Object> me(@AuthenticationPrincipal Jwt me) {
    List<Map<String, Object>> rows = jdbc.queryForList("select id, email, name from app_user where id = ?", me.getSubject());
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "this account no longer exists");
    return user(rows.get(0).get("id"), rows.get(0).get("email"), rows.get(0).get("name"));
  }

  /* ---------------- helpers ---------------- */

  private Map<String, Object> session(String id, String email, String name) {
    Instant now = Instant.now();
    JwtClaimsSet claims = JwtClaimsSet.builder().subject(id).issuedAt(now).expiresAt(now.plus(Duration.ofDays(tokenDays))).claim("email", email).build();
    String token = jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("token", token);
    out.put("user", user(id, email, name));
    return out;
  }

  private static Map<String, Object> user(Object id, Object email, Object name) {
    Map<String, Object> u = new LinkedHashMap<>();
    u.put("id", id);
    u.put("email", email);
    u.put("name", name);
    return u;
  }

  private static String clean(String s) { return s == null ? "" : s.trim(); }
  private static ResponseStatusException bad(String why) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, why); }
}
