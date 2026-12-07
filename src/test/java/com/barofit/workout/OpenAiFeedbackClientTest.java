package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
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
          String feedback = json.writeValueAsString(Map.of("text", "무릎 방향을 발끝과 맞춰주세요."));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  Map.of("type", "output_text", "text", feedback)))))));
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
      assertThat(request.path("instructions").asText())
          .isEqualTo(OpenAiFeedbackClient.SET_INSTRUCTIONS);
      var facts = json.readTree(request.path("input").asText());
      assertThat(facts.path("feedbackCode").asText()).isEqualTo("KNEE_IN");
      assertThat(facts.path("actualReps").asInt()).isEqualTo(12);
      assertThat(requestBody.get()).doesNotContain("sessionId", "userId", "feedbackText");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void setFeedbackIncludesValidatedMultiErrorSummaryAndExerciseName() throws Exception {
    AtomicReference<String> requestBody = new AtomicReference<>();
    HttpServer server =
        server(exchange -> {
          requestBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String feedback =
              json.writeValueAsString(
                  Map.of("text", "푸시업 12회 잘 마쳤어요. 다음 세트에서는 골반 처짐과 팔꿈치 깊이를 신경 써 보세요."));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  Map.of("type", "output_text", "text", feedback)))))));
        });
    try {
      Map<String, Integer> errors = new LinkedHashMap<>();
      errors.put("HIP_DROP", 5);
      errors.put("ELBOW_SHALLOW", 2);
      errors.put("UNKNOWN", 9);
      String result =
          client(server, "test-key")
              .generate(
                  "SET_FEEDBACK",
                  CoachingStyle.FRIENDLY,
                  "HIP_DROP",
                  CoachingMessageCatalog.finding("HIP_DROP"),
                  12,
                  null,
                  "푸시업",
                  errors);
      assertThat(result).contains("푸시업 12회");
      var request = json.readTree(requestBody.get());
      var facts = json.readTree(request.path("input").asText());
      assertThat(facts.path("exerciseName").asText()).isEqualTo("푸시업");
      assertThat(facts.path("observedErrors")).hasSize(2);
      assertThat(facts.path("observedErrors").get(0).path("code").asText()).isEqualTo("HIP_DROP");
      assertThat(facts.path("observedErrors").get(0).path("count").asInt()).isEqualTo(5);
      assertThat(facts.path("observedErrors").get(1).path("code").asText())
          .isEqualTo("ELBOW_SHALLOW");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rejectsEmptyOrOverlongModelText() throws Exception {
    HttpServer server =
        server(exchange -> {
          String feedback = json.writeValueAsString(Map.of("text", ""));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  Map.of("type", "output_text", "text", feedback)))))));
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
          String feedback = json.writeValueAsString(Map.of("text", "골반을 조금 더 올려 주세요."));
          respond(
              exchange,
              200,
              json.writeValueAsString(
                  Map.of(
                      "status",
                      "completed",
                      "output",
                      java.util.List.of(
                          Map.of(
                              "type",
                              "message",
                              "content",
                              java.util.List.of(
                                  Map.of("type", "output_text", "text", feedback)))))));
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
      assertThat(request.path("store").asBoolean()).isFalse();
      assertThat(request.path("model").asText()).isEqualTo("gpt-6-luna");
      assertThat(request.path("text").path("format").path("type").asText())
          .isEqualTo("json_schema");
      var facts = json.readTree(request.path("input").asText());
      assertThat(facts.path("feedbackCode").asText()).isEqualTo("HIP_DROP");
      assertThat(facts.path("styleInstruction").asText()).isEqualTo("관찰된 사실과 다음 동작을 구체적으로");
      assertThat(facts.has("actualReps")).isFalse();
      assertThat(facts.has("observedErrors")).isFalse();
    } finally {
      server.stop(0);
    }
  }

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
