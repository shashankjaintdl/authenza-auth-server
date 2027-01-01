package com.authenza.core.social;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Duration;
import java.util.Base64;

/**
 * Stores the Spring {@link OAuth2AuthorizationRequest} in Redis keyed by HMAC
 * {@code state}. Session cookies often do not survive the Google round-trip
 * (Set-Cookie on the 302, SameSite, or a cold login page), which produces
 * {@code authorization_request_not_found} after the user picks an account.
 */
@Component
public class RedisSocialAuthorizationRequestRepository
        implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    private static final Logger log = LoggerFactory.getLogger(RedisSocialAuthorizationRequestRepository.class);
    static final String REDIS_PREFIX = "social:oauth2req:";
    private static final Duration TTL = Duration.ofMinutes(10);

    private final SocialStateCodec stateCodec;

    public RedisSocialAuthorizationRequestRepository(SocialStateCodec stateCodec) {
        this.stateCodec = stateCodec;
    }

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        String state = stateParameter(request);
        if (state == null) {
            return null;
        }
        return deserialize(stateCodec.peek(REDIS_PREFIX + state));
    }

    @Override
    public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest,
                                         HttpServletRequest request,
                                         HttpServletResponse response) {
        if (authorizationRequest == null) {
            removeAuthorizationRequest(request, response);
            return;
        }
        String state = authorizationRequest.getState();
        if (!StringUtils.hasText(state)) {
            return;
        }
        String encoded = serialize(authorizationRequest);
        stateCodec.put(REDIS_PREFIX + state, encoded, TTL);
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,
                                                                HttpServletResponse response) {
        String state = stateParameter(request);
        if (state == null) {
            return null;
        }
        return deserialize(stateCodec.consumeKey(REDIS_PREFIX + state));
    }

    private static String stateParameter(HttpServletRequest request) {
        String state = request.getParameter("state");
        return StringUtils.hasText(state) ? state : null;
    }

    private static String serialize(OAuth2AuthorizationRequest authorizationRequest) {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(authorizationRequest);
            oos.flush();
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bos.toByteArray());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize social authorization request", e);
        }
    }

    private static OAuth2AuthorizationRequest deserialize(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try (ByteArrayInputStream bis = new ByteArrayInputStream(Base64.getUrlDecoder().decode(raw));
             ObjectInputStream ois = new ObjectInputStream(bis)) {
            Object value = ois.readObject();
            if (value instanceof OAuth2AuthorizationRequest authorizationRequest) {
                return authorizationRequest;
            }
            log.info("[Social] authorization request deserialize produced {}",
                    value != null ? value.getClass().getName() : "null");
            return null;
        } catch (Exception e) {
            log.info("[Social] authorization request deserialize failed: {}", e.getMessage());
            return null;
        }
    }
}
