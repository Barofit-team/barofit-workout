package com.barofit.workout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class ElevenLabsClient {
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private final ObjectMapper json;
  private final String key;
  private final String voiceId;
  private final String modelId;
  private final AiTelemetry telemetry;

  public ElevenLabsClient(
      ObjectMapper json,
      @Value("${barofit.elevenlabs.api-key:}") String key,
      @Value("${barofit.elevenlabs.voice-id:}") String voiceId,
      @Value("${barofit.elevenlabs.model-id:eleven_multilingual_v2}") String modelId,
      AiTelemetry telemetry) {
    this.telemetry = telemetry;
    this.json = json;
    this.key = key;
    this.voiceId = voiceId;
    this.modelId = modelId;
  }

  public boolean configured() {
    return !key.isBlank() && !voiceId.isBlank();
  }

  public byte[] synthesize(String text) throws IOException, InterruptedException {
    if (!configured()) throw new IOException("ElevenLabs credentials are not configured");
    if (text.length() > 300) throw new IOException("Coaching text is too long");
    String body = json.writeValueAsString(Map.of("text", text, "model_id", modelId));
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create(
                    "https://api.elevenlabs.io/v1/text-to-speech/"
                        + voiceId
                        + "?output_format=mp3_44100_128"))
            .timeout(Duration.ofSeconds(10))
            .header("xi-api-key", key)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    long started = System.nanoTime();
    String outcome = "network_error";
    telemetry.characters(modelId, text);
    try {
      HttpResponse<java.io.InputStream> response =
          http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (var stream = response.body()) {
        if (response.statusCode() != 200) {
          outcome = response.statusCode() == 429 ? "rate_limited" : "http_error";
          throw new IOException("ElevenLabs returned HTTP " + response.statusCode());
        }
        outcome = "invalid_response";
        byte[] audio = stream.readNBytes(1_000_001);
        if (audio.length == 0 || audio.length > 1_000_000)
          throw new IOException("Invalid ElevenLabs audio size");
        outcome = "success";
        return audio;
      }
    } catch (java.net.http.HttpTimeoutException ex) {
      outcome = "timeout";
      throw ex;
    } catch (InterruptedException ex) {
      outcome = "interrupted";
      Thread.currentThread().interrupt();
      throw ex;
    } finally {
      telemetry.request("elevenlabs", modelId, outcome, started);
    }
  }
}
