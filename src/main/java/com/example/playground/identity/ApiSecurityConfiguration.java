package com.example.playground.identity;

import com.example.playground.api.ApiException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
class ApiSecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, SessionService sessions,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        return http
                // The API accepts credentials only via the Authorization header.
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(routes -> routes
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/users", "/api/v1/users/verify-phone",
                                "/api/v1/auth/sessions").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
                                "/actuator/health/readiness").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, failure) ->
                                unauthorized(request, response, errors))
                        .accessDeniedHandler((request, response, failure) -> writeFailure(request, response, errors,
                                403, "FORBIDDEN", "Access is forbidden.")))
                .addFilterBefore(new BearerTokenFilter(sessions, errors), AnonymousAuthenticationFilter.class)
                .build();
    }

    private static void unauthorized(HttpServletRequest request, HttpServletResponse response,
                                     HandlerExceptionResolver errors) {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        writeFailure(request, response, errors, 401, "AUTHENTICATION_REQUIRED", "A valid bearer token is required.");
    }

    private static void writeFailure(HttpServletRequest request, HttpServletResponse response,
                                     HandlerExceptionResolver errors, int status, String code, String message) {
        response.setStatus(status);
        errors.resolveException(request, response, null, new ApiException(status, code, message));
    }

    private static class BearerTokenFilter extends OncePerRequestFilter {
        private static final String BEARER_PREFIX = "Bearer ";
        private final SessionService sessions;
        private final HandlerExceptionResolver errors;

        BearerTokenFilter(SessionService sessions, HandlerExceptionResolver errors) {
            this.sessions = sessions;
            this.errors = errors;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            List<String> headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
            if (headers.isEmpty()) {
                chain.doFilter(request, response);
                return;
            }

            String header = headers.getFirst();
            if (headers.size() != 1 || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
                    || !IdentitySecrets.validSessionToken(header.substring(BEARER_PREFIX.length()))) {
                unauthorized(request, response, errors);
                return;
            }

            byte[] tokenHash = IdentitySecrets.digest(header.substring(BEARER_PREFIX.length()));
            UUID userId;
            try {
                userId = sessions.authenticate(tokenHash).orElse(null);
            } catch (DataAccessException failure) {
                writeFailure(request, response, errors, 503, "SERVICE_UNAVAILABLE",
                        "Authentication is temporarily unavailable.");
                return;
            }
            if (userId == null) {
                unauthorized(request, response, errors);
                return;
            }

            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(userId, tokenHash, List.of()));
            SecurityContextHolder.setContext(context);
            chain.doFilter(request, response);
        }
    }
}
