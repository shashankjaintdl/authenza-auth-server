package com.authenza.core.social;

import com.authenza.adapter.context.TenantContextHolder;
import com.authenza.adapter.context.TenantUriUtils;
import com.authenza.common.enums.SocialProviderId;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Builds a real Spring {@link OAuth2AuthorizationRequest} (PKCE + OIDC nonce)
 * then overlays HMAC {@code state} (tenant, nonce, tx) and a tenant-in-path redirect.
 */
@Component
public class SocialAuthorizationRequestResolver implements OAuth2AuthorizationRequestResolver {

    public static final String AUTHORIZATION_BASE = "/{tenantId}/oauth2/authorization";

    private final DefaultOAuth2AuthorizationRequestResolver delegate;
    private final SocialStateCodec stateCodec;
    private final SocialAuthPolicy socialAuthPolicy;

    public SocialAuthorizationRequestResolver(
            ClientRegistrationRepository clientRegistrationRepository,
            SocialStateCodec stateCodec,
            SocialAuthPolicy socialAuthPolicy) {
        this.delegate = new DefaultOAuth2AuthorizationRequestResolver(
                clientRegistrationRepository, AUTHORIZATION_BASE);
        this.stateCodec = stateCodec;
        this.socialAuthPolicy = socialAuthPolicy;
    }

    @Override
    public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
        return customize(request, delegate.resolve(request));
    }

    @Override
    public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String clientRegistrationId) {
        return customize(request, delegate.resolve(request, clientRegistrationId));
    }

    private OAuth2AuthorizationRequest customize(HttpServletRequest request, OAuth2AuthorizationRequest original) {
        if (original == null) {
            return null;
        }
        String tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = TenantUriUtils.resolveTenantFromUri(request.getRequestURI());
        }
        String registrationId = original.getAttribute("registration_id");
        if (registrationId == null) {
            registrationId = lastPathSegment(original.getRedirectUri());
        }
        if (registrationId == null) {
            registrationId = lastPathSegment(request.getRequestURI());
        }
        SocialProviderId provider = SocialProviderId.fromRegistrationId(registrationId);
        if (tenantId == null || !socialAuthPolicy.providerEnabled(tenantId, provider)) {
            return null;
        }

        String tx = request.getParameter("tx");
        String state = stateCodec.encode(SocialStateCodec.newPayload(tenantId, tx, registrationId));

        String redirectUri = UriComponentsBuilder
                .fromUriString(extractBaseUrl(request))
                .replacePath("/" + tenantId + "/login/oauth2/code/" + registrationId)
                .build()
                .toUriString();

        OAuth2AuthorizationRequest.Builder builder = OAuth2AuthorizationRequest.from(original)
                .state(state)
                .redirectUri(redirectUri)
                // from() copies additionalParameters, which already include the original
                // state/redirect_uri. getParameters() putAll() would overwrite our values
                // on the URL sent to Google unless we force them last.
                .parameters(params -> {
                    params.put("state", state);
                    params.put("redirect_uri", redirectUri);
                });

        String hd = socialAuthPolicy.googleHostedDomain(tenantId);
        if (provider == SocialProviderId.GOOGLE && hd != null && !hd.isBlank()) {
            builder.additionalParameters(params -> params.put("hd", hd));
        }
        return builder.build();
    }

    private static String extractBaseUrl(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Proto");
        String scheme = forwarded != null && !forwarded.isBlank() ? forwarded : request.getScheme();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(request.getServerName());
        if (!defaultPort) {
            sb.append(':').append(port);
        }
        return sb.toString();
    }

    private static String lastPathSegment(String uri) {
        if (uri == null) {
            return null;
        }
        int slash = uri.lastIndexOf('/');
        return slash >= 0 ? uri.substring(slash + 1) : uri;
    }
}
