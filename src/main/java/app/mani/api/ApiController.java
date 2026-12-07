package app.mani.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class ApiController {
  private final StateRepository repo;

  public ApiController(StateRepository repo) { this.repo = repo; }

  @GetMapping("/health")
  Map<String, Object> health() {
    repo.wallets(); // touches the database so a bad connection shows up here
    return Map.of("status", "ok");
  }

  /* ----- whole state: what the Angular app loads on start and saves after changes ----- */

  @GetMapping("/state")
  Map<String, Object> state() { return repo.load(); }

  /** Replaces all data. Refuses an empty wallet list so a buggy client cannot wipe the database by accident. */
  @PutMapping("/state")
  Map<String, Object> replaceState(@RequestBody Map<String, Object> state) {
    if (!(state.get("wallets") instanceof List<?> w) || w.isEmpty()) throw bad("state needs at least one wallet");
    if (!(state.get("categories") instanceof List<?>)) throw bad("state needs a categories list");
    repo.replace(state);
    return Map.of("status", "saved");
  }

  /** Deletes all data. Needs ?confirm=erase so it cannot happen by accident. */
  @DeleteMapping("/state")
  Map<String, Object> eraseState(@RequestParam(required = false) String confirm) {
    if (!"erase".equals(confirm)) throw bad("add ?confirm=erase to delete all data");
    repo.erase();
    return Map.of("status", "erased");
  }

  /* ----- reads ----- */

  @GetMapping("/wallets")
  List<Map<String, Object>> wallets() { return repo.wallets(); }

  @GetMapping("/categories")
  List<Map<String, Object>> categories() { return repo.categories(); }

  /* ----- transactions (also used by the chat assistant) ----- */

  @GetMapping("/transactions")
  List<Map<String, Object>> transactions(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
      @RequestParam(required = false) String walletId, @RequestParam(required = false) String type, @RequestParam(defaultValue = "100") int limit) {
    return repo.transactions(from, to, walletId, type, Math.max(1, Math.min(limit, 1000)));
  }

  @GetMapping("/transactions/{id}")
  Map<String, Object> transaction(@PathVariable String id) {
    Map<String, Object> t = repo.transaction(id);
    if (t == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such transaction");
    return t;
  }

  @PostMapping("/transactions")
  ResponseEntity<Map<String, Object>> createTransaction(@RequestBody Map<String, Object> body) {
    Map<String, Object> t = new LinkedHashMap<>(body);
    t.remove("id");
    validate(t);
    return ResponseEntity.status(HttpStatus.CREATED).body(repo.saveTx(t));
  }

  @PutMapping("/transactions/{id}")
  Map<String, Object> updateTransaction(@PathVariable String id, @RequestBody Map<String, Object> body) {
    if (repo.transaction(id) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such transaction");
    Map<String, Object> t = new LinkedHashMap<>(body);
    t.put("id", id);
    validate(t);
    return repo.saveTx(t);
  }

  @DeleteMapping("/transactions/{id}")
  ResponseEntity<Void> deleteTransaction(@PathVariable String id) {
    return repo.deleteTx(id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
  }

  /* ----- errors ----- */

  private void validate(Map<String, Object> t) {
    Object type = t.get("type");
    if (!List.of("income", "expense", "transfer").contains(type)) throw bad("type must be income, expense or transfer");
    try {
      if (!(Double.parseDouble(String.valueOf(t.get("amount"))) > 0)) throw bad("amount must be greater than 0");
    } catch (NumberFormatException e) { throw bad("amount must be a number"); }
    if (t.get("walletId") == null || repo.wallets().stream().noneMatch(w -> w.get("id").equals(t.get("walletId")))) throw bad("unknown walletId");
    try { java.time.LocalDate.parse(String.valueOf(t.get("date"))); } catch (Exception e) { throw bad("date must be yyyy-mm-dd"); }
    if ("transfer".equals(type)) {
      if (t.get("toWalletId") == null || t.get("toWalletId").equals(t.get("walletId"))) throw bad("a transfer needs a different toWalletId");
      if (t.get("toAmount") == null) t.put("toAmount", t.get("amount"));
    } else if (t.get("catId") == null || repo.categories().stream().noneMatch(c -> c.get("id").equals(t.get("catId")))) throw bad("unknown catId");
  }

  private static ResponseStatusException bad(String why) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, why); }

  @RestControllerAdvice
  static class Errors {
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
      return ResponseEntity.status(e.getStatusCode()).body(Map.of("error", String.valueOf(e.getReason())));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, String>> db(DataAccessException e) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", "database rejected the data: " + e.getMostSpecificCause().getMessage()));
    }
  }
}
