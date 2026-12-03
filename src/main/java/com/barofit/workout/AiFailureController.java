package com.barofit.workout;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Receives only allowlisted failure metadata, never model input or exception messages. */
@RestController
public class AiFailureController {
  public enum Code {
    MODEL_INIT_FAILED,
    INFERENCE_FAILED,
    ANALYZER_FAILED,
    LOCAL_TTS_FAILED
  }

  public enum Platform {
    IOS,
    ANDROID,
    WEB,
    OTHER
  }

  public record Event(
      @NotNull Code code,
      @NotNull Platform platform,
      @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String appVersion,
      @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String osVersion,
      @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String modelVersion,
      @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,80}") String analyzerVersion,
      @NotNull Instant occurredAt,
      @Min(1) @Max(100) int occurrences) {}

  public record Batch(@NotEmpty @Size(max = 10) List<@NotNull @Valid Event> events) {}

  private final AiFailureTelemetry telemetry;

  public AiFailureController(AiFailureTelemetry telemetry) {
    this.telemetry = telemetry;
  }

  @PostMapping("/api/v1/workout-sessions/telemetry/ai-failures")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public void receive(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Batch batch) {
    telemetry.receive(UUID.fromString(jwt.getSubject()), batch.events());
  }
}
