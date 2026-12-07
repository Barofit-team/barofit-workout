package com.barofit.workout;

import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class EngagementScheduler {
  private final JdbcTemplate db;
  private final EngagementReminderService reminders;
  private final boolean enabled;

  public EngagementScheduler(
      JdbcTemplate db,
      EngagementReminderService reminders,
      @Value("${barofit.engagement.scheduler-enabled:false}") boolean enabled) {
    this.db = db;
    this.reminders = reminders;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelayString = "${barofit.engagement.interval-ms:60000}")
  public void tick() {
    if (!enabled) return;
    for (UUID user :
        db.query(
            "SELECT user_id FROM workout.engagement_account WHERE demo=false",
            (r, n) -> (UUID) r.getObject(1))) {
      try {
        reminders.tick(user);
      } catch (Exception e) {
        LoggerFactory.getLogger(getClass())
            .warn("Engagement settlement/reminder deferred: {}", e.getClass().getSimpleName());
      }
    }
  }
}
