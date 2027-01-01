package app.mani.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Erases deleted accounts for good, once their owners have had time to change their mind. The privacy policy and the app name the same number of days. */
@Component
public class Eraser {
  static final int DAYS = 30;
  private static final Logger log = LoggerFactory.getLogger(Eraser.class);
  private final StateRepository repo;

  public Eraser(StateRepository repo) { this.repo = repo; }

  /** Right after the reminders, when the database is awake anyway. */
  @Scheduled(cron = "0 6 * * * *")
  void run() {
    for (String uid : repo.deletedBefore(DAYS)) {
      try {
        if (repo.eraseForGood(uid, DAYS)) log.info("Erased an account that was deleted {} days ago", DAYS);
      } catch (RuntimeException e) {
        log.warn("A deleted account could not be erased: {}", e.toString()); // nothing of it is gone, and the next try is in an hour
      }
    }
  }
}
