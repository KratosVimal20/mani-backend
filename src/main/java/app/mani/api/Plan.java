package app.mani.api;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.stream.Stream;

/**
 * A saving goal's plan: what to do today, and whether the person is ahead. The same calculation as the web app's core/plan.ts,
 * so the app and someone's AI always say the same. Change both together.
 *
 * The goal's missing money is spread over the days left, as a line that rises a bit every day.
 * Ahead of the line: the line stays, so the lead is used up first and the next days get lighter, down to zero.
 * Behind the line: the person chooses. The line is drawn again from today, so the gap is spread over all the days left (also as long as
 * they have not answered), or the line stays and the gap comes on top, until the day they picked or on the next day.
 * It is also drawn again after a pause and when the goal itself changes.
 */
final class Plan {
  private Plan() {}

  /** What the plan works towards; auto = all automatic saving, past and still to come. */
  record Goal(double target, LocalDate deadline, double auto) {}
  /** Settings from a certain day on. limit: daily spending, per week if weekly, 0 = none. days: what Monday … Sunday can carry. earn: chosen amounts instead. was: the goal under this rule, if it changed later.
   * miss: what happens with money that was missed: ask, spread or next (the next day). */
  record Rule(LocalDate from, String rhythm, String word, double limit, Set<String> skip, double[] days, double[] earn, Goal was, String miss) {}
  /** The person's answer, given on a day, for everything missed until then. by: finish by this day; null = spread it. */
  record CatchUp(LocalDate on, LocalDate by) {}
  record Pause(LocalDate from, LocalDate to) {}
  record Tx(LocalDate date, String type, double amount, String catId, String cat, List<String> labels, String note, boolean fixed) {}
  /** prior: was in the goal before the plan. counted: how much of it the plan had already counted as income or saved spending. */
  record Contrib(LocalDate date, double amount, boolean auto, boolean prior, double counted) {}
  record Input(Goal goal, LocalDate start, List<Rule> rules, List<Pause> pauses, Set<LocalDate> holidays, List<Contrib> contribs, List<Tx> txs, List<CatchUp> catchUps, LocalDate today) {}
  /** A finished day or week. empty: there is a limit, but no spending was entered. */
  record Period(LocalDate from, LocalDate to, double target, double made, boolean paused, boolean empty) {}
  /**
   * The day or week that is going on. status: running, paused, enough or late. todo: still to do now. spendMax: the limit, minus the target when there is no extra income.
   * enough: still to do if nothing more is spent. lead: ahead when it began; leadNext: ahead for the next one, if it ended now. more: how much of the target is catching up.
   * missed: all that was still to catch up when it began; by: the day for that, null = spread; ask: the person has not said yet how; last: the last day that counts.
   * impossible: spending less is not enough by itself. time: hours planned. waiting: counted, but not yet put into the goal. history: newest first.
   */
  record State(Rule rule, String status, LocalDate from, LocalDate to, double target, double made, double todo, double limit, double spendMax, double spent, double enough,
      double lead, double leadNext, double more, double missed, LocalDate by, boolean ask, LocalDate last, boolean impossible, double time, double waiting, List<Period> history) {}

  private static final long FAR = Long.MAX_VALUE / 4;
  private static int weekday(long day) { return (int) Math.floorMod(day + 3, 7L); } // 0 = Monday; day 0 (1 January 1970) was a Thursday
  private static String words(String s) { return " " + s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip() + " "; }

  /** Income with this label or category, or with the word in its note. */
  static boolean countsAsIncome(Tx t, String word) {
    String w = words(word);
    return t.type.equals("income") && !w.isBlank() && (words(t.cat).equals(w) || t.labels.stream().anyMatch(l -> words(l).equals(w)) || words(t.note).contains(w));
  }

  /** Money that comes on top of the line, until a day. */
  private static final class Extra { double left; long to; Extra(double left, long to) { this.left = left; this.to = to; } }
  /** A rule with the goal it was lived with, in day numbers. end: the last day that counts, because the money must be there on the deadline. */
  private record Span(Rule r, long from, double target, double auto, long end) {}

  static State state(Input p) {
    long now = p.today.toEpochDay(), start = Math.min(p.start.toEpochDay(), now);
    List<Span> rules = p.rules.stream().map(r -> { Goal g = r.was == null ? p.goal : r.was; return new Span(r, r.from.toEpochDay(), g.target, g.auto, g.deadline.toEpochDay() - 1); }).toList();
    LongFunction<Span> at = d -> { Span hit = rules.get(0); for (Span x : rules) if (x.from <= d) hit = x; return hit; };
    LongPredicate paused = d -> p.pauses.stream().anyMatch(x -> d >= x.from.toEpochDay() && d <= (x.to == null ? now : x.to.toEpochDay()));
    long last = Math.max(now, rules.stream().mapToLong(Span::end).max().orElse(now));
    double[] sums = new double[(int) (last - start + 2)]; // sums[i]: what the first i days can carry, so any stretch is one subtraction
    for (long d = start; d <= last; d++) {
      Rule r = at.apply(d).r;
      double[] week = r.earn != null ? r.earn : r.days;
      sums[(int) (d - start + 1)] = sums[(int) (d - start)] + (week == null ? 1 : Math.max(0, week[p.holidays.contains(LocalDate.ofEpochDay(d)) ? 6 : weekday(d)]));
    }

    Map<Long, Double> income = new HashMap<>(), spending = new HashMap<>(), given = new HashMap<>();
    for (Tx t : p.txs) {
      long d = t.date.toEpochDay();
      if (d < start || d > now) continue;
      Rule r = at.apply(d).r;
      if (countsAsIncome(t, r.word)) income.merge(d, t.amount, Double::sum);
      else if (t.type.equals("expense") && !t.fixed && !r.skip.contains(t.catId)) spending.merge(d, t.amount, Double::sum);
    }
    double progress = 0, moved = 0, missing = p.goal.target;
    for (Contrib c : p.contribs) {
      missing -= c.amount;
      if (c.auto) continue; // part of the goal's auto
      if (c.prior) { progress += c.amount; continue; }
      double n = Math.min(c.counted, Math.max(0, c.amount));
      moved += n;
      given.merge(Math.min(now, Math.max(start, c.date.toEpochDay())), c.amount - n, Double::sum);
    }

    double planned = progress, counted = 0, chosen = 0;
    Double rate = null;
    String goal = "";
    boolean redraw = true, asking = false, own = false;
    double usual = 0, owed = 0; // usual: the rate without anything missed; owed: missed and not caught up yet
    List<Extra> extras = new ArrayList<>();
    List<Period> history = new ArrayList<>();
    for (long a = start;;) {
      Span s = at.apply(a);
      Rule rule = s.r;
      long first = a, end = s.end, change = rules.stream().mapToLong(Span::from).filter(f -> f > first).min().orElse(FAR) - 1, b = a;
      boolean daily = rule.rhythm.equals("daily"), weekly = rule.rhythm.equals("weekly");
      if (a <= end && !daily) b = Math.max(a, Math.min(Math.min(end, change), weekly ? a + 6 - weekday(a) : FAR));
      List<Long> active = new ArrayList<>(); // days of this period that are not paused
      double off = 0; // what the paused ones could have carried
      for (long d = a; d <= b; d++) if (!paused.test(d)) active.add(d); else if (d <= end) off += carry(sums, start, d, d);
      double all = carry(sums, start, a, end) - off, mine = carry(sums, start, a, Math.min(b, end)) - off;
      String key = (rule.earn == null ? s.target - s.auto : "") + "|" + end + "|" + Arrays.toString(rule.days) + "|" + Arrays.toString(rule.earn);
      if (!key.equals(goal)) {
        if (rule.earn != null && own) redraw = true; // other chosen amounts: what was missed stays
        else { rate = null; owed = 0; asking = false; extras.clear(); } // an even share takes it in
        goal = key;
        own = rule.earn != null;
      }
      boolean fresh = rate == null || redraw; // drawn without the paused days of this period
      if (rule.earn != null && fresh) chosen = progress + all + owed; // the chosen amounts of all days left; paused days drop out
      double cover = rule.earn != null ? chosen : s.target - s.auto, left = Math.max(0, cover - progress), missed = owed, gap = rate == null ? 0 : planned - progress;
      if (fresh) usual = all != 0 ? Math.max(0, left - owed) / all : 0;
      long upTo = b;
      CatchUp answer = p.catchUps.stream().filter(x -> x.on.toEpochDay() >= first && x.on.toEpochDay() <= upTo).reduce((x, y) -> y).orElse(null);
      if (answer != null && owed > 0.005) {
        extras.clear();
        if (answer.by != null) extras.add(new Extra(owed, answer.by.toEpochDay()));
        asking = false;
        rate = null;
      } else if (gap > 0.005) { if ("next".equals(rule.miss)) extras.add(new Extra(gap, a)); else asking = true; }
      if (rate == null || redraw || gap > 0.005) { rate = all != 0 ? Math.max(0, left - extras.stream().mapToDouble(x -> x.left).sum()) / all : 0; planned = progress; }
      redraw = active.size() <= b - a;
      boolean unanswered = asking;
      double lead = Math.max(0, progress - planned), more = Math.max(0, rate - usual) * mine;
      long usable = a;
      while (usable < end && (carry(sums, start, usable, usable) == 0 || paused.test(usable))) usable++;
      LocalDate by = null;
      for (Extra x : extras) {
        x.to = Math.min(end, Math.max(x.to, usable)); // a day without work, or a pause, moves it to the next day that has some
        double whole = free(sums, start, a, b, x.to, paused), part = whole > 0 ? x.left * free(sums, start, a, b, Math.min(b, x.to), paused) / whole : 0;
        x.left -= part;
        more += part;
        planned += part;
        if (by == null || x.to > by.toEpochDay()) by = LocalDate.ofEpochDay(x.to);
      }
      extras.removeIf(x -> x.left <= 1e-9);
      if (all != 0) planned += rate * mine; else if (a <= end && !paused.test(a)) planned = progress + left; // no usable day is left before the deadline
      double target = Math.min(left, Math.max(0, planned - progress));

      boolean open = b >= now;
      double perDay = a > end ? 0 : weekly ? rule.limit / 7 : daily ? rule.limit : 0, limit = perDay * active.size();
      double spent = limit != 0 ? active.stream().filter(d -> d <= now).mapToDouble(d -> spending.getOrDefault(d, 0.0)).sum() : 0, unspent = limit - spent;
      double result = sum(income, a, Math.min(b, now)) + (open ? Math.min(0, unspent) : unspent), put = sum(given, a, Math.min(b, now)), made = result + put;
      counted += result;
      progress += made;
      owed = Math.max(0, cover - progress - usual * (carry(sums, start, b + 1, end) + (fresh ? 0 : off)));
      if (owed <= 0.005) { owed = 0; asking = false; }

      if (open) {
        boolean extra = !rule.word.isBlank();
        double todo = Math.max(0, target - made);
        String status = missing <= 0.005 || cover - progress <= 0.005 ? "enough" : now > end ? "late" : paused.test(now) ? "paused" : "running";
        return new State(rule, status, LocalDate.ofEpochDay(a), LocalDate.ofEpochDay(b), target, made, todo, limit, extra ? limit : Math.max(0, limit - Math.max(0, target - put)), spent,
            Math.max(0, todo - Math.max(0, unspent)), lead, Math.max(0, progress - planned), Math.min(more, target), missed, by,
            unanswered && !List.of("spread", "next").contains(rule.miss) && missed > 0.005 && status.equals("running") && b < end, LocalDate.ofEpochDay(end), !extra && limit > 0 && todo > limit + 0.005, rule.days != null ? mine : 0, counted - moved, history.reversed());
      }
      history.add(new Period(LocalDate.ofEpochDay(a), LocalDate.ofEpochDay(b), target, made, active.isEmpty(), limit > 0 && active.stream().noneMatch(spending::containsKey)));
      a = b + 1;
    }
  }

  private static double carry(double[] sums, long start, long a, long b) { return a > b ? 0 : sums[(int) (b - start + 1)] - sums[(int) (a - start)]; }
  /** What the days from a up to "to" can carry, without the paused ones of the period a … b. */
  private static double free(double[] sums, long start, long a, long b, long to, LongPredicate paused) {
    double n = carry(sums, start, a, to);
    for (long d = a; d <= Math.min(b, to); d++) if (paused.test(d)) n -= carry(sums, start, d, d);
    return n;
  }
  private static double sum(Map<Long, Double> m, long a, long b) { double s = 0; for (long d = a; d <= b; d++) s += m.getOrDefault(d, 0.0); return s; }

  /* ---------------- from the documents the web app saves ---------------- */

  /** The plan of a goal document as it stands today, or null if it has none. The transactions are in the main currency and leave out money moved into or out of goals. */
  static State of(Map<String, Object> goal, List<Tx> txs, LocalDate today) {
    if (!(goal.get("plan") instanceof Map<?, ?> plan) || str(goal.get("deadline")).isBlank()) return null;
    List<Rule> rules = maps(plan.get("rules")).map(Plan::rule).toList();
    if (rules.isEmpty()) return null;
    List<?> prior = plan.get("prior") instanceof List<?> l ? l : List.of();
    Set<LocalDate> holidays = new HashSet<>();
    if (plan.get("holidays") instanceof List<?> l) for (Object h : l) holidays.add(LocalDate.parse(str(h)));
    LocalDate start = LocalDate.parse(str(plan.get("start")));
    return state(new Input(new Goal(num(goal.get("target")), LocalDate.parse(str(goal.get("deadline"))), auto(goal)), start, rules,
        maps(plan.get("pauses")).map(x -> new Pause(LocalDate.parse(str(x.get("from"))), str(x.get("to")).isBlank() ? null : LocalDate.parse(str(x.get("to"))))).toList(), holidays,
        maps(goal.get("contribs")).map(c -> new Contrib(LocalDate.parse(str(c.get("date"))), num(c.get("amount")), Boolean.TRUE.equals(c.get("auto")), prior.contains(c.get("id")), num(c.get("counted")))).toList(),
        txs.stream().filter(t -> !t.date.isBefore(start)).toList(),
        maps(plan.get("catchUps")).map(x -> new CatchUp(LocalDate.parse(str(x.get("on"))), str(x.get("by")).isBlank() ? null : LocalDate.parse(str(x.get("by"))))).toList(), today));
  }

  /** A copy of the goal with this answer for today; by = null spreads what was missed. */
  static Map<String, Object> answered(Map<String, Object> goal, LocalDate today, LocalDate by) {
    Map<String, Object> plan = new HashMap<>(), copy = new HashMap<>(goal);
    ((Map<?, ?>) goal.get("plan")).forEach((k, v) -> plan.put(str(k), v));
    List<Object> all = new ArrayList<>(maps(plan.get("catchUps")).filter(x -> !today.toString().equals(x.get("on"))).toList());
    all.add(Map.of("on", today.toString(), "by", by == null ? "" : by.toString(), "at", System.currentTimeMillis()));
    plan.put("catchUps", all);
    copy.put("plan", plan);
    return copy;
  }

  private static Rule rule(Map<?, ?> r) {
    Goal was = r.get("was") instanceof Map<?, ?> w ? new Goal(num(w.get("target")), LocalDate.parse(str(w.get("deadline"))), num(w.get("auto"))) : null;
    Set<String> skip = new HashSet<>();
    if (r.get("skip") instanceof List<?> l) for (Object x : l) skip.add(str(x));
    return new Rule(LocalDate.parse(str(r.get("from"))), str(r.get("rhythm")), str(r.get("word")), num(r.get("limit")), skip, week(r.get("days")), week(r.get("earn")), was, str(r.get("miss")));
  }
  /** Seven numbers for Monday … Sunday; a missing one counts as 1, like in the web app. */
  private static double[] week(Object o) {
    if (!(o instanceof List<?> l)) return null;
    double[] out = new double[7];
    for (int i = 0; i < 7; i++) out[i] = i < l.size() && l.get(i) != null ? num(l.get(i)) : 1;
    return out;
  }
  /** All automatic saving for a goal: what was added so far and what is still due before the deadline. */
  private static double auto(Map<String, Object> goal) {
    double sum = maps(goal.get("contribs")).filter(c -> Boolean.TRUE.equals(c.get("auto"))).mapToDouble(c -> num(c.get("amount"))).sum();
    if (goal.get("auto") instanceof Map<?, ?> a && !Boolean.TRUE.equals(a.get("paused"))) {
      LocalDate deadline = LocalDate.parse(str(goal.get("deadline"))), d = LocalDate.parse(str(a.get("next"))), base = str(a.get("base")).isBlank() ? d : LocalDate.parse(str(a.get("base")));
      for (int guard = 0; !d.isAfter(deadline) && guard < 2000; guard++) { sum += num(a.get("amount")); d = base = Reminders.step(base, str(a.get("freq"))); }
    }
    return Math.round(sum * 100) / 100.0;
  }

  private static Stream<Map<?, ?>> maps(Object o) { return o instanceof List<?> l ? l.stream().filter(Map.class::isInstance).map(x -> (Map<?, ?>) x) : Stream.empty(); }
  private static double num(Object o) { try { return o == null ? 0 : Double.parseDouble(String.valueOf(o)); } catch (NumberFormatException e) { return 0; } }
  private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
}
