package com.authenza.core.social;

import com.authenza.common.enums.SocialProtocol;
import com.authenza.core.social.plugin.SocialProviderPlugin;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
public class DelegatingSocialOidcUserService implements OAuth2UserService<OidcUserRequest, OidcUser> {

    private static final Logger log = LoggerFactory.getLogger(DelegatingSocialOidcUserService.class);

    private final OidcUserService delegate = new OidcUserService();
    private final SocialProviderRegistry registry;

    public DelegatingSocialOidcUserService(SocialProviderRegistry registry) {
        this.registry = registry;
    }

    @Override
    @SuppressWarnings("unchecked")
    public OidcUser loadUser(OidcUserRequest userRequest) throws OAuth2AuthenticationException {
        String registrationId = userRequest.getClientRegistration().getRegistrationId();
        SocialProviderPlugin<?, ?> plugin = registry.getByRegistrationId(registrationId)
                .orElseThrow(() -> oauthError("Unknown social registration: " + registrationId));
        if (plugin.protocol() != SocialProtocol.OIDC) {
            throw oauthError("Registration is not OIDC: " + registrationId);
        }
        OidcUser oidcUser = delegate.loadUser(userRequest);
        SocialAssertion assertion;
        try {
            assertion = ((SocialProviderPlugin<OidcUserRequest, OidcUser>) plugin)
                    .extract(oidcUser);
        } catch (SocialIdentityException e) {
            throw oauthError(e.getMessage());
        }
        HttpServletRequest request = currentRequest();
        if (request != null) {
            request.setAttribute(SocialAssertion.REQUEST_ATTR, assertion);
        } else {
            log.warn("[Social] RequestContextHolder missing; assertion will be re-extracted from OidcUser");
        }
        return oidcUser;
    }

    private static HttpServletRequest currentRequest() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return servletAttrs.getRequest();
        }
        return null;
    }

    private static OAuth2AuthenticationException oauthError(String description) {
        return new OAuth2AuthenticationException(new OAuth2Error("social_failed", description, null));
    }
}
