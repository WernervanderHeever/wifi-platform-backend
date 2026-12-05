package za.co.taxiwifi.common.security;

import java.util.UUID;

/** The authenticated router behind a device request. Inject with {@code @AuthenticationPrincipal}. */
public record RouterPrincipal(UUID id, String serial) {}
