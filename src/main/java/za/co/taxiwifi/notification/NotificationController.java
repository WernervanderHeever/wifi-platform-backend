package za.co.taxiwifi.notification;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import za.co.taxiwifi.common.security.CurrentUser;

@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    public record PushTokenRequest(
            @NotBlank @Size(max = 4096) String token,
            @NotBlank @Pattern(regexp = "android|ios|web") String platform) {}

    @PostMapping("/push-tokens")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void registerPushToken(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PushTokenRequest req) {
        notifications.registerPushToken(CurrentUser.id(jwt), req.token(), req.platform());
    }
}
