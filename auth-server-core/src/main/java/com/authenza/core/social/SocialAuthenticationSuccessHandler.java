package com.authenza.core.social;

import com.authenza.adapter.context.TenantContextHolder;
import com.authenza.adapter.context.TenantUriUtils;
import com.authenza.core.risk.RiskContext;
import com.authenza.core.security.JdbcTenantUserDetailsService;
import com.authenza.core.security.LoginCompletionService;
import com.authenza.core.social.plugin.SocialProviderPlugin;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Swaps Spring {@code OidcUser} for {@code TenantUserDetails} and runs the same
 * completion pipeline as password login.
 */
@Component
public class SocialAuthenticationSuccessHandler extends SavedRequestAwareAuthenticationSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(SocialAuthenticationSuccessHandler.class);

    private final FederatedIdentityService federatedIdentityService;
    private final JdbcTenantUserDetailsService userDetailsService;
    private final LoginCompletionService loginCompletionService;
    private final SocialProviderRegistry socialProviderRegistry;

    public SocialAuthenticationSuccessHandler(
            FederatedIdentityService federatedIdentityService,
            JdbcTenantUserDetailsService userDetailsService,
            LoginCompletionService loginCompletionService,
            SocialProviderRegistry socialProviderRegistry) {
        this.federatedIdentityService = federatedIdentityService;
        this.userDetailsService = userDetailsService;
        this.loginCompletionService = loginCompletionService;
        this.socialProviderRegistry = socialProviderRegistry;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request,
                                        HttpServletResponse response,
                                        Authentication authentication)
            throws IOException, ServletException {
        String tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = TenantUriUtils.resolveTenantFromUri(request.getRequestURI());
        }

        SocialAssertion assertion;
        try {
            assertion = resolveAssertion(request, authentication);
        } catch (SocialIdentityException e) {
            log.info("[Social] assertion extract denied tenant={}: {}", tenantId, e.getMessage());
            fail(request, response, tenantId);
            return;
        }
        if (assertion == null) {
            log.info("[Social] missing assertion tenant={}", tenantId);
            fail(request, response, tenantId);
            return;
        }

        FederatedIdentityService.LinkedUser linked;
        try {
            linked = federatedIdentityService.resolveOrProvision(tenantId, assertion);
        } catch (SocialIdentityException e) {
            log.info("[Social] link denied tenant={}: {}", tenantId, e.getMessage());
            fail(request, response, tenantId);
            return;
        }

        try {
            UserDetails userDetails = userDetailsService.loadUserByUsername(linked.username());
            UsernamePasswordAuthenticationToken authenzaAuth =
                    UsernamePasswordAuthenticationToken.authenticated(
                            userDetails, null, userDetails.getAuthorities());

            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authenzaAuth);
            SecurityContextHolder.setContext(context);
            HttpSession session = request.getSession(true);
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);

            String tx = (String) request.getAttribute(SocialAssertion.STATE_TX_ATTR);
            loginCompletionService.complete(
                    request, response, authenzaAuth, RiskContext.AuthMethod.SOCIAL, tx,
                    super::onAuthenticationSuccess);
        } catch (SocialIdentityException e) {
            log.info("[Social] completion denied tenant={}: {}", tenantId, e.getMessage());
            fail(request, response, tenantId);
        } catch (RuntimeException e) {
            log.error("[Social] completion failed tenant={}: {}", tenantId, e.getMessage(), e);
            fail(request, response, tenantId);
        }
    }

    private SocialAssertion resolveAssertion(HttpServletRequest request, Authentication authentication) {
        Object assertionAttr = request.getAttribute(SocialAssertion.REQUEST_ATTR);
        if (assertionAttr instanceof SocialAssertion assertion) {
            return assertion;
        }
        return extractFromPrincipal(authentication);
    }

    @SuppressWarnings("unchecked")
    private SocialAssertion extractFromPrincipal(Authentication authentication) {
        if (!(authentication instanceof OAuth2AuthenticationToken token)
                || !(token.getPrincipal() instanceof OidcUser oidcUser)) {
            return null;
        }
        return socialProviderRegistry.getByRegistrationId(token.getAuthorizedClientRegistrationId())
                .map(plugin -> ((SocialProviderPlugin<?, OidcUser>) plugin).extract(oidcUser))
                .orElse(null);
    }

    private void fail(HttpServletRequest request, HttpServletResponse response, String tenantId)
            throws IOException {
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        }
        if (tenantId == null || tenantId.isBlank()) {
            response.sendRedirect("/error/invalid-tenant");
            return;
        }
        response.sendRedirect("/" + tenantId + "/login?error=social");
    }
}
