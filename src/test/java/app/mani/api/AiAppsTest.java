package app.mani.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Any AI app may ask, but none can pass itself off as another. */
class AiAppsTest {
  static final String GEMINI = "https://oauth-redirect.googleusercontent.com/r/";

  @Test
  void appsMANIKnowsAreCalledByTheirName() {
    Map.of("https://claude.ai/api/mcp/auth_callback", "Claude", "https://claude.com/api/mcp/auth_callback", "Claude",
        "https://chatgpt.com/connector_platform_oauth_redirect", "ChatGPT", "https://chatgpt.com/connector/oauth/aB3_x-9", "ChatGPT",
        GEMINI + "user_bound_custom-mcp-1234567890-api_mani_test", "Gemini", "https://www.cursor.com/agents/mcp/oauth/callback", "Cursor",
        "http://localhost:8787/callback", "Helper on this computer").forEach((uri, name) -> {
          assertTrue(AiApps.allowed(uri) && AiApps.known(uri), uri);
          assertEquals(name, AiApps.name(uri, "Helper"));
        });
    assertEquals("A program on this computer", AiApps.name("http://127.0.0.1:5000/cb", ""));
  }

  @Test
  void anyOtherAppMayAskButIsCalledByItsAddress() {
    Map.of("https://ai.example.test/oauth/callback?from=mani", "ai.example.test", "https://chatgpt.com.evil.test/connector_platform_oauth_redirect", "chatgpt.com.evil.test",
        "https://claude.ai/other", "claude.ai", "https://chatgpt.com/connector/oauth/a/../../../x", "chatgpt.com", "https://evil.test/https://claude.ai/api/mcp/auth_callback", "evil.test",
        GEMINI + "some-other-google-app", "oauth-redirect.googleusercontent.com").forEach((uri, name) -> {
          assertTrue(AiApps.allowed(uri), uri);
          assertFalse(AiApps.known(uri), uri);
          assertEquals(name, AiApps.name(uri, "ChatGPT"));
        });
  }

  @Test
  void onlySecureAddressesMayAsk() {
    for (String bad : List.of("", "http://evil.test/cb", "http://192.168.0.5/cb", "https://192.168.0.5/cb", "http://localhost@evil.test/cb", "https://chatgpt.com@evil.test/cb", "https://evil.test\\@chatgpt.com/cb",
        "https://evil.test/cb#part", "https://chatgрt.com/cb", "https:///cb", "https://localhost/cb", "javascript:alert(1)", "data:text/html,hi", "cursor://anysphere.cursor-mcp/oauth/callback", "https://evil.test/" + "a".repeat(500)))
      assertFalse(AiApps.allowed(bad), bad);
    assertFalse(AiApps.allowed(null));
  }

  @Test
  void onlyAProgramOnTheComputerMayUseAnotherPort() {
    assertTrue(AiApps.samePlace("http://localhost:1/cb", "http://localhost:2/cb"));
    assertFalse(AiApps.samePlace("http://localhost:1/cb", "http://localhost:1/other"));
    assertFalse(AiApps.samePlace("https://ai.example.test/cb", "https://ai.example.test:444/cb"));
    assertFalse(AiApps.samePlace("https://ai.example.test/cb", "https://ai.example.test/cb?x=1"));
  }
}
