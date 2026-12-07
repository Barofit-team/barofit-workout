package com.barofit.workout;

import com.barofit.common.error.BusinessException;
import java.util.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/workout-sessions/engagement")
public class WeeklyEngagementController {
  private final WeeklyEngagementService service;

  public WeeklyEngagementController(WeeklyEngagementService service) {
    this.service = service;
  }

  private UUID user(Jwt jwt) {
    if (jwt == null) throw new BusinessException(WorkoutErrorCode.AUTHENTICATION_REQUIRED);
    return UUID.fromString(jwt.getSubject());
  }

  @GetMapping
  public WeeklyEngagementService.State get(@AuthenticationPrincipal Jwt jwt) {
    return service.read(user(jwt), jwt.getTokenValue());
  }

  @PostMapping("/visit")
  public WeeklyEngagementService.State visit(@AuthenticationPrincipal Jwt jwt) {
    return service.visit(user(jwt), jwt.getTokenValue());
  }

  public record Device(String token) {}

  @PutMapping("/device")
  public void device(@AuthenticationPrincipal Jwt jwt, @RequestBody Device input) {
    service.device(user(jwt), input.token());
  }

  @DeleteMapping("/device")
  public void removeDevice(@AuthenticationPrincipal Jwt jwt, @RequestBody Device input) {
    service.unregister(user(jwt), input.token());
  }

  @PostMapping("/celebrations/{id}/claim")
  public Map<String, Boolean> claim(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
    return Map.of("show", service.claim(user(jwt), id));
  }
}
