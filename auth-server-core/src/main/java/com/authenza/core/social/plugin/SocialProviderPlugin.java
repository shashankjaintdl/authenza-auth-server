package com.authenza.core.social.plugin;

import com.authenza.common.enums.SocialProtocol;
import com.authenza.common.enums.SocialProviderId;
import com.authenza.core.social.SocialAssertion;
import com.authenza.core.social.SocialAuthProperties;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.user.OAuth2User;

/**
 * One Spring bean per IdP. Adding Microsoft/Slack = a new {@code @Component},
 * no {@code SecurityConfig} change.
 */
public interface SocialProviderPlugin<
        TRequest extends OAuth2UserRequest,
        TUser extends OAuth2User> {

    SocialProviderId id();

    SocialProtocol protocol();

    boolean enabledByDefault();

    ClientRegistration clientRegistration(SocialAuthProperties properties);

    SocialAssertion extract(TUser user);
}
