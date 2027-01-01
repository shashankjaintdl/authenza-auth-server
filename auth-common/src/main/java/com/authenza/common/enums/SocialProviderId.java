package com.authenza.common.enums;

import java.util.Locale;

/**
 * Social IdP catalog. Phase A uses {@link #GOOGLE} only; other constants exist
 * so settings/UI can list them without a SecurityConfig change.
 */
public enum SocialProviderId {
    GOOGLE,
    GITHUB,
    MICROSOFT,
    SLACK,
    APPLE,
    LINKEDIN,
    FACEBOOK,
    TWITTER;

    public String registrationId() {
        return name().toLowerCase(Locale.ROOT);
    }

    public String settingKey() {
        return "social_" + registrationId() + "_enabled";
    }

    public String displayName() {
        return name().charAt(0) + name().substring(1).toLowerCase(Locale.ROOT);
    }

    public static SocialProviderId fromRegistrationId(String registrationId) {
        if (registrationId == null || registrationId.isBlank()) {
            return null;
        }
        try {
            return valueOf(registrationId.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
