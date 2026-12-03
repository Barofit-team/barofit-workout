package com.barofit.workout;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;

class AiFailureTelemetryTest {
  private final Instant now = Instant.parse("2026-12-02T01:00:00Z");
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final Clock clock = mock(Clock.class);

  private AiFailureController.Event event(Instant time) {
    return new AiFailureController.Event(
        AiFailureController.Code.MODEL_INIT_FAILED,
        AiFailureController.Platform.IOS,
        "1.0.0",
        "27.2",
        "model-sha",
        "analyzer-sha",
        time,
        3);
  }

  @Test
  void duplicatesAreSuppressedAndLogsHaveOnlyApprovedMetadata() {
    when(clock.instant()).thenReturn(now);
    var telemetry = new AiFailureTelemetry(meters, clock);
    UUID user = UUID.randomUUID();
    var logger = (Logger) LoggerFactory.getLogger(AiFailureTelemetry.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      telemetry.receive(user, List.of(event(now), event(now)));
      assertThat(
              meters
                  .get("barofit.ai.client.failure.reports")
                  .tag("code", "MODEL_INIT_FAILED")
                  .tag("platform", "ios")
                  .counter()
                  .count())
          .isEqualTo(1);
      assertThat(meters.get("barofit.ai.failure.suppressed").counter().count()).isEqualTo(1);
      assertThat(appender.list).hasSize(1);
      String logged = appender.list.getFirst().getFormattedMessage();
      assertThat(logged)
          .contains("AI_FAILURE", "MODEL_INIT_FAILED", "reported_occurrences=3")
          .doesNotContain(user.toString(), "landmarks", "accessToken");
      when(clock.instant()).thenReturn(now.plusSeconds(301));
      telemetry.receive(user, List.of(event(now)));
      assertThat(
              meters
                  .get("barofit.ai.client.failure.reports")
                  .tag("code", "MODEL_INIT_FAILED")
                  .tag("platform", "ios")
                  .counter()
                  .count())
          .isEqualTo(2);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void rateLimitIsPerUserAndInvalidTimestampsAreRejectedBeforeLogging() {
    when(clock.instant()).thenReturn(now);
    var telemetry = new AiFailureTelemetry(meters, clock);
    UUID user = UUID.randomUUID();
    assertThatThrownBy(() -> telemetry.receive(user, List.of(event(now.plusSeconds(301)))))
        .isInstanceOf(ResponseStatusException.class);
    assertThat(
            meters
                .get("barofit.ai.client.failure.reports")
                .tag("code", "MODEL_INIT_FAILED")
                .tag("platform", "ios")
                .counter()
                .count())
        .isZero();
    for (int i = 0; i < 6; i++) telemetry.receive(user, List.of(event(now)));
    assertThatThrownBy(() -> telemetry.receive(user, List.of(event(now))))
        .isInstanceOf(ResponseStatusException.class);
    telemetry.receive(UUID.randomUUID(), List.of(event(now)));
    assertThat(
            meters
                .get("barofit.ai.client.failure.reports")
                .tag("code", "MODEL_INIT_FAILED")
                .tag("platform", "ios")
                .counter()
                .count())
        .isEqualTo(2);
  }
}
