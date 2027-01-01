package com.authenza.core.social;

import com.authenza.adapter.context.TenantContextHolder;
import com.authenza.adapter.context.TenantUriUtils;
import com.authenza.common.enums.SocialProviderId;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Denies social start URLs when flags are off, and consumes HMAC {@code state}
 * on the callback before Spring talks to the IdP token endpoint.
 */
public class SocialLoginGuardFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SocialLoginGuardFilter.class);

    private static final Pattern START =
            Pattern.compile("^/([^/]+)/oauth2/authorization/([^/]+)/?$");
    private static final Pattern CALLBACK =
            Pattern.compile("^/([^/]+)/login/oauth2/code/([^/]+)/?$");

    private final SocialAuthPolicy socialAuthPolicy;
    private final SocialStateCodec stateCodec;
    private final SocialProviderRegistry registry;
    private final SocialAuthProperties properties;

    public SocialLoginGuardFilter(
            SocialAuthPolicy socialAuthPolicy,
            SocialStateCodec stateCodec,
            SocialProviderRegistry registry,
            SocialAuthProperties properties) {
        this.socialAuthPolicy = socialAuthPolicy;
        this.stateCodec = stateCodec;
        this.registry = registry;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        Matcher start = START.matcher(uri);
        if (start.matches()) {
            String tenantId = start.group(1);
            String registrationId = start.group(2);
            if (!providerAllowed(tenantId, registrationId)) {
                log.info("[Social] start denied tenant={} registration={}", tenantId, registrationId);
                response.sendRedirect("/" + tenantId + "/login?error=social");
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        Matcher callback = CALLBACK.matcher(uri);
        if (callback.matches()) {
            String tenantId = callback.group(1);
            String expectedTenant = TenantContextHolder.getTenantId();
            if (expectedTenant == null || expectedTenant.isBlank()) {
                expectedTenant = TenantUriUtils.resolveTenantFromUri(uri);
            }
            if (expectedTenant == null || !expectedTenant.equals(tenantId)) {
                response.sendRedirect("/" + tenantId + "/login?error=social");
                return;
            }
            Optional<SocialStateCodec.Payload> payload =
                    stateCodec.decodeAndConsume(request.getParameter("state"), tenantId);
            if (payload.isEmpty()) {
                log.info("[Social] callback state rejected tenant={}", tenantId);
                response.sendRedirect("/" + tenantId + "/login?error=social");
                return;
            }
            if (payload.get().tx() != null && !payload.get().tx().isBlank()) {
                request.setAttribute(SocialAssertion.STATE_TX_ATTR, payload.get().tx());
            }
            request.setAttribute(SocialStateCodec.REQUEST_ATTR, payload.get());
        }

        filterChain.doFilter(request, response);
    }

    private boolean providerAllowed(String tenantId, String registrationId) {
        SocialProviderId provider = SocialProviderId.fromRegistrationId(registrationId);
        if (provider == null || !socialAuthPolicy.providerEnabled(tenantId, provider)) {
            return false;
        }
        return registry.get(provider)
                .map(plugin -> plugin.clientRegistration(properties) != null)
                .orElse(false);
    }
}
