package com.authenza.core.social;

/**
 * Login-page button contributed by the registry × tenant flags.
 * HTML must not hard-code a provider name.
 */
public record SocialLoginButton(String registrationId, String displayName) {
}
