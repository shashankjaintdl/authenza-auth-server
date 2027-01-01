package com.authenza.core.social;

import com.authenza.common.enums.SocialProviderId;
import com.authenza.core.social.plugin.GoogleOidcPlugin;
import com.authenza.core.social.plugin.SocialProviderPlugin;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SocialProviderRegistryTest {

    @Test
    void duplicatePluginIdRejected() {
        GoogleOidcPlugin first = new GoogleOidcPlugin();
        GoogleOidcPlugin second = new GoogleOidcPlugin();
        assertThrows(IllegalStateException.class,
                () -> new SocialProviderRegistry(List.of(first, second)));
    }

    @Test
    void lookupsByIdAndRegistrationId() {
        SocialProviderRegistry registry = new SocialProviderRegistry(List.of(new GoogleOidcPlugin()));
        assertTrue(registry.get(SocialProviderId.GOOGLE).isPresent());
        assertTrue(registry.getByRegistrationId("google").isPresent());
        assertTrue(registry.getByRegistrationId("github").isEmpty());
    }

    @Test
    void enabledButtonsRequireMasterFlagAndClient() {
        @SuppressWarnings("unchecked")
        SocialProviderPlugin<?, ?> plugin = mock(SocialProviderPlugin.class);
        when(plugin.id()).thenReturn(SocialProviderId.GOOGLE);
        ClientRegistration registration = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId("id")
                .clientSecret("secret")
                .build();
        when(plugin.clientRegistration(any())).thenReturn(registration);

        SocialProviderRegistry registry = new SocialProviderRegistry(List.of(plugin));
        SocialAuthPolicy policy = mock(SocialAuthPolicy.class);
        SocialAuthProperties properties = new SocialAuthProperties();

        when(policy.masterEnabled("t")).thenReturn(false);
        assertTrue(registry.enabledButtons("t", policy, properties).isEmpty());

        when(policy.masterEnabled("t")).thenReturn(true);
        when(policy.providerEnabled("t", SocialProviderId.GOOGLE)).thenReturn(true);
        List<SocialLoginButton> buttons = registry.enabledButtons("t", policy, properties);
        assertEquals(1, buttons.size());
        assertEquals("google", buttons.get(0).registrationId());
        assertEquals("Google", buttons.get(0).displayName());
    }
}
