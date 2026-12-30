package org.cj.server.auth.dto;

import org.cj.server.auth.entity.User;

/**
 * Response body for sign-in and refresh: who you are, plus the access token to send as
 * {@code Authorization: Bearer <accessToken>}. The refresh token is never in a body: it travels
 * only as an httpOnly cookie, so page scripts can't read it.
 */
public record AuthResponse(UserResponse user, String accessToken) {

    public static AuthResponse of(User user, String accessToken) {
        return new AuthResponse(UserResponse.from(user), accessToken);
    }
}
