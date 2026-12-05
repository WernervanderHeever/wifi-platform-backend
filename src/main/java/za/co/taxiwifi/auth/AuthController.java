package za.co.taxiwifi.auth;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import za.co.taxiwifi.common.ApiException;
import za.co.taxiwifi.common.AppProperties;
import za.co.taxiwifi.common.PhoneNumbers;
import za.co.taxiwifi.common.security.CurrentUser;
import za.co.taxiwifi.common.security.JwtService;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final OtpService otp;
    private final JwtService jwt;
    private final JdbcClient jdbc;
    private final AppProperties props;

    public AuthController(OtpService otp, JwtService jwt, JdbcClient jdbc, AppProperties props) {
        this.otp = otp;
        this.jwt = jwt;
        this.jdbc = jdbc;
        this.props = props;
    }

    public record OtpRequest(@NotBlank String phone) {}

    public record VerifyRequest(@NotBlank String phone, @NotBlank @Pattern(regexp = "\\d{6}") String otp) {}

    public record UserView(UUID id, String phone, String role) {}

    public record LoginResponse(String token, UserView user) {}

    record UserRow(UUID id, String phone, String role, String status) {}

    public record MeResponse(UUID id, String phone, String role, String status, OffsetDateTime createdAt) {}

    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> requestOtp(@Valid @RequestBody OtpRequest req) {
        String phone = PhoneNumbers.normalise(req.phone());
        String code = otp.issue(phone);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sent", true);
        body.put("expiresInSec", props.otp().ttl().toSeconds());
        if (props.otp().exposeInResponse()) {
            body.put("devOtp", code);
        }
        return body;
    }

    @PostMapping("/otp/verify")
    public LoginResponse verifyOtp(@Valid @RequestBody VerifyRequest req) {
        String phone = PhoneNumbers.normalise(req.phone());
        otp.verify(phone, req.otp());

        String role = props.adminPhoneSet().contains(phone) ? "admin" : "commuter";
        UserRow user = jdbc.sql("""
                INSERT INTO users (phone, role, last_login_at) VALUES (:phone, :role, now())
                ON CONFLICT (phone) DO UPDATE
                  SET last_login_at = now(),
                      role = CASE WHEN EXCLUDED.role = 'admin' THEN 'admin' ELSE users.role END
                RETURNING id, phone, role, status
                """)
                .param("phone", phone)
                .param("role", role)
                .query(UserRow.class)
                .single();

        if ("blocked".equals(user.status())) {
            throw ApiException.forbidden();
        }
        return new LoginResponse(jwt.issue(user.id(), user.role()), new UserView(user.id(), user.phone(), user.role()));
    }

    @GetMapping("/me")
    public MeResponse me(@AuthenticationPrincipal Jwt principal) {
        return jdbc.sql("SELECT id, phone, role, status, created_at FROM users WHERE id = :id")
                .param("id", CurrentUser.id(principal))
                .query(MeResponse.class)
                .optional()
                .orElseThrow(() -> ApiException.notFound("User not found"));
    }
}
