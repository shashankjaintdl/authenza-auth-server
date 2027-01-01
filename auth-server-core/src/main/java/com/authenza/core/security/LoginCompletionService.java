package com.authenza.core.security;

import com.authenza.adapter.context.TenantContextHolder;
import com.authenza.adapter.context.TenantUriUtils;
import com.authenza.core.risk.LoginRiskGate;
import com.authenza.core.risk.RiskContext;
import com.authenza.core.service.SessionRecordingService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.DefaultRedirectStrategy;
import org.springframework.security.web.RedirectStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.SavedRequest;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Optional;

/**
 * Shared post-credential pipeline for password and social login.
 */
@Service
public class LoginCompletionService {

    private static final Logger log = LoggerFactory.getLogger(LoginCompletionService.class);

    private final JdbcTenantUserDetailsService userDetailsService;
    private final LoginRiskGate loginRiskGate;
    private final BruteForceProtectionService bruteForceProtectionService;
    private final AuthPendingStateStore authPendingStateStore;
    private final SessionRecordingService sessionRecordingService;
    private final OAuthTransactionTokenService oauthTransactionTokenService;
    private final RedirectStrategy redirectStrategy = new DefaultRedirectStrategy();

    public LoginCompletionService(
            JdbcTenantUserDetailsService userDetailsService,
            LoginRiskGate loginRiskGate,
            BruteForceProtectionService bruteForceProtectionService,
            AuthPendingStateStore authPendingStateStore,
            SessionRecordingService sessionRecordingService,
            OAuthTransactionTokenService oauthTransactionTokenService) {
        this.userDetailsService = userDetailsService;
        this.loginRiskGate = loginRiskGate;
        this.bruteForceProtectionService = bruteForceProtectionService;
        this.authPendingStateStore = authPendingStateStore;
        this.sessionRecordingService = sessionRecordingService;
        this.oauthTransactionTokenService = oauthTransactionTokenService;
    }

    /**
     * @return {@code true} if the caller must stop (redirect already sent)
     */
    public boolean complete(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication,
            RiskContext.AuthMethod authMethod,
            String txOverride,
            SavedRequestFollowUp savedRequestFollowUp) throws IOException, ServletException {

        String tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = TenantUriUtils.resolveTenantFromUri(request.getRequestURI());
        }

        String username = authentication.getName();
        String tx = firstNonBlank(txOverride, request.getParameter("tx"));

        boolean social = authMethod == RiskContext.AuthMethod.SOCIAL;
        if (!social && userDetailsService.isPasswordChangeRequired(username)) {
            SecurityContextHolder.clearContext();
            HttpSession forceChangeSession = request.getSession(false);
            if (forceChangeSession != null) {
                forceChangeSession.removeAttribute(
                        HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            }
            Long userId = userDetailsService.loadUserId(username);
            String pwdToken = authPendingStateStore.savePendingState(
                    AuthPendingStateStore.TYPE_PWD_CHANGE,
                    new AuthPendingStateStore.PendingState(username, tenantId, userId, tx));
            response.sendRedirect("/" + tenantId + "/force-password-change?pwdToken=" + pwdToken);
            return true;
        }

        Long userId = userDetailsService.loadUserId(username);

        LoginRiskGate.GateOutcome riskOutcome = loginRiskGate.evaluateAfterCredentials(
                tenantId, username, userId, request, response, authMethod);
        if (riskOutcome.halted()) {
            return true;
        }

        if (userDetailsService.isMfaRequired(username)) {
            SecurityContextHolder.clearContext();
            HttpSession mfaSession = request.getSession(false);
            if (mfaSession != null) {
                mfaSession.removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            }
            String mfaToken = authPendingStateStore.savePendingState(
                    AuthPendingStateStore.TYPE_MFA,
                    new AuthPendingStateStore.PendingState(username, tenantId, userId, tx,
                            riskOutcome.notifyNewDevice()));
            String mfaTarget = userDetailsService.isMfaFullyEnrolled(username)
                    ? "/" + tenantId + "/mfa-verify?mfaToken=" + mfaToken
                    : "/" + tenantId + "/mfa-setup?mfaToken=" + mfaToken;
            response.sendRedirect(mfaTarget);
            return true;
        }

        if (!social) {
            bruteForceProtectionService.resetFailedAttempts(username, tenantId);
        }
        userDetailsService.clearOrphanMfaSecret(username);

        loginRiskGate.onLoginFullyEstablished(
                tenantId, userId, riskOutcome.notifyNewDevice(), request, response);
        sessionRecordingService.recordSession(userId, request);

        HttpSessionRequestCache requestCache = new HttpSessionRequestCache();
        SavedRequest savedRequest = requestCache.getRequest(request, response);
        if (savedRequest != null) {
            savedRequestFollowUp.followSavedRequest(request, response, authentication);
            return true;
        }

        if (tx != null && !tx.isBlank() && tenantId != null) {
            Optional<OAuthTransactionContext> ctxOpt =
                    oauthTransactionTokenService.verifyContext(tx, tenantId);
            if (ctxOpt.isPresent()) {
                String authorizeUrl = oauthTransactionTokenService.buildAuthorizeUrl(ctxOpt.get());
                log.info("[LoginCompletion] Replaying OAuth2 authorize for tenant={}, client={}",
                        tenantId, ctxOpt.get().clientId());
                redirectStrategy.sendRedirect(request, response, authorizeUrl);
                return true;
            }
        }

        redirectStrategy.sendRedirect(request, response,
                (tenantId != null && !tenantId.isBlank()) ? "/" + tenantId + "/" : "/");
        return true;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b;
    }

    @FunctionalInterface
    public interface SavedRequestFollowUp {
        void followSavedRequest(HttpServletRequest request, HttpServletResponse response,
                                Authentication authentication) throws IOException, ServletException;
    }
}
