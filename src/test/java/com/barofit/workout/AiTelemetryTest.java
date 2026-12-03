package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class AiTelemetryTest {
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void cachedTokensAreNotBilledTwiceAndPriceMustMatchModel() {
    var registry = new SimpleMeterRegistry();
    var telemetry = new AiTelemetry(registry, "test-model", 2, 1, 4);
    var usage =
        json.readTree(
            "{\"input_tokens\":100,\"output_tokens\":20,\"input_tokens_details\":{\"cached_tokens\":40}}");
    telemetry.usage("test-model", usage);
    assertThat(registry.get("barofit.ai.tokens").tag("kind", "input_uncached").counter().count())
        .isEqualTo(60);
    assertThat(registry.get("barofit.ai.estimated.cost.usd").counter().count())
        .isCloseTo(0.00024, org.assertj.core.data.Offset.offset(1e-10));
    telemetry.usage("different-model", usage);
    assertThat(
            registry
                .find("barofit.ai.estimated.cost.usd")
                .tag("model", "different-model")
                .counter())
        .isNull();
    assertThat(registry.get("barofit.ai.cost.coverage").tag("priced", "false").counter().count())
        .isEqualTo(1);
  }

  @Test
  void missingUsageDoesNotBecomeZeroCostAndUnicodeCharactersAreCountedOnce() {
    var registry = new SimpleMeterRegistry();
    var telemetry = new AiTelemetry(registry, "", -1, -1, -1);
    telemetry.usage("test-model", json.readTree("{}"));
    assertThat(registry.get("barofit.ai.usage.missing").counter().count()).isEqualTo(1);
    assertThat(registry.find("barofit.ai.estimated.cost.usd").counter()).isNull();
    telemetry.characters("tts-model", "가😀");
    assertThat(registry.get("barofit.ai.requested.characters").counter().count()).isEqualTo(2);
    telemetry.request("openai", "test-model", "timeout", System.nanoTime() - 1_000_000);
    assertThat(registry.get("barofit.ai.request").tag("outcome", "timeout").timer().count())
        .isEqualTo(1);
  }
}
