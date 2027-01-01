package com.authenza.core.social.plugin;

import com.authenza.common.enums.SocialProtocol;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.user.OAuth2User;

public abstract class AbstractOAuth2ProviderPlugin
        implements SocialProviderPlugin<OAuth2UserRequest, OAuth2User> {

    @Override
    public final SocialProtocol protocol() {
        return SocialProtocol.OAUTH2;
    }
}
