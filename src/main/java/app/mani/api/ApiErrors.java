package app.mani.api;

import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** Turns errors into small JSON bodies the frontend can show: { "error": "..." }. */
@RestControllerAdvice
class ApiErrors {
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
    return ResponseEntity.status(e.getStatusCode()).body(Map.of("error", String.valueOf(e.getReason())));
  }

  @ExceptionHandler(DataAccessException.class)
  ResponseEntity<Map<String, String>> db(DataAccessException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", "database rejected the data: " + e.getMostSpecificCause().getMessage()));
  }
}
