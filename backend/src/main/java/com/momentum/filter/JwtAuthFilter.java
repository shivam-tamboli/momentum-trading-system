package com.momentum.filter;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;

// Resolves the caller's Supabase email once per request and stores it as the authentication
// principal, so every controller can check "who is this request actually from" via
// SecurityContextHolder instead of each one independently re-verifying the token against
// Supabase (see UserAuthorizationService — used by every controller with a userId path variable
// to reject requests for someone else's account).
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);

    private static final String BEARER_PREFIX = "Bearer ";

    @Value("${supabase.url}")
    private String supabaseUrl;

    @Value("${supabase.anon-key}")
    private String supabaseAnonKey;

    private final RestTemplate restTemplate;

    public JwtAuthFilter(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/admin/") || request.getRequestURI().equals("/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                     HttpServletResponse response,
                                     FilterChain filterChain) throws ServletException, IOException {

        String authHeader = request.getHeader("Authorization");

        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            writeError(response, HttpStatus.UNAUTHORIZED, "Missing or invalid Authorization header");
            return;
        }

        String token = authHeader.substring(BEARER_PREFIX.length());

        String email = resolveEmail(token);
        if (email == null) {
            writeError(response, HttpStatus.UNAUTHORIZED, "Invalid or expired token");
            return;
        }

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(email, null, Collections.emptyList());
        SecurityContextHolder.getContext().setAuthentication(authentication);

        filterChain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }

    private String resolveEmail(String token) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Authorization", BEARER_PREFIX + token);
            headers.set("apikey", supabaseAnonKey);
            HttpEntity<Void> entity = new HttpEntity<>(headers);

            ResponseEntity<SupabaseUserResponse> supabaseResponse = restTemplate.exchange(
                    supabaseUrl + "/auth/v1/user",
                    HttpMethod.GET,
                    entity,
                    SupabaseUserResponse.class
            );

            SupabaseUserResponse body = supabaseResponse.getBody();
            if (!supabaseResponse.getStatusCode().is2xxSuccessful() || body == null || body.email() == null) {
                return null;
            }
            return body.email();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403) {
                // Supabase answers a bad or expired user token with 403 "bad_jwt", which is normal
                // and stays quiet. A 401/403 that mentions the API key means this backend's own
                // SUPABASE_ANON_KEY is wrong or missing, which logs every user out.
                if (e.getResponseBodyAsString().contains("API key")) {
                    log.warn("Supabase rejected this backend's API key (HTTP {}); check SUPABASE_ANON_KEY",
                            status);
                }
                return null;
            }
            log.warn("Supabase token check failed: HTTP {} from /auth/v1/user", status);
            return null;
        } catch (RestClientException e) {
            // Timeouts, DNS failures, refused connections: Supabase was never asked properly.
            log.warn("Supabase token check failed: {}", e.getMessage());
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SupabaseUserResponse(String id, String email) {
    }
}
