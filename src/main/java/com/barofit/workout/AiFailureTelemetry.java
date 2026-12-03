package com.barofit.workout;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AiFailureTelemetry {
  private static final Logger log = LoggerFactory.getLogger(AiFailureTelemetry.class);
  private static final Duration WINDOW = Duration.ofMinutes(5);
  private static final int MAX_USERS = 2048;
  private final MeterRegistry meters;
  private final Clock clock;
  // Replica-local protection; no persistent user/device identifiers in metrics or logs.
  private final Map<UUID, Window> users = new HashMap<>();

  private static final class Window {
    final Instant start;
    int requests;
    final Map<AiFailureController.Code, Instant> logged = new HashMap<>();

    Window(Instant start) {
      this.start = start;
    }
  }

  public AiFailureTelemetry(MeterRegistry meters, Clock clock) {
    this.meters = meters;
    this.clock = clock;
    for (var code : AiFailureController.Code.values()) {
      String source = code == AiFailureController.Code.LOCAL_TTS_FAILED ? "local_tts" : "ondevice";
      for (var platform : AiFailureController.Platform.values()) {
        meters.counter(
            "barofit.ai.client.failure.reports",
            "source",
            source,
            "code",
            code.name(),
            "platform",
            platform.name().toLowerCase(java.util.Locale.ROOT));
      }
    }
  }

  public synchronized void receive(UUID user, List<AiFailureController.Event> events) {
    Instant now = clock.instant();
    for (var event : events) {
      if (event.occurredAt().isBefore(now.minus(Duration.ofHours(24)))
          || event.occurredAt().isAfter(now.plusSeconds(300))) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid telemetry time");
      }
    }
    users.entrySet().removeIf(e -> !e.getValue().start.plus(WINDOW).isAfter(now));
    if (!users.containsKey(user) && users.size() >= MAX_USERS) {
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
    }
    Window window = users.computeIfAbsent(user, ignored -> new Window(now));
    if (++window.requests > 6) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
    for (var event : events) {
      String source =
          event.code() == AiFailureController.Code.LOCAL_TTS_FAILED ? "local_tts" : "ondevice";
      String platform = event.platform().name().toLowerCase(java.util.Locale.ROOT);
      if (window.logged.putIfAbsent(event.code(), now) != null) {
        meters
            .counter("barofit.ai.failure.suppressed", "source", source, "code", event.code().name())
            .increment();
        continue;
      }
      // This counts accepted, deduplicated client reports, not independently verified failures.
      meters
          .counter(
              "barofit.ai.client.failure.reports",
              "source",
              source,
              "code",
              event.code().name(),
              "platform",
              platform)
          .increment();
      log.warn(
          "AI_FAILURE source={} code={} platform={} app_version={} os_version={} model_version={} analyzer_version={} occurred_at={} reported_occurrences={}",
          source,
          event.code(),
          platform,
          event.appVersion(),
          event.osVersion(),
          event.modelVersion(),
          event.analyzerVersion(),
          event.occurredAt(),
          event.occurrences());
    }
  }
}
