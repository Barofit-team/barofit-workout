package com.barofit.workout;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.*;

@Component
public class EngagementPushClient {
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private final ObjectMapper json;
  private final String accessToken;
  private final URI endpoint;

  public EngagementPushClient(
      ObjectMapper json,
      @Value("${barofit.push.access-token:}") String token,
      @Value("${barofit.push.endpoint:https://exp.host/--/api/v2/push/send}") String endpoint) {
    this.json = json;
    this.accessToken = token;
    this.endpoint = URI.create(endpoint);
  }

  public record Result(boolean accepted, boolean invalidDevice) {}

  public Result send(
      String device, String title, String body, UUID user, UUID notification, boolean postpone) {
    try {
      var data =
          Map.of(
              "route",
              postpone ? "/plan-postpone" : "/today-routine",
              "owner",
              user.toString(),
              "notificationId",
              notification.toString());
      var builder =
          HttpRequest.newBuilder(endpoint)
              .timeout(Duration.ofSeconds(8))
              .header("Content-Type", "application/json");
      if (!accessToken.isBlank()) builder.header("Authorization", "Bearer " + accessToken);
      var response =
          http.send(
              builder
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          json.writeValueAsString(
                              Map.of(
                                  "to", device, "title", title, "body", body, "sound", "default",
                                  "data", data))))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) return new Result(false, false);
      JsonNode ticket = json.readTree(response.body()).path("data");
      return new Result(
          "ok".equals(ticket.path("status").asText()),
          "DeviceNotRegistered".equals(ticket.path("details").path("error").asText()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Result(false, false);
    } catch (Exception e) {
      return new Result(false, false);
    }
  }
}
