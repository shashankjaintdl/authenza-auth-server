package com.authenza.core.social;

/**
 * Fail-closed identity error. Mapped to a generic {@code login?error=social}.
 */
public class SocialIdentityException extends RuntimeException {

    public SocialIdentityException(String message) {
        super(message);
    }

    public SocialIdentityException(String message, Throwable cause) {
        super(message, cause);
    }
}
