package com.contentanalytics.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * SPA history fallback for the bundled frontend.
 *
 * <p>The Docker image copies the Vite build to {@code /app/public} and serves
 * it from the same origin as the API. BrowserRouter has no hash, so a deep link
 * like {@code /app/documents/123} reaches Spring as a real request. This filter
 * forwards any non-file, non-backend GET to {@code index.html}; the SPA router
 * then renders the right screen. API, OAuth, WebSocket, Actuator and docs paths
 * are never rewritten, and requests with a file extension are left to the
 * static resource handler.
 *
 * <p>Only active when {@code app.spa.enabled=true} (the prod profile sets it);
 * a backend-only deployment keeps returning normal 404s.
 */
@Component
@ConditionalOnProperty(prefix = "app.spa", name = "enabled", havingValue = "true")
public class SpaForwardFilter extends OncePerRequestFilter {

    private static final Set<String> BACKEND_PREFIXES = Set.of(
            "/api",
            "/oauth2",
            "/login/oauth2",
            "/ws",
            "/actuator",
            "/v3/api-docs",
            "/swagger-ui");

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());

        boolean spaRoute = request.getDispatcherType() == DispatcherType.REQUEST
                && "GET".equalsIgnoreCase(request.getMethod())
                && !path.contains(".")
                && !"/error".equals(path)
                && BACKEND_PREFIXES.stream().noneMatch(path::startsWith);

        if (spaRoute) {
            request.getRequestDispatcher("/index.html").forward(request, response);
            return;
        }
        chain.doFilter(request, response);
    }
}
