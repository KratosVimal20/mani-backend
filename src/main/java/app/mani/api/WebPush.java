package app.mani.api;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Sends a notification to one phone or browser through its maker's push service (Apple, Google, Mozilla, Microsoft).
 * The text is encrypted for that device (RFC 8291), so those companies cannot read it.
 */
@Component
@DependsOn("migrations")
public class WebPush {
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
  private final JdbcTemplate jdbc;
  private final String contact;
  private final List<String> hosts;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
  private String publicKey;
  private ECPrivateKey privateKey;

  public WebPush(JdbcTemplate jdbc, @Value("${mani.app-url:http://localhost:4200}") String appUrl, @Value("${mani.push-hosts}") List<String> hosts) {
    this.jdbc = jdbc;
    this.contact = appUrl;
    this.hosts = hosts;
  }

  /** The address comes from the browser, so only real push services are taken: this server must not be sent to visit anything else. */
  boolean allowed(String endpoint) {
    try {
      URI u = URI.create(endpoint);
      String h = u.getHost();
      if (h == null || u.getUserInfo() != null || endpoint.length() > 2000) return false;
      if (hosts.contains(u.getScheme() + "://" + u.getAuthority())) return true;
      return "https".equals(u.getScheme()) && u.getPort() == -1 && hosts.stream().anyMatch(a -> a.startsWith("*.") ? h.endsWith(a.substring(1)) : h.equals(a));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  static boolean validKeys(String p256dh, String auth) {
    try {
      publicKey(Base64.getUrlDecoder().decode(p256dh));
      return Base64.getUrlDecoder().decode(auth).length == 16;
    } catch (GeneralSecurityException | RuntimeException e) {
      return false;
    }
  }

  /** The push service's status: 2xx is sent, 404 and 410 mean the device no longer wants notifications. */
  int send(String endpoint, String p256dh, String auth, String text) throws Exception {
    if (!allowed(endpoint)) return 410;
    publicKey(); // loads the keys
    URI to = URI.create(endpoint);
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).build(),
        new JWTClaimsSet.Builder().audience(to.getScheme() + "://" + to.getAuthority()).subject(contact).expirationTime(Date.from(Instant.now().plus(Duration.ofHours(12)))).build());
    jwt.sign(new ECDSASigner(privateKey, Curve.P_256));
    KeyPair once = newKeys();
    byte[] salt = new byte[16];
    new SecureRandom().nextBytes(salt);
    byte[] body = encrypt(text.getBytes(StandardCharsets.UTF_8), Base64.getUrlDecoder().decode(p256dh), Base64.getUrlDecoder().decode(auth), (ECPrivateKey) once.getPrivate(), raw((ECPublicKey) once.getPublic()), salt);
    HttpRequest r = HttpRequest.newBuilder(to).timeout(Duration.ofSeconds(15))
        .header("TTL", "43200").header("Content-Type", "application/octet-stream").header("Content-Encoding", "aes128gcm")
        .header("Authorization", "vapid t=" + jwt.serialize() + ", k=" + publicKey).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    return http.send(r, HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  synchronized String publicKey() {
    if (publicKey != null) return publicKey;
    try {
      KeyPair fresh = newKeys();
      jdbc.update("insert into push_key (id, private_key, public_key) values (1, ?, ?) on conflict do nothing", B64.encodeToString(fresh.getPrivate().getEncoded()), B64.encodeToString(raw((ECPublicKey) fresh.getPublic())));
      Map<String, Object> k = jdbc.queryForMap("select private_key, public_key from push_key where id = 1");
      privateKey = (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getUrlDecoder().decode((String) k.get("private_key"))));
      return publicKey = (String) k.get("public_key");
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /* ---------------- encryption (RFC 8291 and RFC 8188) ---------------- */

  static byte[] encrypt(byte[] text, byte[] device, byte[] auth, ECPrivateKey mine, byte[] myPublic, byte[] salt) throws GeneralSecurityException {
    KeyAgreement ka = KeyAgreement.getInstance("ECDH");
    ka.init(mine);
    ka.doPhase(publicKey(device), true);
    byte[] ikm = hmac(hmac(auth, ka.generateSecret()), "WebPush: info\0".getBytes(StandardCharsets.US_ASCII), device, myPublic, new byte[] { 1 });
    byte[] prk = hmac(salt, ikm);
    byte[] key = Arrays.copyOf(hmac(prk, "Content-Encoding: aes128gcm\0\1".getBytes(StandardCharsets.US_ASCII)), 16);
    byte[] nonce = Arrays.copyOf(hmac(prk, "Content-Encoding: nonce\0\1".getBytes(StandardCharsets.US_ASCII)), 12);
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
    byte[] record = Arrays.copyOf(text, text.length + 1);
    record[text.length] = 2; // marks the last (only) record
    byte[] sealed = c.doFinal(record);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(salt);
    out.writeBytes(new byte[] { 0, 0, 16, 0, 65 }); // record size 4096, then the length of our key
    out.writeBytes(myPublic);
    out.writeBytes(sealed);
    return out.toByteArray();
  }

  private static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(key, "HmacSHA256"));
    for (byte[] p : parts) m.update(p);
    return m.doFinal();
  }

  static KeyPair newKeys() throws GeneralSecurityException {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(new ECGenParameterSpec("secp256r1"));
    return g.generateKeyPair();
  }

  static ECParameterSpec p256() throws GeneralSecurityException {
    AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
    p.init(new ECGenParameterSpec("secp256r1"));
    return p.getParameterSpec(ECParameterSpec.class);
  }

  /** Reads a 65-byte key. Java itself refuses points that are not on the curve when the key is used. */
  static ECPublicKey publicKey(byte[] raw) throws GeneralSecurityException {
    if (raw.length != 65 || raw[0] != 4) throw new GeneralSecurityException("not a P-256 public key");
    ECPoint p = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)), new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
    return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(p, p256()));
  }

  static byte[] raw(ECPublicKey k) {
    byte[] out = new byte[65];
    out[0] = 4;
    put(k.getW().getAffineX(), out, 1);
    put(k.getW().getAffineY(), out, 33);
    return out;
  }
  private static void put(BigInteger n, byte[] out, int at) {
    byte[] b = n.toByteArray(); // may have a leading zero, or be shorter than 32
    int len = Math.min(32, b.length);
    System.arraycopy(b, b.length - len, out, at + 32 - len, len);
  }
}
