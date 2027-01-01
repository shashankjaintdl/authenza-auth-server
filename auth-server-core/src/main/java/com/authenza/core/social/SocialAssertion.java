package com.authenza.core.social;

import com.authenza.common.enums.SocialProviderId;

import java.util.Locale;
import java.util.Objects;

/**
 * Stable, non-generic claim set after an IdP round-trip. Linking and login
 * completion never see {@code OidcUser} / {@code OAuth2User}.
 */
public record SocialAssertion(
        SocialProviderId provider,
        String issuer,
        String subject,
        String email,
        boolean emailVerified,
        String givenName,
        String familyName,
        String hostedDomain
) {
    public static final String REQUEST_ATTR = "com.authenza.social.assertion";
    public static final String STATE_TX_ATTR = "com.authenza.social.tx";

    public SocialAssertion {
        Objects.requireNonNull(provider, "provider");
        issuer = issuer == null ? "" : issuer.trim();
        subject = subject == null ? "" : subject.trim();
        email = normalizeEmail(email);
        givenName = emptyToNull(givenName);
        familyName = emptyToNull(familyName);
        hostedDomain = emptyToNull(hostedDomain);
    }

    public static String normalizeEmail(String email) {
        if (email == null) {
            return "";
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public String emailDomain() {
        int at = email.indexOf('@');
        if (at < 0 || at == email.length() - 1) {
            return "";
        }
        return email.substring(at + 1);
    }

    private static String emptyToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
