package com.authenza.core.social;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SocialStateCodecTest {

    private static final String SECRET =
            "b4c9f2e1d3a5b6c7d8e9f0a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1";

    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private SocialStateCodec codec;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        codec = new SocialStateCodec(new ObjectMapper(), redis, SECRET);
    }

    @Test
    void roundTripConsumesNonce() {
        when(ops.getAndDelete(anyString())).thenReturn("1");
        String state = codec.encode(SocialStateCodec.newPayload("sjain", "tx-1", "google"));

        Optional<SocialStateCodec.Payload> decoded = codec.decodeAndConsume(state, "sjain");
        assertTrue(decoded.isPresent());
        assertEquals("sjain", decoded.get().tenantId());
        assertEquals("tx-1", decoded.get().tx());
        assertEquals("google", decoded.get().registrationId());
    }

    @Test
    void replayRejected() {
        when(ops.getAndDelete(anyString())).thenReturn("1").thenReturn(null);
        String state = codec.encode(SocialStateCodec.newPayload("sjain", null, "google"));

        assertTrue(codec.decodeAndConsume(state, "sjain").isPresent());
        assertTrue(codec.decodeAndConsume(state, "sjain").isEmpty());
    }

    @Test
    void tenantMismatchRejectedWithoutConsuming() {
        String state = codec.encode(SocialStateCodec.newPayload("sjain", null, "google"));
        assertTrue(codec.decodeAndConsume(state, "other").isEmpty());
    }

    @Test
    void tamperedMacRejected() {
        when(ops.getAndDelete(anyString())).thenReturn("1");
        String state = codec.encode(SocialStateCodec.newPayload("sjain", null, "google"));
        String tampered = state.substring(0, state.length() - 1) + "x";
        assertTrue(codec.decodeAndConsume(tampered, "sjain").isEmpty());
    }

    @Test
    void getAndDeleteFallbackConsumesNonce() {
        when(ops.getAndDelete(anyString())).thenThrow(new IllegalStateException("unknown command GETDEL"));
        when(ops.get(anyString())).thenReturn("1");
        when(redis.delete(anyString())).thenReturn(true);

        String state = codec.encode(SocialStateCodec.newPayload("sjain", "tx-2", "google"));
        Optional<SocialStateCodec.Payload> decoded = codec.decodeAndConsume(state, "sjain");

        assertTrue(decoded.isPresent());
        assertEquals("sjain", decoded.get().tenantId());
        assertEquals("tx-2", decoded.get().tx());
    }

    private static String startsWith(String prefix) {
        return argThat(value -> value != null && value.startsWith(prefix));
    }
}
