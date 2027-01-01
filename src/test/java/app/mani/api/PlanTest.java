package app.mani.api;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The main cases of the web app's plan.spec.ts, so the app and Claude keep saying the same. */
class PlanTest {
  static final LocalDate START = LocalDate.of(2026, 12, 30); // a Wednesday
  static final List<Integer> LONG_WEEKENDS = List.of(2, 2, 2, 2, 2, 7, 7);

  static String at(int day) { return START.plusDays(day).toString(); }
  static Map<String, Object> with(Map<String, Object> m, Object... kv) { Map<String, Object> out = new HashMap<>(m); for (int i = 0; i < kv.length; i += 2) out.put((String) kv[i], kv[i + 1]); return out; }
  static Map<String, Object> rule(Object... kv) { return with(Map.of("from", at(0), "rhythm", "daily", "word", "grab", "limit", 30, "skip", List.of("rent")), kv); }
  static Map<String, Object> plan(List<?> rules, Object... kv) { return with(Map.of("start", at(0), "prior", List.of(), "rules", rules, "pauses", List.of()), kv); }
  /** An iPhone for 4,250 in 85 days: 50 a day. */
  static Map<String, Object> goal(Map<String, Object> plan, Object... kv) { return with(Map.of("target", 4250, "deadline", "2027-03-25", "contribs", List.of(), "plan", plan), kv); }
  static Plan.Tx tx(int day, String type, double amount) { return new Plan.Tx(START.plusDays(day), type, amount, "food", "Food", type.equals("income") ? List.of("Grab") : List.of(), "", false); }
  static List<Plan.Tx> spendAll(int days, Plan.Tx... more) { List<Plan.Tx> out = new ArrayList<>(List.of(more)); for (int d = 0; d < days; d++) out.add(tx(d, "expense", 30)); return out; } // exactly the limit, so only income counts
  static Plan.State on(int day, Map<String, Object> goal, List<Plan.Tx> txs) { return Plan.of(goal, txs, START.plusDays(day)); }
  static Plan.State on(int day, List<Plan.Tx> txs) { return on(day, goal(plan(List.of(rule()))), txs); }
  static void near(double want, double got) { assertEquals(want, got, 0.006); }

  @Test
  void theFirstDayAsksForAnEvenShare() {
    Plan.State s = on(0, List.of());
    near(50, s.target()); near(50, s.todo()); near(30, s.spendMax()); assertEquals("running", s.status());
    near(30, on(0, List.of(tx(0, "expense", 10))).enough());
    near(65, on(0, List.of(tx(0, "expense", 45))).todo());
  }

  @Test
  void aheadIsLighterAndBehindIsSpread() {
    near(30, on(1, spendAll(1, tx(0, "income", 70))).target());
    near(0, on(2, spendAll(2, tx(0, "income", 150))).target()); near(50, on(3, spendAll(3, tx(0, "income", 150))).target());
    Plan.State s = on(1, spendAll(1));
    near(4250 / 84.0, s.target()); near(4250 / 84.0 - 50, s.more());
    assertEquals(List.of(true, false), on(2, List.of(tx(0, "expense", 1))).history().stream().map(Plan.Period::empty).toList());
  }

  @Test
  void onlyDailySpendingAndTheChosenIncomeCount() {
    Plan.State s = on(0, List.of(new Plan.Tx(START, "expense", 900, "rent", "Rent", List.of(), "", false), new Plan.Tx(START, "expense", 55, "food", "Food", List.of(), "", true),
        tx(0, "transfer", 100), new Plan.Tx(START, "income", 4000, "pay", "Salary", List.of(), "grabbed a refund", false)));
    near(0, s.spent()); near(0, s.made());
    near(5, on(0, List.of(new Plan.Tx(START, "income", 5, "pay", "Salary", List.of(), "Money from grab, Friday", false))).made());
  }

  @Test
  void withoutExtraIncomeItMeansSpendingLess() {
    Map<String, Object> p = plan(List.of(rule("word", "")));
    near(20, on(0, goal(p, "target", 850), List.of()).spendMax()); assertFalse(on(0, goal(p, "target", 850), List.of()).impossible());
    assertTrue(on(0, goal(p), List.of()).impossible());
  }

  @Test
  void moneyInTheGoalIsNotCountedTwice() {
    List<Plan.Tx> txs = spendAll(1, tx(0, "income", 70));
    Plan.State s = on(1, goal(plan(List.of(rule())), "contribs", List.of(Map.of("id", "a", "date", at(1), "amount", 70, "counted", 70))), txs);
    near(0, s.waiting()); near(30, s.target());
    near(40, on(0, goal(plan(List.of(rule()), "prior", List.of("old")), "contribs", List.of(Map.of("id", "old", "date", at(0), "amount", 850))), List.of()).target());
  }

  @Test
  void automaticSavingIsTakenOffFirst() {
    Map<String, Object> auto = Map.of("amount", 800, "freq", "monthly", "next", "2027-01-25"); // three times, the last one on the deadline
    near(1850 / 85.0, on(0, goal(plan(List.of(rule())), "auto", auto), List.of()).target());
    near(1850 / 81.0, on(4, goal(plan(List.of(rule())), "auto", with(auto, "next", "2027-02-25"), "contribs", List.of(Map.of("id", "a", "date", at(4), "amount", 800, "auto", true))), spendAll(4)).target());
    near(50, on(0, goal(plan(List.of(rule())), "auto", with(auto, "paused", true)), List.of()).target());
  }

  @Test
  void someDaysCanCarryMore() {
    Map<String, Object> hours = goal(plan(List.of(rule("limit", 0, "days", LONG_WEEKENDS))), "target", 350, "deadline", at(7));
    near(350 / 24.0 * 2, on(0, hours, List.of()).target());
    near(102.08, on(3, hours, List.of(tx(0, "income", 29.17), tx(1, "income", 29.17), tx(2, "income", 29.16))).target()); // Saturday
    Map<String, Object> chosen = goal(plan(List.of(rule("earn", List.of(30, 30, 30, 30, 30, 100, 100))), "holidays", List.of("2027-01-01")), "target", 500, "deadline", "2027-02-02");
    near(30, on(1, chosen, spendAll(1, tx(0, "income", 30))).target());
    near(100, on(2, chosen, spendAll(2, tx(0, "income", 30), tx(1, "income", 30))).target()); // a Friday, but a holiday
  }

  @Test
  void aWeekHasOneTargetAndOneLimit() {
    Map<String, Object> g = goal(plan(List.of(rule("rhythm", "weekly", "limit", 210))), "target", 850);
    Plan.State s = on(2, g, List.of(tx(0, "expense", 100))); // Wednesday to Sunday: 5 days
    near(50, s.target()); near(150, s.limit()); near(50, s.todo()); assertEquals(at(4), s.to().toString());
    near(70, on(5, g, List.of(tx(0, "expense", 150), tx(1, "income", 50))).target());
    near(4000, on(30, goal(plan(List.of(rule("rhythm", "deadline", "limit", 0)))), List.of(tx(3, "income", 250))).todo());
  }

  @Test
  void pausesEditsAndTheDeadline() {
    List<Plan.Tx> txs = spendAll(1, tx(0, "income", 50), tx(1, "expense", 500), tx(2, "expense", 500));
    Plan.State s = on(2, goal(plan(List.of(rule()), "pauses", List.of(Map.of("from", at(1))))), txs);
    assertEquals("paused", s.status()); near(0, s.todo()); near(50, s.waiting());
    near(4200 / 82.0, on(3, goal(plan(List.of(rule()), "pauses", List.of(Map.of("from", at(1), "to", at(2))))), txs).target());

    Map<String, Object> was = Map.of("target", 4250, "deadline", "2027-03-25", "auto", 0);
    List<Plan.Tx> worked = spendAll(41);
    for (int d = 0; d < 40; d++) worked.add(tx(d, "income", 50));
    s = on(40, goal(plan(List.of(rule("was", was), rule("from", at(40)))), "deadline", at(125)), worked);
    near(2250 / 85.0, s.target()); near(50, s.history().get(0).target()); near(50, s.history().getLast().target());

    s = on(90, spendAll(85));
    assertEquals("late", s.status()); near(0, s.target());
  }

  @Test
  void aGoalWithoutAPlanHasNoState() {
    assertNull(Plan.of(Map.of("target", 100, "deadline", at(9)), List.of(), START));
    assertNull(Plan.of(goal(plan(List.of(rule())), "deadline", ""), List.of(), START));
  }

  /** 30 on weekdays, 100 on weekend days and on 1 January; 8.79 was missed on 31 December. */
  static Map<String, Object> own(List<?> catchUps, Object... kv) {
    return goal(plan(List.of(rule(with(Map.of("earn", List.of(30, 30, 30, 30, 30, 100, 100)), kv).entrySet().stream().flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue())).toArray())), "holidays", List.of("2027-01-01"), "catchUps", catchUps),
        "target", 500, "deadline", "2027-02-02");
  }
  static final List<Plan.Tx> SHORT = List.of(tx(0, "expense", 0.001), tx(1, "expense", 8.79));

  @Test
  void whatWasMissedIsCaughtUpTheWayThePersonChose() {
    Plan.State s = on(2, own(List.of()), SHORT);
    assertTrue(s.ask()); near(8.79, s.missed()); near(8.79 * 100 / 1730, s.more()); assertNull(s.by()); assertEquals("2027-02-01", s.last().toString());
    s = on(2, Plan.answered(own(List.of()), START.plusDays(2), START.plusDays(3)), SHORT);
    assertFalse(s.ask()); near(104.395, s.target()); near(4.395, s.more()); assertEquals(at(3), s.by().toString());
    s = on(2, Plan.answered(own(List.of(Map.of("on", at(2), "by", at(3)))), START.plusDays(2), null), SHORT); // the answer changed on the same day
    assertFalse(s.ask()); near(8.79 * 100 / 1730, s.more()); assertNull(s.by());
    s = on(2, own(List.of(), "miss", "next"), SHORT);
    assertFalse(s.ask()); near(108.79, s.target());
  }

  @Test
  void anOpenPageDoesNotWipeOutAnAnswer() {
    Map<String, Object> page = goal(plan(List.of(rule()))), saved = Plan.answered(page, START.plusDays(1), START.plusDays(2));
    assertSame(page, StateRepository.withAnswers(page, page)); assertSame(page, StateRepository.withAnswers(page, null));
    assertTrue(StateRepository.withAnswers(page, saved).toString().contains("by=" + at(2)));
    Map<String, Object> newer = with(page, "plan", with(plan(List.of(rule())), "catchUps", List.of(Map.of("on", at(1), "by", "", "at", Long.MAX_VALUE))));
    assertSame(newer, StateRepository.withAnswers(newer, saved)); // the page has the newest answer for that day
    assertSame(page, StateRepository.withAnswers(page, goal(with(plan(List.of(rule())), "start", at(1), "catchUps", List.of(Map.of("on", at(1), "by", "")))))); // another plan
    Map<String, Object> none = Map.of("id", "g", "target", 5);
    assertSame(none, StateRepository.withAnswers(none, saved)); // the plan was deleted
  }
}
