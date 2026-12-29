package app.mani.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class KeepAwakeTest {

  @Test
  void visitsItsOwnHealthAddress() throws Exception {
    List<String> visits = new CopyOnWriteArrayList<>();
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", x -> { visits.add(x.getRequestURI().getPath()); x.sendResponseHeaders(200, -1); x.close(); });
    server.start();
    try { new KeepAwake("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/").visit(); }
    finally { server.stop(0); }
    assertEquals(List.of("/api/health"), visits);
  }

  @Test
  void staysQuietWithoutAnAddressAndSurvivesFailures() {
    assertDoesNotThrow(() -> new KeepAwake("").visit());
    assertDoesNotThrow(() -> new KeepAwake("http://127.0.0.1:1").visit());
  }

  @Test
  void healthDoesNotTouchTheDatabase() {
    assertEquals("ok", new ApiController(null).health().get("status")); // no repository, so any query would fail
  }
}
