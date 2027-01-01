package com.authenza.common.constant;

/**
 * Shared {@code tenant_settings} keys for Social Login.
 * Used by auth-server-core (login buttons / guard) and auth-iam-service (admin APIs).
 */
public final class SocialAuthSettings {

    private SocialAuthSettings() {
    }

    public static final String ENABLED = "social_login_enabled";
    public static final String GOOGLE_ENABLED = "social_google_enabled";
    public static final String GITHUB_ENABLED = "social_github_enabled";
    public static final String JIT_PROVISIONING = "social_jit_provisioning";
    public static final String ALLOWED_EMAIL_DOMAINS = "social_allowed_email_domains";
    public static final String GOOGLE_HOSTED_DOMAIN = "social_google_hosted_domain";
}
