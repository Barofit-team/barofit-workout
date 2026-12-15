package com.barofit.workout;

import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AnalyticsOutboxDispatcher {
  private final JdbcTemplate jdbc;
  private final AnalyticsOutboxDelivery delivery;
  private final LongSupplier nanoTime;
  private static final long DISPATCH_BUDGET_NANOS = 2_000_000_000L;

  @Autowired
  public AnalyticsOutboxDispatcher(JdbcTemplate jdbc, AnalyticsOutboxDelivery delivery) {
    this(jdbc, delivery, System::nanoTime);
  }

  AnalyticsOutboxDispatcher(
      JdbcTemplate jdbc, AnalyticsOutboxDelivery delivery, LongSupplier nanoTime) {
    this.jdbc = jdbc;
    this.delivery = delivery;
    this.nanoTime = nanoTime;
  }

  @Scheduled(initialDelay = 1000, fixedDelay = 500)
  public void dispatch() {
    if (!delivery.configured()) return;
    long started = nanoTime.getAsLong();
    var pending =
        jdbc.query(
            """
            SELECT session_id FROM workout.analytics_completion_outbox
            WHERE delivered_at IS NULL AND next_attempt_at<=now()
            ORDER BY next_attempt_at,session_id LIMIT 100
            """,
            (rs, row) -> (UUID) rs.getObject("session_id"));
    // Sequential, bounded work: do not borrow more DB connections or create an unbounded queue.
    // A single in-flight HTTP call keeps its existing 4s timeout; stop before starting the next
    // item once this slice is exhausted. Delivery retains row-level SKIP LOCKED and idempotency.
    for (UUID sessionId : pending) {
      if (nanoTime.getAsLong() - started >= DISPATCH_BUDGET_NANOS) break;
      delivery.deliver(sessionId);
    }
  }
}
