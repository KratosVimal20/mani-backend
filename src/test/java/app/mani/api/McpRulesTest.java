package app.mani.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import tools.jackson.databind.json.JsonMapper;

/** What Claude is told when it connects. */
class McpRulesTest {
  final JsonMapper json = new JsonMapper();
  final McpController mcp = new McpController(new McpTools(null, "help@mani.test"), json, List.of());
  final Jwt ann = Jwt.withTokenValue("t").header("alg", "none").subject("ann").build();

  @Test
  void claudeWorksOnlyWithDataAndKnowsWhoToAsk() {
    Object answer = mcp.message(ann, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}", null, null).getBody();
    String rules = json.valueToTree(answer).path("result").path("instructions").asString("");
    assertTrue(rules.contains("by email at help@mani.test."), rules);
    assertTrue(rules.contains("never open, edit, commit or push MANI's code"), rules);
    assertTrue(rules.length() < 2000, "some apps cut the rules off after 2,000 characters, and these have " + rules.length());
  }
}
