package com.contentanalytics.util;

import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class CookieUtil {

    @Value("${server.servlet.context-path:}")
    private String contextPath;

    @Value("${app.cors.allowed-origins}")
    private String allowedOrigins;

    /**
     * Set the access token in an HTTP-only cookie.
     *
     * Storing the access token in a cookie (rather than returning it in the response body for
     * the frontend to keep in {@code localStorage}) means a successful XSS attack cannot read
     * it, which is the primary advantage of cookie-based JWT auth.
     *
     * Locally the SPA and API are both on {@code localhost}, so {@code Lax} is enough.
     * In production the SPA can live on Vercel and the API on Render (different sites),
     * so the cookie must be {@code SameSite=None; Secure} or the browser will not send
     * it on the cross-site refresh call.
     */
    public void setAccessTokenCookie(HttpServletResponse response, String accessToken, long maxAgeSeconds) {
        boolean production = isProductionEnvironment();
        ResponseCookie cookie = ResponseCookie
                .from("accessToken", accessToken)
                .httpOnly(true)
                .secure(production)
                .path(contextPath + "/api")
                .maxAge(maxAgeSeconds)
                .sameSite(production ? "None" : "Lax")
                .build();

        response.addHeader("Set-Cookie", cookie.toString());
        log.debug("Access token cookie set");
    }

    /**
     * Clear the access token cookie (on logout).
     */
    public void clearAccessTokenCookie(HttpServletResponse response) {
        boolean production = isProductionEnvironment();
        ResponseCookie cookie = ResponseCookie
                .from("accessToken", "")
                .httpOnly(true)
                .secure(production)
                .path(contextPath + "/api")
                .maxAge(0)
                .sameSite(production ? "None" : "Lax")
                .build();

        response.addHeader("Set-Cookie", cookie.toString());
        log.debug("Access token cookie cleared");
    }

    /**
     * Set refresh token in HTTP-only secure cookie
     * Frontend cannot access this via JavaScript
     */
    public void setRefreshTokenCookie(HttpServletResponse response, String refreshToken, long maxAgeSeconds) {
        boolean production = isProductionEnvironment();

        ResponseCookie cookie = ResponseCookie
                .from("refreshToken", refreshToken)
                .httpOnly(true) // Cannot be accessed by JavaScript
                .secure(production) // Only send over HTTPS in production
                .path(contextPath + "/api/auth") // Only sent to auth endpoints
                .maxAge(maxAgeSeconds)
                // Cross-site deploys (Vercel SPA -> Render API) need None; localhost
                // stays Strict so the refresh cookie is not sent cross-site at all.
                .sameSite(production ? "None" : "Strict")
                .build();

        response.addHeader("Set-Cookie", cookie.toString());
        log.debug("Refresh token cookie set");
    }

    /**
     * Clear refresh token cookie (on logout)
     */
    public void clearRefreshTokenCookie(HttpServletResponse response) {
        boolean production = isProductionEnvironment();
        ResponseCookie cookie = ResponseCookie
                .from("refreshToken", "")
                .httpOnly(true)
                .secure(production)
                .path(contextPath + "/api/auth")
                .maxAge(0) // Tells browser to delete cookie
                .sameSite(production ? "None" : "Strict")
                .build();

        response.addHeader("Set-Cookie", cookie.toString());
        log.debug("Refresh token cookie cleared");
    }

    /**
     * Cookies are only marked Secure when the allowed origins use HTTPS, so local HTTP
     * development still works while production traffic stays encrypted. The same test
     * decides {@code SameSite=None} (cross-origin SPA) versus {@code Lax}/{@code Strict}
     * (localhost). {@code None} requires {@code Secure}, so the two always move together.
     */
    private boolean isProductionEnvironment() {
        return allowedOrigins != null && allowedOrigins.contains("https");
    }

    /**
     * Set CSRF token in cookie (frontend reads the JSON token and sends it in the header).
     * Cross-site SPA calls need {@code SameSite=None} here too, otherwise the browser drops
     * the cookie before the POST reaches Spring's CSRF filter.
     */
    public void setCsrfTokenCookie(HttpServletResponse response, String csrfToken) {
        boolean production = isProductionEnvironment();
        ResponseCookie cookie = ResponseCookie
                .from("XSRF-TOKEN", csrfToken)
                .httpOnly(false) // The SPA needs to read this
                .secure(production)
                .path("/")
                .sameSite(production ? "None" : "Strict")
                .build();

        response.addHeader("Set-Cookie", cookie.toString());
    }

}
