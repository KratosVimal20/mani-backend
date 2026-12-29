package app.mani.api;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECPrivateKeySpec;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RemindersTest {
  static byte[] b(String s) { return Base64.getUrlDecoder().decode(s); }

  /** The worked example in RFC 8291, appendix A. */
  @Test
  void encryptsLikeTheStandardSays() throws Exception {
    ECPrivateKey mine = (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(new BigInteger(1, b("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")), WebPush.p256()));
    byte[] out = WebPush.encrypt("When I grow up, I want to be a watermelon".getBytes(StandardCharsets.UTF_8),
        b("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"), b("BTBZMqHH6r4Tts7J_aSIgg"), mine,
        b("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"), b("DGv6ra1nlYgDCS1FRnbzlw"));
    assertEquals("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
        Base64.getUrlEncoder().withoutPadding().encodeToString(out));
  }

  @Test
  void onlyRealPushServicesAreVisited() {
    WebPush p = new WebPush(null, "https://app.test", List.of("fcm.googleapis.com", "*.push.apple.com"));
    for (String ok : List.of("https://fcm.googleapis.com/fcm/send/x", "https://web.push.apple.com/Qx")) assertTrue(p.allowed(ok), ok);
    for (String bad : List.of("http://fcm.googleapis.com/x", "https://evil.test/x", "https://evil-push.apple.com.evil.test/x", "https://xpush.apple.com/", "https://fcm.googleapis.com@evil.test/", "https://fcm.googleapis.com:8443/x", "http://localhost:8080/api", "not a url", ""))
      assertFalse(p.allowed(bad), bad);
  }

  static Map<String, Object> bill(String next, String freq, Object... more) {
    Map<String, Object> m = new HashMap<>(Map.of("type", "expense", "walletId", "w", "catId", "c", "amount", 1200.5, "note", "Rent", "next", next, "freq", freq));
    for (int i = 0; i < more.length; i += 2) m.put((String) more[i], more[i + 1]);
    return m;
  }
  static List<String> due(Map<String, Object> bill) {
    return Reminders.due(Map.of("wallets", List.of(Map.of("id", "w", "currency", "MYR")), "categories", List.of(Map.of("id", "c", "name", "Housing")), "recurring", List.of(bill)), LocalDate.of(2026, 12, 31));
  }

  @Test
  void picksWhatIsDueTodayAndTomorrow() {
    assertEquals(List.of("Today: Rent, MYR 1,200.50"), due(bill("2026-12-31", "monthly")));
    assertEquals(List.of("Tomorrow: Housing, MYR 1,200.50"), due(bill("2027-01-01", "yearly", "note", " ")));
    assertEquals(List.of(), due(bill("2027-01-02", "weekly")));
    assertEquals(List.of(), due(bill("2026-12-30", "monthly"))); // paid yesterday, next on 30 January
    assertEquals(List.of("Tomorrow: Rent, MYR 1,200.50"), due(bill("2026-12-04", "monthly", "base", "2026-12-01"))); // snoozed last month, back to the 1st
    assertEquals(List.of("Today: Rent, MYR 1,200.50"), due(bill("2026-12-17", "weekly"))); // app not opened for two weeks
    assertEquals(List.of(), due(bill("2026-12-31", "daily")));
    assertEquals(List.of(), due(bill("2026-12-31", "monthly", "paused", true)));
    assertEquals(List.of(), due(bill("2026-12-31", "monthly", "type", "income")));
    assertEquals(List.of(), due(bill("2026-12-31", "monthly", "walletId", "gone")));
  }
}
