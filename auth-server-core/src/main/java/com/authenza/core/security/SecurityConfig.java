package com.authenza.core.security;

import com.authenza.adapter.context.TenantContextHolder;
import com.authenza.adapter.context.TenantUriUtils;
import com.authenza.core.risk.RiskContext;
import com.authenza.core.social.DelegatingSocialOAuth2UserService;
import com.authenza.core.social.DelegatingSocialOidcUserService;
import com.authenza.core.social.RedisSocialAuthorizationRequestRepository;
import com.authenza.core.social.SocialAuthenticationFailureHandler;
import com.authenza.core.social.SocialAuthenticationSuccessHandler;
import com.authenza.core.social.SocialAuthorizationRequestResolver;
import com.authenza.core.social.SocialLoginGuardFilter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.session.DisableEncodeUrlFilter;

import java.io.IOException;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {


    public static final String OAUTH2_REDIRECT_BASE_URI = "/{tenantId}/login/oauth2/code/*";

    private final BruteForceProtectionService bruteForceProtectionService;
    private final MfaAuthenticationFilter mfaAuthenticationFilter;
    private final OAuthTransactionTokenService oauthTransactionTokenService;
    private final LoginCompletionService loginCompletionService;

    public SecurityConfig(BruteForceProtectionService bruteForceProtectionService,
            MfaAuthenticationFilter mfaAuthenticationFilter,
            OAuthTransactionTokenService oauthTransactionTokenService,
            LoginCompletionService loginCompletionService) {
        this.bruteForceProtectionService = bruteForceProtectionService;
        this.mfaAuthenticationFilter = mfaAuthenticationFilter;
        this.oauthTransactionTokenService = oauthTransactionTokenService;
        this.loginCompletionService = loginCompletionService;
    }

    /**
     * Tenant-aware authentication entry point that signs and appends a stateless
     * {@code tx} token when redirecting from {@code /oauth2/authorize} to the login page.
     * This allows the full OAuth2 context to survive HTTP session expiry.
     */
    @Bean
    public TenantAwareAuthenticationEntryPoint tenantAwareAuthenticationEntryPoint() {
        TenantAwareAuthenticationEntryPoint ep =
                new TenantAwareAuthenticationEntryPoint("/{tenantId}/login");
        ep.setTransactionTokenService(oauthTransactionTokenService);
        return ep;
    }

    @Bean
    public TenantAwareAccessDeniedHandler tenantAwareAccessDeniedHandler() {
        return new TenantAwareAccessDeniedHandler();
    }

    private void configureAuthorization(
            AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry authorize) {
        authorize
                .requestMatchers("/").permitAll()
                .requestMatchers("/{tenantId}/").permitAll()
                .requestMatchers("/{tenantId}/login").permitAll()
                .requestMatchers("/{tenantId}/register").permitAll()
                .requestMatchers("/{tenantId}/verify-email").permitAll()
                .requestMatchers("/{tenantId}/forgot-password").permitAll()
                .requestMatchers("/{tenantId}/reset-password").permitAll()
                .requestMatchers("/{tenantId}/mfa-verify").permitAll()
                .requestMatchers("/{tenantId}/mfa-setup").permitAll()
                .requestMatchers("/{tenantId}/force-password-change").permitAll()
                .requestMatchers("/{tenantId}/webauthn/bridge").permitAll()
                .requestMatchers("/{tenantId}/oauth2/authorization/**").permitAll()
                .requestMatchers("/{tenantId}/login/oauth2/code/**").permitAll()
                .requestMatchers("/{tenantId}/api/**").permitAll()
                .requestMatchers("/error/**").permitAll()
                .requestMatchers("/images/**", "/css/**", "/js/**", "/favicon.ico").permitAll()
                .anyRequest().authenticated();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain defaultSecurityFilterChain(
            HttpSecurity http,
            MultiTenantSecurityFilter tenantSecurityFilter,
            SocialLoginGuardFilter socialLoginGuardFilter,
            SocialAuthorizationRequestResolver socialAuthorizationRequestResolver,
            DelegatingSocialOidcUserService delegatingSocialOidcUserService,
            DelegatingSocialOAuth2UserService delegatingSocialOAuth2UserService,
            SocialAuthenticationSuccessHandler socialAuthenticationSuccessHandler,
            SocialAuthenticationFailureHandler socialAuthenticationFailureHandler,
            RedisSocialAuthorizationRequestRepository redisSocialAuthorizationRequestRepository)
            throws Exception {
        // @formatter:off
        http
                .addFilterBefore(tenantSecurityFilter, DisableEncodeUrlFilter.class)
                .cors(Customizer.withDefaults())
                .authorizeHttpRequests(this::configureAuthorization)
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(tenantAwareAuthenticationEntryPoint())
                        .accessDeniedHandler(tenantAwareAccessDeniedHandler())
                )
                .formLogin(form -> {
                    form.loginProcessingUrl("/{tenantId}/login");
                    form.failureHandler(tenantAwareAuthenticationFailureHandler());
                    form.successHandler(tenantAwareAuthenticationSuccessHandler());
                })
                .oauth2Login(oauth2 -> oauth2
                        .authorizationEndpoint(endpoint -> endpoint
                                .baseUri(SocialAuthorizationRequestResolver.AUTHORIZATION_BASE)
                                .authorizationRequestResolver(socialAuthorizationRequestResolver)
                                .authorizationRequestRepository(redisSocialAuthorizationRequestRepository))
                        .redirectionEndpoint(endpoint -> endpoint
                                .baseUri(OAUTH2_REDIRECT_BASE_URI))
                        .userInfoEndpoint(userInfo -> userInfo
                                .oidcUserService(delegatingSocialOidcUserService)
                                .userService(delegatingSocialOAuth2UserService))
                        .successHandler(socialAuthenticationSuccessHandler)
                        .failureHandler(socialAuthenticationFailureHandler)
                )
                .addFilterBefore(socialLoginGuardFilter, OAuth2AuthorizationRequestRedirectFilter.class)
                .addFilterAfter(mfaAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .csrf(csrf -> csrf
                        .csrfTokenRepository(cookieCsrfTokenRepository())
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers(
                                "/{tenantId}/login",
                                "/{tenantId}/webauthn/bridge",
                                "/{tenantId}/login/oauth2/code/**")
                );
        // @formatter:on

        return http.build();
    }

    /**
     * Cookie-based CSRF token repository (double-submit). Survives HTTP session expiry
     * so a stale login tab can still submit. Login POST is ignored until CSRF is
     * re-enabled with {@code csrf.getToken()} on GET login; see CSRF notes in SecurityConfig.
     */
    @Bean
    public CookieCsrfTokenRepository cookieCsrfTokenRepository() {
        CookieCsrfTokenRepository repo = new CookieCsrfTokenRepository();
        repo.setCookieCustomizer(cookie -> cookie.httpOnly(true).path("/").maxAge(java.time.Duration.ofDays(7)));
        return repo;
    }

    /**
     * Password login success: same Adaptive / MFA / {@code tx} pipeline as social via
     * {@link LoginCompletionService}.
     */
    @Bean
    public SavedRequestAwareAuthenticationSuccessHandler tenantAwareAuthenticationSuccessHandler() {
        return new SavedRequestAwareAuthenticationSuccessHandler() {
            @Override
            public void onAuthenticationSuccess(HttpServletRequest request,
                    HttpServletResponse response,
                    Authentication authentication)
                    throws IOException, ServletException {
                loginCompletionService.complete(
                        request, response, authentication,
                        RiskContext.AuthMethod.PASSWORD,
                        request.getParameter("tx"),
                        super::onAuthenticationSuccess);
            }
        };
    }

    /**
     * Records failed attempts and redirects to {@code ?locked} or {@code ?error}.
     */
    @Bean
    public AuthenticationFailureHandler tenantAwareAuthenticationFailureHandler() {
        return new AuthenticationFailureHandler() {
            @Override
            public void onAuthenticationFailure(HttpServletRequest request,
                    HttpServletResponse response,
                    AuthenticationException exception)
                    throws IOException, ServletException {
                String tenantId = TenantContextHolder.getTenantId();
                if (tenantId == null || tenantId.isBlank()) {
                    tenantId = TenantUriUtils.resolveTenantFromUri(request.getRequestURI());
                }
                if (tenantId == null || tenantId.isBlank()) {
                    response.sendRedirect("/error/invalid-tenant");
                    return;
                }

                String username = request.getParameter("username");
                boolean accountJustLocked = (username != null && !username.isBlank())
                        && bruteForceProtectionService.recordFailedAttempt(username, tenantId);

                if (accountJustLocked) {
                    response.sendRedirect("/" + tenantId + "/login?locked");
                } else {
                    response.sendRedirect("/" + tenantId + "/login?error");
                }
            }
        };
    }
}
