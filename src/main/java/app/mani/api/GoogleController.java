package app.mani.api;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * "Continue with Google". The browser visits these two addresses directly (not with fetch):
 * start sends it to Google through Neon Auth, and done turns Neon's answer into our own login token.
 */
@RestController
@RequestMapping("/api/auth/google")
public class GoogleController {
  private static final Logger log = LoggerFactory.getLogger(GoogleController.class);
  private static final Pattern STATE = Pattern.compile("^[A-Za-z0-9-]{16,64}$");
  private static final String COOKIE = "mani_google";

  private final NeonAuth neon;
  private final AuthController auth;
  private final String appUrl, apiUrl;

  public GoogleController(NeonAuth neon, AuthController auth, @Value("${mani.app-url}") String appUrl, @Value("${mani.api-url}") String apiUrl) {
    this.neon = neon;
    this.auth = auth;
    this.appUrl = appUrl.replaceAll("/+$", "");
    this.apiUrl = apiUrl.replaceAll("/+$", "");
  }

  /** The web app passes a random state and checks it on return, so nobody can hand someone a link into another account. */
  @GetMapping
  ResponseEntity<Void> start(@RequestParam String state) {
    if (!STATE.matcher(state).matches()) return back("error=1", cookie("", 0));
    try {
      String done = apiUrl + "/api/auth/google/done";
      NeonAuth.Reply r = neon.post("/sign-in/social", Map.of("provider", "google", "callbackURL", done, "errorCallbackURL", done));
      String url = r.body().path("url").asString("");
      // Neon ties the answer to whoever started with a challenge cookie. We keep it for the browser until it returns.
      String challenge = r.setCookies().stream().map(c -> c.split(";", 2)[0]).filter(c -> c.contains("session_chal")).collect(Collectors.joining("; "));
      if (!r.ok() || url.isEmpty() || challenge.isEmpty()) {
        log.error("Neon Auth did not start Google sign-in ({}): {} {}", r.status(), r.code(), r.message());
        return back("error=1", cookie("", 0));
      }
      String kept = Base64.getUrlEncoder().withoutPadding().encodeToString((state + "\n" + challenge).getBytes(StandardCharsets.UTF_8));
      return redirect(url, cookie(kept, 600));
    } catch (RuntimeException e) {
      log.error("Google sign-in could not start", e);
      return back("error=1", cookie("", 0));
    }
  }

  @GetMapping("/done")
  ResponseEntity<Void> done(@RequestParam(name = "neon_auth_session_verifier", required = false) String verifier,
      @CookieValue(name = COOKIE, required = false) String kept) {
    try {
      if (verifier == null || kept == null) return back("error=1", cookie("", 0));
      String[] parts = new String(Base64.getUrlDecoder().decode(kept), StandardCharsets.UTF_8).split("\n", 2);
      NeonAuth.Reply r = neon.get("/get-session?neon_auth_session_verifier=" + URLEncoder.encode(verifier, StandardCharsets.UTF_8), parts[1]);
      if (!r.ok()) {
        log.error("Neon Auth did not finish Google sign-in ({}): {} {}", r.status(), r.code(), r.message());
        return back("error=1", cookie("", 0));
      }
      // In the fragment, the token is never sent to the web server or written to its logs.
      return back("token=" + auth.session(r).get("token") + "&state=" + parts[0], cookie("", 0));
    } catch (ResponseStatusException e) {
      return back(e.getStatusCode() == HttpStatus.FORBIDDEN ? "error=deleted" : "error=1", cookie("", 0));
    } catch (RuntimeException e) {
      log.error("Google sign-in could not finish", e);
      return back("error=1", cookie("", 0));
    }
  }

  private ResponseCookie cookie(String value, long seconds) {
    return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(apiUrl.startsWith("https:")).sameSite("Lax").path("/api/auth/google").maxAge(seconds).build();
  }

  private ResponseEntity<Void> back(String fragment, ResponseCookie cookie) { return redirect(appUrl + "/#/google?" + fragment, cookie); }

  private static ResponseEntity<Void> redirect(String to, ResponseCookie cookie) {
    return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(to)).header(HttpHeaders.SET_COOKIE, cookie.toString()).build();
  }
}