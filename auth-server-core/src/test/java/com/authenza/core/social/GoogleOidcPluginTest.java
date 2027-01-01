package com.authenza.core.social;

import com.authenza.common.enums.SocialProviderId;
import com.authenza.common.enums.SocialProtocol;
import com.authenza.core.social.plugin.GoogleOidcPlugin;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GoogleOidcPluginTest {

    private final GoogleOidcPlugin plugin = new GoogleOidcPlugin();

    @Test
    void identityAndProtocol() {
        assertEquals(SocialProviderId.GOOGLE, plugin.id());
        assertEquals(SocialProtocol.OIDC, plugin.protocol());
        assertTrue(plugin.enabledByDefault());
    }

    @Test
    void registrationRequiresClientId() {
        SocialAuthProperties empty = new SocialAuthProperties();
        assertNull(plugin.clientRegistration(empty));

        SocialAuthProperties configured = new SocialAuthProperties();
        configured.getGoogle().setClientId("google-client");
        configured.getGoogle().setClientSecret("google-secret");
        assertEquals("google", plugin.clientRegistration(configured).getRegistrationId());
    }

    @Test
    void extractNormalizesEmailAndRequiresVerified() {
        OidcUser user = oidcUser("User@Example.COM", true, "sub-1");
        SocialAssertion assertion = plugin.extract(user);
        assertEquals("user@example.com", assertion.email());
        assertTrue(assertion.emailVerified());
        assertEquals("sub-1", assertion.subject());
        assertEquals(SocialProviderId.GOOGLE, assertion.provider());
    }

    @Test
    void extractRejectsUnverifiedEmail() {
        OidcUser user = oidcUser("user@example.com", false, "sub-1");
        assertThrows(SocialIdentityException.class, () -> plugin.extract(user));
    }

    private static OidcUser oidcUser(String email, boolean verified, String subject) {
        OidcIdToken idToken = mock(OidcIdToken.class);
        when(idToken.getEmail()).thenReturn(email);
        when(idToken.getEmailVerified()).thenReturn(verified);
        when(idToken.getSubject()).thenReturn(subject);
        try {
            when(idToken.getIssuer()).thenReturn(URI.create(GoogleOidcPlugin.ISSUER).toURL());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        when(idToken.getGivenName()).thenReturn("Ada");
        when(idToken.getFamilyName()).thenReturn("Lovelace");
        when(idToken.getClaims()).thenReturn(Map.of());

        OidcUser user = mock(OidcUser.class);
        when(user.getIdToken()).thenReturn(idToken);
        when(user.getEmail()).thenReturn(email);
        when(user.getEmailVerified()).thenReturn(verified);
        when(user.getGivenName()).thenReturn("Ada");
        when(user.getFamilyName()).thenReturn("Lovelace");
        return user;
    }
}
