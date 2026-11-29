package com.contentanalytics.security;

import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider tokenProvider;
    private final TokenSessionValidator sessionValidator;
    private static final String USER_ID_ATTRIBUTE = "userId";
    private static final String EMAIL_ATTRIBUTE = "email";
    private static final String ACCESS_TOKEN_COOKIE = "accessToken";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        // Never inherit an authentication from a previous request on a reused thread.
        SecurityContextHolder.clearContext();

        try {
            // A browser normally has both a Bearer token in memory and an HttpOnly
            // accessToken cookie. After another tab rotates the refresh token, the
            // in-memory copy can be stale while the cookie is current. Try both in
            // order so a stale header does not produce a spurious 401.
            String token = findValidToken(request);

            if (token != null) {
                String username = tokenProvider.getUsernameFromToken(token);
                Claims claims = tokenProvider.getClaimsFromToken(token);

                // Create authentication object
                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(username, null, new ArrayList<>());

                // Store user info in authentication details
                Map<String, Object> details = new HashMap<>();
                details.put(USER_ID_ATTRIBUTE, claims.get("userId"));
                details.put(EMAIL_ATTRIBUTE, claims.get("email"));
                details.put("username", username);

                authentication.setDetails(details);

                // Set authentication in security context
                SecurityContextHolder.getContext().setAuthentication(authentication);
                log.debug("Set Spring Security authentication for user: {}", username);
            }
        } catch (Exception e) {
            log.error("Could not set user authentication in security context", e);
        }

        // Continue with filter chain
        filterChain.doFilter(request, response);
    }

    /**
     * Find the first usable access token on the request.
     *
     * Order of precedence:
     *
     *   {@code Authorization: Bearer TOKEN} header - used by non-browser clients
     * (curl, mobile apps, service-to-service calls)
     * {@code accessToken} HTTP-only cookie - the primary mechanism for browsers,
     * because it cannot be read by injected JavaScript
     *
     * A header that is present but stale must not shadow a valid cookie. This is
     * common when two browser tabs share one refresh-token family: one tab rotates
     * the token while the other still holds the previous in-memory access token.
     */
    private String findValidToken(HttpServletRequest request) {
        for (String token : candidateTokens(request)) {
            try {
                // A valid signature is not sufficient: the user must still be ACTIVE
                // and the token version must still match what is in the database.
                if (tokenProvider.validateToken(token)
                        && tokenProvider.isAccessToken(token)
                        && sessionValidator.isValidSession(token)) {
                    return token;
                }
            } catch (RuntimeException e) {
                log.debug("Ignoring unusable token candidate", e);
            }
        }
        return null;
    }

    private List<String> candidateTokens(HttpServletRequest request) {
        List<String> tokens = new ArrayList<>(2);
        String bearerToken = request.getHeader(HttpHeaders.AUTHORIZATION);

        if (bearerToken != null && bearerToken.startsWith("Bearer ")) {
            String headerToken = bearerToken.substring(7);
            if (!headerToken.isBlank()) {
                tokens.add(headerToken);
            }
        }

        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (ACCESS_TOKEN_COOKIE.equals(cookie.getName()) && cookie.getValue() != null
                        && !cookie.getValue().isBlank()) {
                    tokens.add(cookie.getValue());
                    break;
                }
            }
        }

        return tokens;
    }

}
