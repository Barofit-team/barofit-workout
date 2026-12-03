package com.barofit.workout;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Bounded provider metrics. Never attach prompts, credentials or member identifiers. */
@Component
public class AiTelemetry {
  private final MeterRegistry registry;
  private final String pricedModel;
  private final double inputPrice;
  private final double cachedPrice;
  private final double outputPrice;

  public AiTelemetry(
      MeterRegistry registry,
      @Value("${barofit.ai.pricing.openai-model:}") String pricedModel,
      @Value("${barofit.ai.pricing.input-usd-per-million:-1}") double inputPrice,
      @Value("${barofit.ai.pricing.cached-input-usd-per-million:-1}") double cachedPrice,
      @Value("${barofit.ai.pricing.output-usd-per-million:-1}") double outputPrice) {
    this.registry = registry;
    this.pricedModel = pricedModel;
    this.inputPrice = inputPrice;
    this.cachedPrice = cachedPrice;
    this.outputPrice = outputPrice;
  }

  public void request(String provider, String model, String outcome, long started) {
    Timer.builder("barofit.ai.request")
        .tags("provider", provider, "model", model, "outcome", outcome)
        .publishPercentileHistogram()
        .serviceLevelObjectives(
            Duration.ofMillis(500),
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            Duration.ofSeconds(5),
            Duration.ofSeconds(10))
        .register(registry)
        .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
  }

  public void usage(String model, JsonNode usage) {
    if (!usage.path("input_tokens").isIntegralNumber()
        || !usage.path("output_tokens").isIntegralNumber()) {
      registry
          .counter("barofit.ai.usage.missing", "provider", "openai", "model", model)
          .increment();
      return;
    }
    long input = usage.path("input_tokens").asLong();
    long output = usage.path("output_tokens").asLong();
    long cached = usage.path("input_tokens_details").path("cached_tokens").asLong(0);
    if (input < 0 || output < 0 || cached < 0 || cached > input) return;
    tokens(model, "input_uncached", input - cached);
    tokens(model, "input_cached", cached);
    tokens(model, "output", output);
    boolean priced =
        model.equals(pricedModel)
            && validPrice(inputPrice)
            && validPrice(cachedPrice)
            && validPrice(outputPrice);
    registry
        .counter(
            "barofit.ai.cost.coverage",
            "provider",
            "openai",
            "model",
            model,
            "priced",
            Boolean.toString(priced))
        .increment();
    if (priced)
      registry
          .counter("barofit.ai.estimated.cost.usd", "provider", "openai", "model", model)
          .increment(
              ((input - cached) * inputPrice + cached * cachedPrice + output * outputPrice)
                  / 1_000_000d);
  }

  private static boolean validPrice(double value) {
    return Double.isFinite(value) && value >= 0;
  }

  private void tokens(String model, String kind, long count) {
    registry
        .counter("barofit.ai.tokens", "provider", "openai", "model", model, "kind", kind)
        .increment(count);
  }

  public void characters(String model, String text) {
    registry
        .counter("barofit.ai.requested.characters", "provider", "elevenlabs", "model", model)
        .increment(text.codePointCount(0, text.length()));
  }

  public void fallback(String provider) {
    registry.counter("barofit.ai.fallback", "provider", provider).increment();
  }
}
