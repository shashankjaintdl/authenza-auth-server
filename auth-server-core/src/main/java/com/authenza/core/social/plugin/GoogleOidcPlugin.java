package com.authenza.core.social.plugin;

import com.authenza.common.enums.SocialProviderId;
import com.authenza.core.social.SocialAssertion;
import com.authenza.core.social.SocialAuthProperties;
import com.authenza.core.social.SocialIdentityException;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistration.Builder;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;

@Component
public class GoogleOidcPlugin extends AbstractOidcProviderPlugin {

    public static final String ISSUER = "https://accounts.google.com";

    @Override
    public SocialProviderId id() {
        return SocialProviderId.GOOGLE;
    }

    @Override
    public boolean enabledByDefault() {
        return true;
    }

    @Override
    public ClientRegistration clientRegistration(SocialAuthProperties properties) {
        SocialAuthProperties.Provider google = properties.getGoogle();
        if (google == null || !google.configured()) {
            return null;
        }
        Builder builder = CommonOAuth2Provider.GOOGLE.getBuilder(id().registrationId())
                .clientId(google.getClientId())
                .clientSecret(google.getClientSecret())
                .redirectUri("{baseUrl}/{registrationId}");
        if (google.getScopes() != null && !google.getScopes().isEmpty()) {
            builder.scope(google.getScopes());
        }
        return builder.build();
    }

    @Override
    protected SocialAssertion map(OidcIdToken idToken, OidcUser user) {
        String email = firstNonBlank(idToken.getEmail(), user.getEmail());
        Boolean verifiedClaim = idToken.getEmailVerified();
        boolean verified = Boolean.TRUE.equals(verifiedClaim)
                || Boolean.TRUE.equals(user.getEmailVerified());
        if (!verified) {
            throw new SocialIdentityException("Google email is not verified");
        }
        if (email == null || email.isBlank()) {
            throw new SocialIdentityException("Google assertion missing email");
        }
        String sub = idToken.getSubject();
        if (sub == null || sub.isBlank()) {
            throw new SocialIdentityException("Google assertion missing sub");
        }
        String issuer = idToken.getIssuer() != null ? idToken.getIssuer().toString() : ISSUER;
        Object hd = idToken.getClaims().get("hd");
        return new SocialAssertion(
                SocialProviderId.GOOGLE,
                issuer,
                sub,
                email,
                true,
                firstNonBlank(idToken.getGivenName(), user.getGivenName()),
                firstNonBlank(idToken.getFamilyName(), user.getFamilyName()),
                hd != null ? hd.toString() : null
        );
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b;
    }
}
