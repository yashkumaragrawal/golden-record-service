package com.helio.goldenrecord.config;

import org.springframework.http.HttpStatus;

/** Who is calling. The tenant always comes from the API key, never from the request. */
public record Caller(String tenant, Role role) {
    public enum Role { ADMIN, AGENT }

    public static final String ATTRIBUTE = Caller.class.getName();

    public void requireAdmin() {
        if (role != Role.ADMIN) throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_ROLE_REQUIRED");
    }
}
