package app.mani.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends email from a Gmail account through the Google Apps Script in mail/gmail-relay.gs (SMTP ports are blocked on Render's free plan).
 * Without MANI_MAIL_SCRIPT_URL nothing is sent: the message is written to the log instead, which is enough for local work.
 */
@Component
public class Mailer {
  private static final Logger log = LoggerFactory.getLogger(Mailer.class);
  private final String url, secret;
  // Apps Script answers a POST with a redirect to the page holding its reply, so redirects have to be followed.
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
  private final JsonMapper json = new JsonMapper();

  public Mailer(@Value("${mani.mail.script-url:}") String url, @Value("${mani.mail.script-secret:}") String secret) {
    this.url = url.trim();
    this.secret = secret.trim();
  }

  public boolean configured() { return !url.isEmpty() && !secret.isEmpty(); }

  /** Sends in the background so the caller answers at the same speed whether or not the address exists. */
  public void send(String to, String subject, String html, String plainFallback) {
    if (!configured()) {
      log.warn("Email is not configured (MANI_MAIL_SCRIPT_URL / MANI_MAIL_SCRIPT_SECRET). Would have sent to {}: {} -- {}", to, subject, plainFallback);
      return;
    }
    CompletableFuture.runAsync(() -> {
      try {
        String body = json.writeValueAsString(Map.of("secret", secret, "to", to, "subject", subject, "html", html));
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        // The script replies "ok"; anything else (wrong secret, sign-in page, script error) means nothing was sent.
        if (res.statusCode() != 200 || !res.body().trim().equals("ok")) {
          String reply = res.body().trim();
          log.error("The mail script did not send the message ({}): {}", res.statusCode(), reply.substring(0, Math.min(200, reply.length())));
        }
      } catch (Exception e) {
        log.error("Could not send email: {}", e.toString());
      }
    });
  }
}
