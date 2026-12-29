package app.mani.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MCP server (streamable HTTP, without sessions): each POST is one JSON-RPC message and gets one JSON answer.
 * Whose data it works on comes only from the verified pass, never from anything in the message.
 */
@RestController
@RequestMapping("/mcp")
public class McpController {
  private static final Logger log = LoggerFactory.getLogger(McpController.class);
  private static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26");

  private final McpTools tools;
  private final JsonMapper json;
  private final List<String> origins;

  public McpController(McpTools tools, JsonMapper json, @Value("${mani.cors.allowed-origins}") List<String> origins) {
    this.tools = tools;
    this.json = json;
    this.origins = origins;
  }

  @PostMapping
  ResponseEntity<?> message(@AuthenticationPrincipal Jwt me, @RequestBody String body,
      @RequestHeader(name = "Origin", required = false) String origin, @RequestHeader(name = "MCP-Protocol-Version", required = false) String version) {
    if (origin != null && !origins.contains(origin)) return ResponseEntity.status(HttpStatus.FORBIDDEN).build(); // some other website's page
    // A plain 400 tells newer clients to fall back to the "initialize" handshake used here.
    if (version != null && !VERSIONS.contains(version)) return ResponseEntity.badRequest().body(Map.of("error", "supported MCP versions: " + String.join(", ", VERSIONS)));
    JsonNode m;
    try { m = json.readTree(body); } catch (JacksonException e) { return ResponseEntity.badRequest().body(error(null, -32700, "not valid JSON")); }
    if (!m.isObject()) return ResponseEntity.badRequest().body(error(null, -32600, "send one message at a time"));
    JsonNode id = m.get("id");
    if (id == null || !m.has("method")) return ResponseEntity.accepted().build(); // a notification: nothing to answer
    return ResponseEntity.ok(answer(me.getSubject(), id, m.path("method").asString(""), m.path("params")));
  }

  private Map<String, Object> answer(String uid, JsonNode id, String method, JsonNode params) {
    return switch (method) {
      case "initialize" -> {
        String asked = params.path("protocolVersion").asString("");
        yield result(id, Map.of("protocolVersion", VERSIONS.contains(asked) ? asked : VERSIONS.get(0), "capabilities", Map.of("tools", Map.of()),
            "serverInfo", Map.of("name", "mani", "title", "MANI", "version", "1.0.0"), "instructions", McpTools.INSTRUCTIONS));
      }
      case "ping" -> result(id, Map.of());
      case "tools/list" -> result(id, Map.of("tools", tools.list()));
      case "tools/call" -> {
        String name = params.path("name").asString("");
        if (!tools.has(name)) yield error(id, -32602, "unknown tool");
        try { yield result(id, content(json.writeValueAsString(tools.call(uid, name, params.path("arguments"))), false)); }
        catch (ResponseStatusException e) { yield result(id, content(e.getReason(), true)); }
        catch (RuntimeException e) {
          log.error("MCP tool {} failed", name, e);
          yield result(id, content("Something went wrong in MANI. Nothing may have been saved; check before trying again.", true));
        }
      }
      default -> error(id, -32601, "unknown method");
    };
  }

  private static Map<String, Object> content(String text, boolean failed) {
    return Map.of("content", List.of(Map.of("type", "text", "text", text)), "isError", failed);
  }
  private static Map<String, Object> result(JsonNode id, Object result) { return envelope(id, "result", result); }
  private static Map<String, Object> error(JsonNode id, int code, String why) { return envelope(id, "error", Map.of("code", code, "message", why)); }
  private static Map<String, Object> envelope(JsonNode id, String key, Object value) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("jsonrpc", "2.0");
    m.put("id", id);
    m.put(key, value);
    return m;
  }
}
