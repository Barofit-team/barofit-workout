package com.barofit.workout;

import com.barofit.common.error.BusinessException;
import java.time.*;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@Component
public class EngagementIdentityClient {
  private final RestClient client;

  public EngagementIdentityClient(
      @Value("${barofit.identity.base-url:http://localhost:3004}") String base) {
    var f =
        new JdkClientHttpRequestFactory(
            java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    f.setReadTimeout(Duration.ofSeconds(3));
    client = RestClient.builder().baseUrl(base).requestFactory(f).build();
  }

  public record Profile(LocalDate joinedOn, int goal) {}

  public Profile fetch(UUID user, String token) {
    JsonNode me =
        client
            .get()
            .uri("/api/v1/users/me")
            .headers(h -> h.setBearerAuth(token))
            .retrieve()
            .body(JsonNode.class);
    if (me == null
        || !user.toString().equals(me.path("id").asText())
        || !me.path("isOnboarded").asBoolean()
        || !me.path("createdAt").isTextual())
      throw new BusinessException(WorkoutErrorCode.INVALID_WORKOUT, "가입일과 온보딩 정보가 필요합니다.");
    int goal = me.path("profile").path("weeklyWorkoutDays").asInt();
    if (goal == 2) goal = 3;
    if (goal < 3 || goal > 6) throw new BusinessException(WorkoutErrorCode.INVALID_WORKOUT);
    return new Profile(
        Instant.parse(me.path("createdAt").asText())
            .atZone(WeeklyEngagementPolicy.SEOUL)
            .toLocalDate(),
        goal);
  }
}
