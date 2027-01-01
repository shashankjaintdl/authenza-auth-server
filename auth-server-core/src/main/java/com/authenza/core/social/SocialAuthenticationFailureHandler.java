package com.authenza.core.social;

import com.authenza.adapter.context.TenantContextHolder;
import com.authenza.adapter.context.TenantUriUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
public class SocialAuthenticationFailureHandler implements AuthenticationFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(SocialAuthenticationFailureHandler.class);

    @Override
    public void onAuthenticationFailure(HttpServletRequest request,
                                        HttpServletResponse response,
                                        AuthenticationException exception)
            throws IOException {
        String tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = TenantUriUtils.resolveTenantFromUri(request.getRequestURI());
        }
        if (exception instanceof OAuth2AuthenticationException oauthEx) {
            OAuth2Error error = oauthEx.getError();
            log.info("[Social] authentication failed tenant={} error={} desc={} ex={}",
                    tenantId,
                    error != null ? error.getErrorCode() : null,
                    error != null ? error.getDescription() : null,
                    oauthEx.getMessage());
            if (oauthEx.getCause() != null) {
                log.info("[Social] authentication failed cause={}", oauthEx.getCause().toString());
            }
        } else {
            log.info("[Social] authentication failed tenant={}: {}",
                    tenantId, exception != null ? exception.getMessage() : "unknown");
        }
        if (tenantId == null || tenantId.isBlank()) {
            response.sendRedirect("/error/invalid-tenant");
            return;
        }
        response.sendRedirect("/" + tenantId + "/login?error=social");
    }
}
