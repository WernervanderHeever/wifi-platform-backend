package za.co.taxiwifi.common.security;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import za.co.taxiwifi.common.Hashing;

/**
 * Routers authenticate with {@code X-Device-Id: <serial>} and {@code X-Device-Key: <key>}.
 * Only the SHA-256 of the key is stored. A request carrying device headers with wrong
 * credentials is rejected immediately; requests without them pass through untouched.
 */
public class DeviceAuthenticationFilter extends OncePerRequestFilter {

    public static final String DEVICE_ID_HEADER = "X-Device-Id";
    public static final String DEVICE_KEY_HEADER = "X-Device-Key";

    private final JdbcClient jdbc;

    public DeviceAuthenticationFilter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record RouterRow(UUID id, String serial, String apiKeyHash, String status) {}

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String serial = request.getHeader(DEVICE_ID_HEADER);
        String key = request.getHeader(DEVICE_KEY_HEADER);
        if (serial == null && key == null) {
            chain.doFilter(request, response);
            return;
        }
        if (serial == null || key == null) {
            JsonErrorWriter.write(response, 401, "device_auth", "Device credentials required");
            return;
        }

        RouterRow router = jdbc.sql("SELECT id, serial, api_key_hash, status FROM routers WHERE serial = :serial")
                .param("serial", serial)
                .query(RouterRow.class)
                .optional()
                .orElse(null);

        if (router == null || !Hashing.constantTimeEquals(router.apiKeyHash(), Hashing.sha256Hex(key))) {
            JsonErrorWriter.write(response, 401, "device_auth", "Invalid device credentials");
            return;
        }
        if ("disabled".equals(router.status())) {
            JsonErrorWriter.write(response, 403, "forbidden", "Router disabled");
            return;
        }

        var auth = new UsernamePasswordAuthenticationToken(
                new RouterPrincipal(router.id(), router.serial()), null,
                List.of(new SimpleGrantedAuthority("ROLE_DEVICE")));
        SecurityContextHolder.getContext().setAuthentication(auth);
        chain.doFilter(request, response);
    }
}
