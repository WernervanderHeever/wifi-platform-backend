package za.co.taxiwifi.common.security;

import java.util.UUID;

import org.springframework.security.oauth2.jwt.Jwt;

/** Helpers for reading the logged-in user from a {@code @AuthenticationPrincipal Jwt}. */
public final class CurrentUser {

    private CurrentUser() {}

    public static UUID id(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }

    public static String role(Jwt jwt) {
        return jwt.getClaimAsString("role");
    }

    public static boolean isAdmin(Jwt jwt) {
        return "admin".equals(role(jwt));
    }
}
