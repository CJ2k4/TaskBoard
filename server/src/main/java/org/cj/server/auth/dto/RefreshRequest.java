package org.cj.server.auth.dto;

import jakarta.validation.constraints.NotBlank;

/** Body of {@code POST /api/auth/refresh} and {@code /logout}: the long-lived refresh token. */
public record RefreshRequest(@NotBlank String refreshToken) {
}
