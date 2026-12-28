package app.mani.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls Neon's managed Better Auth, which owns the accounts and passwords (in the neon_auth schema of our database).
 * The API talks to it, not the browser: the web app and the auth service are on different sites, and browsers
 * such as iPhone Safari would block the auth service's cookies.
 */
@Component
public class NeonAuth {
  private final String base, origin;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  private final JsonMapper json = new JsonMapper();

  public record Reply(int status, JsonNode body, List<String> setCookies) {
    public boolean ok() { return status >= 200 && status < 300; }
    public String code() { return body.path("code").asString(""); }
    public String message() { return body.path("message").asString(""); }
  }

  public NeonAuth(@Value("${mani.neon-auth-url:}") String url, @Value("${mani.app-url:http://localhost:4200}") String appUrl) {
    this.base = url.trim().replaceAll("/+$", "");
    URI app = URI.create(appUrl.trim());
    // Neon Auth only accepts requests from trusted origins; we present the web app's.
    this.origin = app.getScheme() + "://" + app.getRawAuthority();
  }

  public Reply post(String path, Map<String, ?> payload) {
    return send(path, b -> b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))));
  }

  public Reply get(String path, String cookies) {
    return send(path, b -> b.header("Cookie", cookies).GET());
  }

  private Reply send(String path, Consumer<HttpRequest.Builder> request) {
    if (base.isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "login is not set up on the server (NEON_AUTH_BASE_URL)");
    try {
      HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30)).header("Origin", origin);
      request.accept(builder);
      HttpResponse<String> res = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() == 429) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many attempts, try again in a minute");
      String text = res.body() == null || res.body().isBlank() ? "{}" : res.body();
      JsonNode body = text.stripLeading().startsWith("{") ? json.readTree(text) : json.readTree("{}");
      return new Reply(res.statusCode(), body, res.headers().allValues("set-cookie"));
    } catch (ResponseStatusException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (Exception e) {
      throw unavailable();
    }
  }

  private static ResponseStatusException unavailable() { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "the login service is not reachable, try again"); }
}
