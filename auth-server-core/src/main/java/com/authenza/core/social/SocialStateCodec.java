package com.authenza.core.social;

import com.authenza.core.util.HmacSigner;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * HMAC-signed OAuth {@code state} plus Redis GETDEL nonce (replay-proof, tenant-bound).
 */
@Component
public class SocialStateCodec {

    private static final Logger log = LoggerFactory.getLogger(SocialStateCodec.class);

    public static final String REQUEST_ATTR = "com.authenza.social.state";
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final String REDIS_PREFIX = "social:state:";

    private final ObjectMapper objectMapper;
    private final HmacSigner signer;
    private final StringRedisTemplate redis;

    public SocialStateCodec(
            ObjectMapper objectMapper,
            StringRedisTemplate redis,
            @Value("${app.social.state-hmac-secret:${app.oauth-tx.hmac-secret}}") String hmacSecret) {
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.signer = new HmacSigner(hmacSecret);
    }

    public String encode(Payload payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            String body = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(json.getBytes(StandardCharsets.UTF_8));
            String mac = signer.hmacBase64Url(body);
            put(REDIS_PREFIX + payload.nonce(), "1", TTL);
            return body + "." + mac;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encode social state", e);
        }
    }

    public Optional<Payload> decodeAndConsume(String state, String expectedTenantId) {
        if (state == null || !state.contains(".")) {
            log.info("[Social] state rejected: missing or not HMAC-formatted");
            return Optional.empty();
        }
        int dot = state.lastIndexOf('.');
        String body = state.substring(0, dot);
        String mac = state.substring(dot + 1);
        if (!HmacSigner.constantTimeEquals(mac, signer.hmacBase64Url(body))) {
            log.info("[Social] state rejected: hmac mismatch tenant={}", expectedTenantId);
            return Optional.empty();
        }
        try {
            String json = new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8);
            Payload payload = objectMapper.readValue(json, Payload.class);
            if (payload == null || payload.tenantId() == null || payload.nonce() == null) {
                log.info("[Social] state rejected: incomplete payload tenant={}", expectedTenantId);
                return Optional.empty();
            }
            if (!payload.tenantId().equals(expectedTenantId)) {
                log.info("[Social] state rejected: tenant mismatch expected={} actual={}",
                        expectedTenantId, payload.tenantId());
                return Optional.empty();
            }
            if (payload.exp() > 0 && Instant.now().getEpochSecond() > payload.exp()) {
                log.info("[Social] state rejected: expired tenant={}", expectedTenantId);
                return Optional.empty();
            }
            String consumed = consumeKey(REDIS_PREFIX + payload.nonce());
            if (!"1".equals(consumed)) {
                log.info("[Social] state rejected: nonce missing or replayed tenant={}", expectedTenantId);
                return Optional.empty();
            }
            return Optional.of(payload);
        } catch (Exception e) {
            log.info("[Social] state rejected: decode failed tenant={}: {}",
                    expectedTenantId, e.getMessage());
            return Optional.empty();
        }
    }

    public void put(String key, String value, Duration ttl) {
        redis.opsForValue().set(key, value, ttl);
    }

    public String peek(String key) {
        return redis.opsForValue().get(key);
    }

    /**
     * Atomically consume a Redis string. Falls back to GET+DEL when the server
     * does not support GETDEL (Redis &lt; 6.2).
     */
    public String consumeKey(String key) {
        try {
            return redis.opsForValue().getAndDelete(key);
        } catch (Exception e) {
            log.warn("[Social] Redis GETDEL failed, falling back to GET+DEL: {}", e.getMessage());
            String existing = redis.opsForValue().get(key);
            if (existing != null) {
                redis.delete(key);
            }
            return existing;
        }
    }

    public static Payload newPayload(String tenantId, String tx, String registrationId) {
        long now = Instant.now().getEpochSecond();
        return new Payload(
                tenantId,
                UUID.randomUUID().toString(),
                blankToNull(tx),
                registrationId,
                now,
                now + TTL.toSeconds()
        );
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Payload(
            String tenantId,
            String nonce,
            String tx,
            String registrationId,
            long iat,
            long exp
    ) {
    }
}
