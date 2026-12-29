package app.mani.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Render's free plan puts the API to sleep after 15 minutes without visitors, and waking takes about a minute.
 * So the API visits its own public address every 10 minutes. The address is only set on Render; elsewhere this does nothing.
 * It calls /api/health, which must not touch the database: Neon has to be able to sleep to stay within its free hours.
 */
@Component
@EnableScheduling
public class KeepAwake {
  private static final Logger log = LoggerFactory.getLogger(KeepAwake.class);
  private final String url;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  public KeepAwake(@Value("${RENDER_EXTERNAL_URL:}") String url) { this.url = url.trim().replaceAll("/+$", ""); }

  @Scheduled(initialDelay = 10, fixedRate = 10, timeUnit = TimeUnit.MINUTES)
  void visit() {
    if (url.isEmpty()) return;
    try {
      int status = http.send(HttpRequest.newBuilder(URI.create(url + "/api/health")).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
      if (status != 200) log.warn("Keep-awake visit answered {}", status);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      log.warn("Keep-awake visit failed: {}", e.toString()); // the next one is 10 minutes away
    }
  }
}
