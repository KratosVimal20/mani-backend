package app.mani.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.server.resource.OAuth2ProtectedResourceMetadata;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

/**
 * Passes for the MCP server. Every pass names what it is for in its "aud" claim, so none can stand in for another:
 * the MCP only takes passes made for it, and the web app's API refuses anything that has an "aud".
 */
@Component
@DependsOn("migrations")
public class McpAuth {
  static final String CLIENT = "mani-client", REQUEST = "mani-connect";
  private static final Duration ACCESS = Duration.ofHours(1), CODE = Duration.ofMinutes(2);

  record Code(String userId, String clientId, String clientName, String redirectUri, String challenge, Instant expires) {}
  record Tokens(String access, String refresh, long expiresIn) {}

  private final JdbcTemplate jdbc;
  private final JwtEncoder encoder;
  private final SecretKey key;
  private final SecureRandom random = new SecureRandom();
  private final Map<String, Code> codes = new ConcurrentHashMap<>();
  final String issuer, resource;

  public McpAuth(JdbcTemplate jdbc, JwtEncoder encoder, SecretKey key, @Value("${mani.api-url}") String apiUrl) {
    this.jdbc = jdbc;
    this.encoder = encoder;
    this.key = key;
    this.issuer = apiUrl.trim().replaceAll("/+$", "");
    this.resource = issuer + "/mcp";
  }

  /** Spring serves /.well-known/oauth-protected-resource itself; this fills in where to log in, which Claude needs. */
  public void describe(OAuth2ProtectedResourceMetadata.Builder b) {
    b.resource(resource).authorizationServer(issuer).resourceName("MANI").tlsClientCertificateBoundAccessTokens(false);
  }

  public String metadataUrl() { return issuer + "/.well-known/oauth-protected-resource/mcp"; }

  /* ---------------- signed notes to ourselves (nothing to store) ---------------- */

  String sign(String audience, String subject, Duration life, Map<String, Object> claims) {
    Instant now = Instant.now();
    JwtClaimsSet.Builder b = JwtClaimsSet.builder().subject(subject).audience(List.of(audience)).issuedAt(now);
    if (life != null) b.expiresAt(now.plus(life));
    claims.forEach(b::claim);
    return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), b.build())).getTokenValue();
  }

  /** Throws JwtException unless we signed it for this audience and it has not expired. */
  Jwt read(String audience, String token) { return decoder(audience, t -> OAuth2TokenValidatorResult.success()).decode(token); }

  /** Checks the pass on each MCP call: ours, for the MCP, unexpired, still allowed by the person, and the account still exists. */
  public JwtDecoder accessDecoder() {
    return decoder(resource, t -> {
      Integer n = jdbc.queryForObject("select count(*) from mcp_grant g join neon_auth.\"user\" u on u.id::text = g.user_id where g.id = ? and g.user_id = ? and " + StateRepository.ACTIVE,
          Integer.class, t.getClaimAsString("gid"), t.getSubject());
      return n != null && n > 0 ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "access was removed", null));
    });
  }

  private JwtDecoder decoder(String audience, OAuth2TokenValidator<Jwt> extra) {
    NimbusJwtDecoder d = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    OAuth2TokenValidator<Jwt> forUs = t -> List.of(audience).equals(t.getAudience()) ? OAuth2TokenValidatorResult.success()
        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "this token is for something else", null));
    d.setJwtValidator(t -> {
      OAuth2TokenValidatorResult first = new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(), forUs).validate(t);
      return first.hasErrors() ? first : extra.validate(t); // no database question about a pass that is already wrong
    });
    return d;
  }

  /* ---------------- one-time codes ---------------- */

  /** Kept in memory: they live two minutes, and the API runs as a single instance. */
  String newCode(String userId, String clientId, String clientName, String redirectUri, String challenge) {
    codes.values().removeIf(c -> c.expires().isBefore(Instant.now()));
    String code = secret();
    codes.put(code, new Code(userId, clientId, clientName, redirectUri, challenge, Instant.now().plus(CODE)));
    return code;
  }

  Tokens useCode(String code, String clientId, String redirectUri, String verifier) {
    Code c = codes.remove(code); // gone after the first try, right or wrong
    if (c == null || c.expires().isBefore(Instant.now()) || !c.clientId().equals(clientId) || !c.redirectUri().equals(redirectUri) || !same(sha256(verifier), c.challenge())) return null;
    String gid = secret().substring(0, 22), refresh = secret();
    int added = jdbc.update("insert into mcp_grant (id, user_id, client_hash, client_name, token_hash) select ?, u.id::text, ?, ?, ? from neon_auth.\"user\" u where u.id::text = ? and " + StateRepository.ACTIVE,
        gid, sha256(clientId), c.clientName(), sha256(refresh), c.userId());
    return added == 1 ? tokens(gid, c.userId(), refresh) : null;
  }

  /* ---------------- refreshing ---------------- */

  /**
   * Swaps a refresh token for a new pair. Each one works once. The previous one is still taken for a minute in case the
   * answer got lost on the way; after that, seeing it again means someone copied it, so the whole connection is dropped.
   */
  Tokens refresh(String token, String clientId) {
    String[] p = token.split("\\.", 2);
    if (p.length != 2) return null;
    String gid = p[0], old = sha256(p[1]), next = secret();
    List<String> user = jdbc.queryForList("""
        update mcp_grant g set prev_hash = token_hash, token_hash = ?, rotated_at = now(), last_used = now()
        where id = ? and client_hash = ? and last_used > now() - interval '90 days'
          and (token_hash = ? or (prev_hash = ? and rotated_at > now() - interval '1 minute'))
          and exists (select 1 from neon_auth."user" u where u.id::text = g.user_id and %s)
        returning user_id""".formatted(StateRepository.ACTIVE), String.class, sha256(next), gid, sha256(clientId), old, old);
    if (!user.isEmpty()) return tokens(gid, user.get(0), next);
    jdbc.update("delete from mcp_grant where id = ? and prev_hash = ?", gid, old);
    return null;
  }

  private Tokens tokens(String gid, String userId, String refresh) {
    return new Tokens(sign(resource, userId, ACCESS, Map.of("gid", gid)), gid + "." + refresh, ACCESS.toSeconds());
  }

  /* ---------------- what the person sees in Settings ---------------- */

  List<Map<String, Object>> grants(String userId) {
    return jdbc.queryForList("select id, client_name as name, created_at::date::text as since from mcp_grant where user_id = ? and last_used > now() - interval '90 days' order by created_at desc", userId);
  }
  boolean revoke(String userId, String id) { return jdbc.update("delete from mcp_grant where user_id = ? and id = ?", userId, id) > 0; }

  /* ---------------- helpers ---------------- */

  private String secret() {
    byte[] b = new byte[32];
    random.nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }
  static String sha256(String s) {
    try { return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
    catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }
  private static boolean same(String a, String b) { return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)); }
}
