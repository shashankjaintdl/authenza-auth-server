package com.authenza.core.social;

import com.authenza.adapter.cache.TenantSettingsCache;
import com.authenza.common.constant.SocialAuthSettings;
import com.authenza.common.enums.SocialProviderId;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class SocialAuthPolicy {

    private final TenantSettingsCache settingsCache;

    public SocialAuthPolicy(TenantSettingsCache settingsCache) {
        this.settingsCache = settingsCache;
    }

    public boolean masterEnabled(String tenantId) {
        return bool(tenantId, SocialAuthSettings.ENABLED, false);
    }

    public boolean providerEnabled(String tenantId, SocialProviderId provider) {
        if (!masterEnabled(tenantId) || provider == null) {
            return false;
        }
        boolean defaultOn = provider == SocialProviderId.GOOGLE;
        return bool(tenantId, provider.settingKey(), defaultOn);
    }

    public boolean jitProvisioning(String tenantId) {
        return bool(tenantId, SocialAuthSettings.JIT_PROVISIONING, false);
    }

    public String googleHostedDomain(String tenantId) {
        String value = settingsCache.getSetting(tenantId, SocialAuthSettings.GOOGLE_HOSTED_DOMAIN);
        return value == null || value.isBlank() ? "" : value.trim();
    }

    public Set<String> allowedEmailDomains(String tenantId) {
        String csv = settingsCache.getSetting(tenantId, SocialAuthSettings.ALLOWED_EMAIL_DOMAINS);
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(csv.split(","))
                .map(part -> part.trim().toLowerCase(Locale.ROOT))
                .filter(part -> !part.isEmpty())
                .collect(Collectors.toSet());
    }

    public boolean emailDomainAllowed(String tenantId, String emailDomain) {
        Set<String> allowed = allowedEmailDomains(tenantId);
        if (allowed.isEmpty()) {
            return true;
        }
        return emailDomain != null && allowed.contains(emailDomain.toLowerCase(Locale.ROOT));
    }

    private boolean bool(String tenantId, String key, boolean defaultValue) {
        String value = settingsCache.getSetting(tenantId, key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return "true".equalsIgnoreCase(value.trim());
    }
}
