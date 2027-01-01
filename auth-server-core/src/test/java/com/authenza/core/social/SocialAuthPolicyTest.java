package com.authenza.core.social;

import com.authenza.adapter.cache.TenantSettingsCache;
import com.authenza.common.constant.SocialAuthSettings;
import com.authenza.common.enums.SocialProviderId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SocialAuthPolicyTest {

    private TenantSettingsCache settingsCache;
    private SocialAuthPolicy policy;

    @BeforeEach
    void setUp() {
        settingsCache = mock(TenantSettingsCache.class);
        policy = new SocialAuthPolicy(settingsCache);
    }

    @Test
    void masterDisabled_blocksProviders() {
        when(settingsCache.getSetting("t", SocialAuthSettings.ENABLED)).thenReturn("false");
        when(settingsCache.getSetting("t", SocialAuthSettings.GOOGLE_ENABLED)).thenReturn("true");

        assertFalse(policy.masterEnabled("t"));
        assertFalse(policy.providerEnabled("t", SocialProviderId.GOOGLE));
    }

    @Test
    void googleDefaultsOnWhenMasterOn() {
        when(settingsCache.getSetting("t", SocialAuthSettings.ENABLED)).thenReturn("true");
        when(settingsCache.getSetting("t", SocialAuthSettings.GOOGLE_ENABLED)).thenReturn(null);

        assertTrue(policy.providerEnabled("t", SocialProviderId.GOOGLE));
        assertFalse(policy.providerEnabled("t", SocialProviderId.GITHUB));
    }

    @Test
    void jitDefaultsFalse() {
        when(settingsCache.getSetting("t", SocialAuthSettings.JIT_PROVISIONING)).thenReturn(null);
        assertFalse(policy.jitProvisioning("t"));
    }

    @Test
    void emptyDomainAllowlistPermitsAll() {
        when(settingsCache.getSetting("t", SocialAuthSettings.ALLOWED_EMAIL_DOMAINS)).thenReturn("");
        assertTrue(policy.emailDomainAllowed("t", "gmail.com"));
    }

    @Test
    void domainAllowlistIsCaseInsensitive() {
        when(settingsCache.getSetting("t", SocialAuthSettings.ALLOWED_EMAIL_DOMAINS))
                .thenReturn("Example.COM, other.org");
        assertTrue(policy.emailDomainAllowed("t", "example.com"));
        assertFalse(policy.emailDomainAllowed("t", "gmail.com"));
    }
}
