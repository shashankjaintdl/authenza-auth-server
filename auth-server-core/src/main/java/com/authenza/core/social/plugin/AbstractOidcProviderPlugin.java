package com.authenza.core.social.plugin;

import com.authenza.common.enums.SocialProtocol;
import com.authenza.core.social.SocialAssertion;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

public abstract class AbstractOidcProviderPlugin
        implements SocialProviderPlugin<OidcUserRequest, OidcUser> {

    @Override
    public final SocialProtocol protocol() {
        return SocialProtocol.OIDC;
    }

    @Override
    public SocialAssertion extract(OidcUser user) {
        if (user == null || user.getIdToken() == null) {
            throw new IllegalArgumentException("OIDC user/id_token required");
        }
        return map(user.getIdToken(), user);
    }

    protected abstract SocialAssertion map(OidcIdToken idToken, OidcUser user);
}
