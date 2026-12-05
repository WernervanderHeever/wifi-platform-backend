package za.co.taxiwifi.common.security;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.core.convert.converter.Converter;

import za.co.taxiwifi.common.AppProperties;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    JwtDecoder jwtDecoder(JwtService jwtService) {
        return jwtService.decoder();
    }

    /** Turns the "role" claim into a ROLE_x authority so @PreAuthorize("hasRole('ADMIN')") works. */
    static Converter<Jwt, AbstractAuthenticationToken> roleConverter() {
        return jwt -> {
            String role = jwt.getClaimAsString("role");
            var authorities = role == null
                    ? List.<SimpleGrantedAuthority>of()
                    : List.of(new SimpleGrantedAuthority("ROLE_" + role.toUpperCase()));
            return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
        };
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JdbcClient jdbc, StringRedisTemplate redis,
                                            AppProperties props) throws Exception {
        // Created here (not as @Component beans) so Spring Boot doesn't also register them a second time.
        var rateLimit = new RateLimitFilter(redis, props.rateLimit().perMinute(), props.rateLimit().otpPerMinute());
        var deviceAuth = new DeviceAuthenticationFilter(jdbc);

        http
            .csrf(csrf -> csrf.disable()) // stateless JSON API, no cookies
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/health/**", "/actuator/health", "/error").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/otp/**").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/geo/vehicles/**", "/api/geo/ws").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/billing/bundles").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/billing/webhooks/**").permitAll()
                .anyRequest().authenticated())
            .oauth2ResourceServer(o -> o
                .jwt(jwt -> jwt.jwtAuthenticationConverter(roleConverter()))
                .authenticationEntryPoint((req, res, ex) ->
                    JsonErrorWriter.write(res, 401, "unauthorized", "Authentication required"))
                .accessDeniedHandler((req, res, ex) ->
                    JsonErrorWriter.write(res, 403, "forbidden", "Not allowed")))
            .exceptionHandling(e -> e
                .authenticationEntryPoint((req, res, ex) ->
                    JsonErrorWriter.write(res, 401, "unauthorized", "Authentication required"))
                .accessDeniedHandler((req, res, ex) ->
                    JsonErrorWriter.write(res, 403, "forbidden", "Not allowed")))
            // Rate limiting runs before any authentication work; device auth runs after the
            // bearer-token filter (device requests carry no Authorization header, so it's a no-op for them).
            .addFilterBefore(rateLimit, BearerTokenAuthenticationFilter.class)
            .addFilterAfter(deviceAuth, BearerTokenAuthenticationFilter.class);
        return http.build();
    }
}
