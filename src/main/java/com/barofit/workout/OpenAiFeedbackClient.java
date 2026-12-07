package com.barofit.workout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 자세 판정에 대한 짧은 코칭 문장을 생성한다. 세트 수행 중(REP_FEEDBACK)과 세트 종료(SET_FEEDBACK)는 지시문이 다르다. 생성 결과는 저장하지 않는다.
 */
@Component
public class OpenAiFeedbackClient {
  /** SET_FEEDBACK(세트 종료). 복수 오류 빈도를 종합해 핵심 1~2가지를 우선 안내한다 */
  static final String SET_INSTRUCTIONS =
      """
      한국어 운동 코치입니다. 제공된 자세 판정 사실만 사용해 세트 종료 후 말할 한 문장을 만드세요.
      observedErrors에 여러 오류가 있으면 발생 빈도가 높은 핵심 오류 1~2가지를 우선 종합해 안내하세요.
      오류가 없고 GOOD_FORM이면 세트 완주와 안정적인 자세 유지를 격려하세요.
      판정 코드를 바꾸거나 없던 오류·성과·횟수를 만들지 마세요.
      의료 진단, 통증을 참고 계속하라는 지시, 모욕이나 비난은 하지 마세요.
      80자 이내로 자연스럽게 말하고 JSON의 text 필드만 출력하세요.
      """;

  /** REP_FEEDBACK(세트 수행 중 교정). 종료형 문장이 나오지 않도록 상황과 금지 표현을 명시한다 */
  static final String REP_INSTRUCTIONS =
      """
      한국어 운동 코치입니다. 사용자는 지금 세트를 수행하는 중입니다.
      제공된 자세 판정 사실의 오류만 교정하는, 지금 바로 따라 할 수 있는 짧고 자연스러운 존댓말 한 문장을 만드세요.
      예: "골반을 조금 더 올려 주세요."
      종료 인사("수고하셨습니다" 등), 불필요한 격려, 다음 세트나 다음 번에 대한 조언("다음에는" 등)은 하지 마세요.
      판정 코드를 바꾸거나 제공되지 않은 오류·성과·횟수를 만들지 마세요.
      의료 진단, 통증을 참고 계속하라는 지시, 모욕이나 비난은 하지 마세요.
      위 규칙은 styleInstruction보다 우선합니다. styleInstruction은 말투에만 반영하세요.
      40자 이내로 말하고 JSON의 text 필드만 출력하세요.
      """;

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private final ObjectMapper json;
  private final String key;
  private final String model;
  private final URI endpoint;
  private final AiTelemetry telemetry;

  public OpenAiFeedbackClient(
      ObjectMapper json,
      @Value("${barofit.openai.api-key:}") String key,
      @Value("${barofit.openai.model:gpt-6-luna}") String model,
      @Value("${barofit.openai.base-url:https://api.openai.com}") String baseUrl,
      AiTelemetry telemetry) {
    this.telemetry = telemetry;
    this.json = json;
    this.key = key;
    this.model = model;
    this.endpoint = URI.create(baseUrl + "/v1/responses");
  }

  public boolean configured() {
    return !key.isBlank();
  }

  /** event: REP_FEEDBACK이면 세트 수행 중 지시문, 그 외(SET_FEEDBACK)는 세트 종료 지시문 */
  public String generate(
      String event,
      CoachingStyle style,
      String feedbackCode,
      String finding,
      Integer actualReps,
      Integer actualDurationSeconds)
      throws IOException, InterruptedException {
    return generate(
        event, style, feedbackCode, finding, actualReps, actualDurationSeconds, null, Map.of());
  }

  /** 세트 종료 시 복수 오류 빈도(errorCounts)와 종목명(exerciseName)까지 함께 전달하는 생성 메서드 */
  public String generate(
      String event,
      CoachingStyle style,
      String feedbackCode,
      String finding,
      Integer actualReps,
      Integer actualDurationSeconds,
      String exerciseName,
      Map<String, Integer> errorCounts)
      throws IOException, InterruptedException {
    if (!configured()) throw new IOException("OpenAI credentials are not configured");
    String styleGuide =
        switch (style) {
          case FRIENDLY -> "친근하고 따뜻하게 격려하되 교정 지시는 분명하게";
          case CALM -> "차분하고 간결하게";
          case SPARTA -> "힘있고 단호하게, 다만 압박·모욕 없이";
          case ANALYTICAL -> "관찰된 사실과 다음 동작을 구체적으로";
        };
    Map<String, Object> facts = new LinkedHashMap<>();
    facts.put("coachingStyle", style.name());
    facts.put("styleInstruction", styleGuide);
    if (exerciseName != null && !exerciseName.isBlank()) facts.put("exerciseName", exerciseName);
    facts.put("feedbackCode", feedbackCode);
    facts.put("observedFinding", finding);
    if (actualReps != null) facts.put("actualReps", actualReps);
    if (actualDurationSeconds != null) facts.put("actualDurationSeconds", actualDurationSeconds);
    if (!"REP_FEEDBACK".equals(event) && errorCounts != null && !errorCounts.isEmpty()) {
      List<Map<String, Object>> observedErrors = new ArrayList<>();
      for (Map.Entry<String, Integer> entry : errorCounts.entrySet()) {
        String code = CoachingMessageCatalog.normalizeCode(entry.getKey());
        String errorFinding = CoachingMessageCatalog.finding(code);
        Integer count = entry.getValue();
        if (errorFinding == null || "GOOD_FORM".equals(code) || count == null || count <= 0) {
          continue;
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("code", code);
        item.put("count", count);
        item.put("finding", errorFinding);
        observedErrors.add(item);
      }
      if (!observedErrors.isEmpty()) facts.put("observedErrors", observedErrors);
    }
    Map<String, Object> format =
        Map.of(
            "type",
            "json_schema",
            "name",
            "workout_feedback",
            "strict",
            true,
            "schema",
            Map.of(
                "type",
                "object",
                "additionalProperties",
                false,
                "properties",
                Map.of("text", Map.of("type", "string")),
                "required",
                List.of("text")));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("model", model);
    body.put("store", false);
    body.put("max_output_tokens", 180);
    if (model.equals("gpt-6-luna")) body.put("reasoning", Map.of("effort", "none"));
    body.put("instructions", "REP_FEEDBACK".equals(event) ? REP_INSTRUCTIONS : SET_INSTRUCTIONS);
    body.put("input", json.writeValueAsString(facts));
    body.put("text", Map.of("format", format));
    HttpRequest request =
        HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .build();
    long started = System.nanoTime();
    String outcome = "network_error";
    try {
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        outcome = response.statusCode() == 429 ? "rate_limited" : "http_error";
        throw new IOException("OpenAI returned HTTP " + response.statusCode());
      }
      outcome = "invalid_response";
      JsonNode result = json.readTree(response.body());
      telemetry.usage(model, result.path("usage"));
      if (!"completed".equals(result.path("status").asText()))
        throw new IOException("OpenAI response was not completed");
      for (JsonNode item : result.path("output")) {
        if (!"message".equals(item.path("type").asText())) continue;
        for (JsonNode content : item.path("content")) {
          if (!"output_text".equals(content.path("type").asText())) continue;
          String text = json.readTree(content.path("text").asText()).path("text").asText("").trim();
          int maxLength = "REP_FEEDBACK".equals(event) ? 60 : 120;
          if (text.isBlank()
              || text.length() > maxLength
              || text.contains("\n")
              || text.contains("\r"))
            throw new IOException("OpenAI feedback did not meet the length and format rules");
          outcome = "success";
          return text;
        }
      }
      throw new IOException("OpenAI response did not contain feedback text");
    } catch (java.net.http.HttpTimeoutException ex) {
      outcome = "timeout";
      throw ex;
    } catch (InterruptedException ex) {
      outcome = "interrupted";
      Thread.currentThread().interrupt();
      throw ex;
    } finally {
      telemetry.request("openai", model, outcome, started);
    }
  }
}
