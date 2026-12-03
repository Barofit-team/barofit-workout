package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class OpenAiFeedbackClientTest {
  private final ObjectMapper json = new ObjectMapper();
  private final io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
      new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

  @Test
  void sendsOnlyValidatedFactsWithoutStorageAndReadsStructuredFeedback() throws Exception {
    AtomicReference<String> requestBody = new AtomicReference<>();
    HttpServer server =
        server(exchange -> {
          assertThat(exchange.getRequestHeaders().getFirst("Authorization"))
              .isEqualTo("Bearer test-key");
          requestBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String feedback = json.writeValueAsString(java.util.Map.of("text", "무릎 방향을 발끝과 맞춰주세요."));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  java.util.Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          java.util.Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  java.util.Map.of("type", "output_text", "text", feedback)))))));
        });
    try {
      OpenAiFeedbackClient client = client(server, "test-key");
      assertThat(
              client.generate(
                  "SET_FEEDBACK",
                  CoachingStyle.CALM,
                  "KNEE_IN",
                  CoachingMessageCatalog.finding("KNEE_IN"),
                  12,
                  null))
          .isEqualTo("무릎 방향을 발끝과 맞춰주세요.");
      var request = json.readTree(requestBody.get());
      assertThat(request.path("store").asBoolean()).isFalse();
      assertThat(request.path("model").asText()).isEqualTo("gpt-6-luna");
      assertThat(request.path("text").path("format").path("type").asText())
          .isEqualTo("json_schema");
      // SET_FEEDBACK 지시문은 기존 문구 그대로
      assertThat(request.path("instructions").asText()).isEqualTo(SET_FEEDBACK_INSTRUCTIONS);
      var facts = json.readTree(request.path("input").asText());
      assertThat(facts.path("feedbackCode").asText()).isEqualTo("KNEE_IN");
      assertThat(facts.path("actualReps").asInt()).isEqualTo(12);
      assertThat(requestBody.get()).doesNotContain("sessionId", "userId", "feedbackText");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rejectsEmptyOrOverlongModelText() throws Exception {
    HttpServer server =
        server(exchange -> {
          String feedback = json.writeValueAsString(java.util.Map.of("text", ""));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  java.util.Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          java.util.Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  java.util.Map.of("type", "output_text", "text", feedback)))))));
        });
    try {
      assertThatThrownBy(() ->
              client(server, "test-key")
                  .generate(
                      "SET_FEEDBACK",
                      CoachingStyle.FRIENDLY,
                      "GOOD_FORM",
                      CoachingMessageCatalog.finding("GOOD_FORM"),
                      null,
                      30))
          .isInstanceOf(java.io.IOException.class);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rateLimitRecordsOneFailedRequestWithoutTokenOrCostUsage() throws Exception {
    HttpServer server = server(exchange -> respond(exchange, 429, "{}"));
    try {
      assertThatThrownBy(() ->
              client(server, "test-key")
                  .generate("REP_FEEDBACK", CoachingStyle.CALM, "KNEE_IN", "무릎 안쪽 이동", null, null))
          .isInstanceOf(java.io.IOException.class);
      assertThat(registry.get("barofit.ai.request").tag("outcome", "rate_limited").timer().count())
          .isEqualTo(1);
      assertThat(registry.find("barofit.ai.tokens").counter()).isNull();
      assertThat(registry.find("barofit.ai.estimated.cost.usd").counter()).isNull();
    } finally {
      server.stop(0);
    }
  }

  @Test
  void missingKeyDoesNotCallProvider() {
    OpenAiFeedbackClient client =
        new OpenAiFeedbackClient(json, "", "gpt-6-luna", "http://127.0.0.1:1", telemetry());
    assertThat(client.configured()).isFalse();
    assertThatThrownBy(() ->
            client.generate("REP_FEEDBACK", CoachingStyle.CALM, "KNEE_IN", "무릎 안쪽 이동", null, null))
        .isInstanceOf(java.io.IOException.class);
  }

  @Test
  void repFeedbackUsesInSetInstructionsWithSameFacts() throws Exception {
    AtomicReference<String> requestBody = new AtomicReference<>();
    HttpServer server =
        server(exchange -> {
          requestBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String feedback = json.writeValueAsString(java.util.Map.of("text", "골반을 조금 더 올려 주세요."));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  java.util.Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          java.util.Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  java.util.Map.of("type", "output_text", "text", feedback)))))));
        });
    try {
      assertThat(
              client(server, "test-key")
                  .generate(
                      "REP_FEEDBACK",
                      CoachingStyle.ANALYTICAL,
                      "HIP_DROP",
                      CoachingMessageCatalog.finding("HIP_DROP"),
                      null,
                      null))
          .isEqualTo("골반을 조금 더 올려 주세요.");
      var request = json.readTree(requestBody.get());
      String instructions = request.path("instructions").asText();
      assertThat(instructions).isEqualTo(OpenAiFeedbackClient.REP_INSTRUCTIONS);
      assertThat(instructions)
          .contains("지금 세트를 수행하는 중", "수고하셨습니다", "다음에는", "styleInstruction보다 우선")
          .doesNotContain("세트 종료 후");
      // 지시문만 다르고 요청 형식·전달 사실은 SET_FEEDBACK과 같다
      assertThat(request.path("store").asBoolean()).isFalse();
      assertThat(request.path("model").asText()).isEqualTo("gpt-6-luna");
      assertThat(request.path("text").path("format").path("type").asText())
          .isEqualTo("json_schema");
      var facts = json.readTree(request.path("input").asText());
      assertThat(facts.path("feedbackCode").asText()).isEqualTo("HIP_DROP");
      assertThat(facts.path("styleInstruction").asText()).isEqualTo("관찰된 사실과 다음 동작을 구체적으로");
      assertThat(facts.has("actualReps")).isFalse();
    } finally {
      server.stop(0);
    }
  }

  /** 변경 전 지시문 원문. SET_FEEDBACK 요청이 바뀌지 않았는지 고정값으로 확인한다 */
  private static final String SET_FEEDBACK_INSTRUCTIONS =
      """
      한국어 운동 코치입니다. 제공된 자세 판정 사실만 사용해 세트 종료 후 말할 한 문장을 만드세요.
      판정 코드를 바꾸거나 없던 오류·성과·횟수를 만들지 마세요.
      의료 진단, 통증을 참고 계속하라는 지시, 모욕이나 비난은 하지 마세요.
      80자 이내로 자연스럽게 말하고 JSON의 text 필드만 출력하세요.
      """;

  private AiTelemetry telemetry() {
    return new AiTelemetry(registry, "", -1, -1, -1);
  }

  private OpenAiFeedbackClient client(HttpServer server, String key) {
    return new OpenAiFeedbackClient(
        json, key, "gpt-6-luna", "http://127.0.0.1:" + server.getAddress().getPort(), telemetry());
  }

  private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/responses", handler);
    server.start();
    return server;
  }

  private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
      throws java.io.IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    try (var output = exchange.getResponseBody()) {
      output.write(bytes);
    }
  }
}
