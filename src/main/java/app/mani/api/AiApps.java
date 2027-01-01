package app.mani.api;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which AI apps may ask to use someone's MANI account, and what they are called. Any app may ask; the person decides.
 * An app can call itself anything, so MANI only uses a name it can tell from the address the answer goes to.
 */
final class AiApps {
  /** Addresses only that company can receive answers on. Google shares its host between many apps, so Gemini needs its own beginning of the path. */
  private static final Map<String, Pattern> KNOWN = Map.of(
      "Claude", Pattern.compile("https://claude\\.(ai|com)/api/mcp/auth_callback"),
      "ChatGPT", Pattern.compile("https://chatgpt\\.com/(connector_platform_oauth_redirect|connector/oauth/[A-Za-z0-9_-]+)"),
      "Gemini", Pattern.compile("https://oauth-redirect\\.googleusercontent\\.com/r/user_bound_custom-mcp-[A-Za-z0-9._-]+"),
      "Cursor", Pattern.compile("https://www\\.cursor\\.com/agents/mcp/oauth/callback"));
  private static final Pattern HOST = Pattern.compile("([a-z0-9-]+\\.)+[a-z][a-z0-9-]*");

  private AiApps() {}

  /** A secure web address, or a program on the person's own computer. */
  static boolean allowed(String uri) { return web(uri) != null || loopback(uri) != null; }

  /** True if MANI can tell who is asking. Everyone else gets a warning on the Allow page. */
  static boolean known(String uri) { return loopback(uri) != null || company(uri) != null; }

  /** What the person sees. claimed is the name the app gave itself, used only for programs on their own computer. */
  static String name(String uri, String claimed) {
    if (loopback(uri) != null) return (claimed == null || claimed.isEmpty() ? "A program" : claimed) + " on this computer";
    String company = company(uri);
    return company != null ? company : web(uri).getHost();
  }

  static boolean samePlace(String registered, String asked) {
    if (registered.equals(asked)) return true;
    URI a = loopback(registered), b = loopback(asked); // a program on the computer may listen on a different port each time
    return a != null && b != null && a.getHost().equals(b.getHost()) && a.getRawPath().equals(b.getRawPath());
  }

  private static String company(String uri) {
    return KNOWN.entrySet().stream().filter(e -> e.getValue().matcher(uri).matches()).map(Map.Entry::getKey).findFirst().orElse(null);
  }
  private static URI web(String uri) {
    URI u = parse(uri);
    return u != null && "https".equals(u.getScheme()) && HOST.matcher(u.getHost()).matches() ? u : null;
  }
  private static URI loopback(String uri) {
    URI u = parse(uri);
    return u != null && "http".equals(u.getScheme()) && List.of("localhost", "127.0.0.1").contains(u.getHost()) ? u : null;
  }
  private static URI parse(String uri) {
    if (uri == null || uri.length() > 500) return null;
    try {
      URI u = URI.create(uri);
      return u.getHost() != null && u.getRawUserInfo() == null && u.getRawFragment() == null ? u : null;
    } catch (IllegalArgumentException e) { return null; }
  }
}
