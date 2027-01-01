package com.authenza.core.social;

import com.authenza.common.enums.SocialProtocol;
import com.authenza.core.social.plugin.SocialProviderPlugin;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
public class DelegatingSocialOAuth2UserService implements OAuth2UserService<OAuth2UserRequest, OAuth2User> {

    private final DefaultOAuth2UserService delegate = new DefaultOAuth2UserService();
    private final SocialProviderRegistry registry;

    public DelegatingSocialOAuth2UserService(SocialProviderRegistry registry) {
        this.registry = registry;
    }

    @Override
    @SuppressWarnings("unchecked")
    public OAuth2User loadUser(OAuth2UserRequest userRequest) throws OAuth2AuthenticationException {
        String registrationId = userRequest.getClientRegistration().getRegistrationId();
        SocialProviderPlugin<?, ?> plugin = registry.getByRegistrationId(registrationId)
                .orElseThrow(() -> oauthError("Unknown social registration: " + registrationId));
        if (plugin.protocol() != SocialProtocol.OAUTH2) {
            throw oauthError("Registration is not OAuth2: " + registrationId);
        }
        OAuth2User oauth2User = delegate.loadUser(userRequest);
        SocialAssertion assertion;
        try {
            assertion = ((SocialProviderPlugin<OAuth2UserRequest, OAuth2User>) plugin)
                    .extract(oauth2User);
        } catch (SocialIdentityException e) {
            throw oauthError(e.getMessage());
        }
        HttpServletRequest request = currentRequest();
        if (request != null) {
            request.setAttribute(SocialAssertion.REQUEST_ATTR, assertion);
        }
        return oauth2User;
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
