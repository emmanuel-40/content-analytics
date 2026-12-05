package com.contentanalytics.config;

import com.contentanalytics.security.GoogleOAuth2UserService;
import com.contentanalytics.security.GoogleOidcUserService;
import com.contentanalytics.security.JwtAuthenticationFilter;
import com.contentanalytics.security.OAuth2LoginFailureHandler;
import com.contentanalytics.security.OAuth2LoginSuccessHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.cors.CorsConfigurationSource;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final CorsConfigurationSource corsConfigurationSource;

    /** Same signal CookieUtil uses: https origins mean a cross-site production SPA. */
    @Value("${app.cors.allowed-origins}")
    private String allowedOrigins;

    /**
     * Google sign-in. The user service links the Google identity onto a {@code users}
     * row; the two handlers translate the result into the same JWT cookies the
     * password flow issues, so nothing downstream learns that OAuth was involved.
     */
    private final GoogleOAuth2UserService googleOAuth2UserService;
    private final GoogleOidcUserService googleOidcUserService;
    private final OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;
    private final OAuth2LoginFailureHandler oAuth2LoginFailureHandler;

    /**
     * No AuthenticationManager bean is declared here on purpose.
     *
     * Password login verifies the password directly in AuthService, and the OAuth2
     * login filter gets its manager from Spring Security's AuthenticationConfiguration.
     * Exposing that same manager as an @Bean makes Spring AOP wrap it; the OAuth2
     * callback then calls the proxy, whose target is the proxy, until the stack
     * overflows. Nothing in the application injects this bean, so the safest fix is
     * to let Spring Security keep its internal, unproxied instance.
     */

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        // CSRF Token Handler - BREACH protection for a browser SPA.
        // SpaCsrfTokenRequestHandler presents the masked token (via GET /api/auth/csrf)
        // but also accepts the raw cookie value a client can read from document.cookie.
        SpaCsrfTokenRequestHandler csrfTokenRequestAttributeHandler =
                new SpaCsrfTokenRequestHandler();
        csrfTokenRequestAttributeHandler.setCsrfRequestAttributeName("_csrf");

        // Cross-site production (Vercel SPA -> Render API) requires SameSite=None;
        // localhost keeps Strict. None is only honoured together with Secure.
        boolean production = allowedOrigins != null && allowedOrigins.contains("https");
        CookieCsrfTokenRepository csrfTokenRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfTokenRepository.setCookieCustomizer(cookie -> cookie
                .path("/")
                .secure(production)
                .sameSite(production ? "None" : "Strict"));

        http
                // CORS must be handled by a filter BEFORE authorization. MVC-level CORS
                // alone is too late: an OPTIONS preflight would otherwise fall through
                // to anyRequest().authenticated(), get redirected to Google, and the
                // browser would refuse the real API call.
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                // An expired/absent session on an API call must be a readable 401, not a
                // 302 into the OAuth handshake. A browser fetch cannot follow a redirect
                // to accounts.google.com (and should never try to), and the SPA already
                // handles 401 by refreshing once and then sending the user to login.
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, authException) -> {
                            response.setStatus(401);
                            response.setContentType("application/json");
                            response.setCharacterEncoding("UTF-8");
                            response.getWriter().write("{\"status\":401,\"message\":\"Authentication required\"}");
                        }))
                // CSRF Protection with secure cookie handling
                .csrf(csrf -> csrf
                        // Use CookieCsrfTokenRepository for stateless APIs
                        .csrfTokenRepository(csrfTokenRepository)
                        // This allows JavaScript to read the CSRF token from the cookie
                        // Double-submit CSRF for a cookie-authenticated SPA.
                        //
                        // Uses the plain handler, NOT XorCsrfTokenRequestAttributeHandler.
                        // The XOR handler is BREACH mitigation for server-rendered templates:
                        // it masks the token in the request attribute but leaves the raw
                        // value in the cookie, so a client that reads the cookie and echoes
                        // it back in the header always fails with 403. Verified against a
                        // running instance - this is the configuration a browser SPA needs.
                        .csrfTokenRequestHandler(csrfTokenRequestAttributeHandler)
                        // CSRF is only disabled for the genuinely public, unauthenticated
                        // auth endpoints.
                        //
                        // Everything that authenticates via the accessToken cookie
                        // (documents, profile, subscription) MUST keep CSRF protection on -
                        // otherwise a malicious site could issue state-changing requests that
                        // the browser attaches the victim's cookies to. Disabling CSRF there
                        // was a real vulnerability.
                        //
                        // GET/HEAD are safe methods and never need a token.
                        .ignoringRequestMatchers(
                                "/api/auth/register",
                                "/api/auth/login",
                                "/api/auth/refresh",
                                "/api/auth/verify-email",
                                "/api/auth/resend-verification-email",
                                "/api/auth/forgot-password",
                                "/api/auth/reset-password",
                                "/api/auth/verify-token/**",
                                // Paystack's server has no browser session/CSRF cookie.
                                // This endpoint is authenticated by HMAC-SHA512 over the
                                // raw request body (see PaystackProvider), which is the
                                // machine-to-machine equivalent of CSRF protection.
                                "/api/payments/webhook"
                        )
                        // Swagger UI and WebSocket handshake are not browser-session driven
                        .ignoringRequestMatchers(
                                "/v3/api-docs/**",
                                "/swagger-ui/**",
                                "/ws/**"
                        )
                )
                // Session management - stateless (JWT based)
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                // Authorization rules
                .authorizeHttpRequests(authz -> authz
                        // Browser preflights are never authenticated requests. Spring Security's
                        // CORS filter normally answers them before this point; permitting OPTIONS
                        // as well keeps a misconfigured/non-preflight OPTIONS from being
                        // redirected into the OAuth flow.
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // Public endpoints (no auth needed)
                        .requestMatchers(HttpMethod.POST, "/api/auth/register").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/refresh").permitAll()  // Token validated in service
                        .requestMatchers(HttpMethod.GET, "/api/auth/verify-email").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/resend-verification-email").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/forgot-password").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/reset-password").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/verify-token/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/providers").permitAll()

                        // Google sign-in handshake. Both legs are GETs driven by the
                        // browser: the entry point that redirects to Google, and the
                        // callback Google redirects back to. Nothing here accepts state.
                        .requestMatchers("/oauth2/**", "/login/oauth2/**").permitAll()

                        // Payments: the Paystack webhook is called by Paystack's
                        // servers (no login possible) and is protected by HMAC over
                        // the raw body instead; the status flag must be public so the
                        // pricing page can hide the Buy button before login.
                        .requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/payments/status").permitAll()

                        // Protected endpoints (need JWT)
                        .requestMatchers(HttpMethod.POST, "/api/auth/logout").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/auth/me").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/auth/invalidate-tokens").authenticated()

                        // Health & public
                        .requestMatchers("/api/health/**").permitAll()

                        // API documentation (safe to expose - spec only, no secrets)
                        .requestMatchers("/v3/api-docs/**").permitAll()
                        .requestMatchers("/swagger-ui/**").permitAll()
                        .requestMatchers("/swagger-ui.html").permitAll()

                        // Actuator: only the health probe and metrics are exposed
                        // (see management.endpoints.web.exposure.include). Everything
                        // else remains authenticated.
                        .requestMatchers("/actuator/health/**").permitAll()
                        .requestMatchers("/actuator/info").permitAll()
                        .requestMatchers("/actuator/prometheus").permitAll()
                        .requestMatchers("/actuator/**").authenticated()

                        .requestMatchers("/ws/**").permitAll()

                        // Everything else protected
                        .anyRequest().authenticated()
                )
                // Google sign-in (authorization-code flow).
                //
                // Spring Security owns the OAuth plumbing: it builds the consent URL,
                // stores the authorization request (including `state` and `nonce`) for
                // the duration of the redirect, swaps the code for tokens, and fetches
                // userinfo. We only supply what happens next.
                //
                // The authorization request lives in a short-lived HTTP session for the
                // ~2 seconds the user spends on Google's page. That is not a contradiction
                // of SessionCreationPolicy.STATELESS below: STATELESS means Spring Security
                // never restores a SecurityContext from the session, and the JWT filter
                // still authenticates every API call from the access-token cookie. No
                // session is read after the handshake completes.
                .oauth2Login(oauth2 -> oauth2
                        // Link the Google identity to a users row (find-or-create by
                        // verified email) before the success handler runs.
                        .userInfoEndpoint(userInfo -> userInfo
                                .userService(googleOAuth2UserService)
                                .oidcUserService(googleOidcUserService))
                        .successHandler(oAuth2LoginSuccessHandler)
                        .failureHandler(oAuth2LoginFailureHandler)
                )
                // Add JWT filter before authentication filter
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                // Ensure the XSRF-TOKEN cookie is issued so the SPA can send it back
                .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class);

        return http.build();
    }

}