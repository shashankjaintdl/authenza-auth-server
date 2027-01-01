package com.authenza.core.social;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisSocialAuthorizationRequestRepositoryTest {

    private static final String SECRET =
            "b4c9f2e1d3a5b6c7d8e9f0a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1";

    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private RedisSocialAuthorizationRequestRepository repository;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        SocialStateCodec codec = new SocialStateCodec(new ObjectMapper(), redis, SECRET);
        repository = new RedisSocialAuthorizationRequestRepository(codec);
    }

    @Test
    void roundTripSurvivesWithoutHttpSession() {
        Map<String, Object> stored = new HashMap<>();
        doAnswer(inv -> {
            stored.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.getAndDelete(anyString())).thenAnswer(inv -> stored.remove(inv.getArgument(0)));

        OAuth2AuthorizationRequest original = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client")
                .redirectUri("http://localhost:8081/system-admin/login/oauth2/code/google")
                .scopes(Set.of("openid", "email"))
                .state("hmac.payload")
                .responseType(OAuth2AuthorizationResponseType.CODE)
                .build();

        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        repository.saveAuthorizationRequest(original, request, response);

        when(request.getParameter("state")).thenReturn("hmac.payload");
        OAuth2AuthorizationRequest loaded = repository.removeAuthorizationRequest(request, response);

        assertNotNull(loaded);
        assertEquals(original.getState(), loaded.getState());
        assertEquals(original.getRedirectUri(), loaded.getRedirectUri());
        assertEquals(original.getClientId(), loaded.getClientId());
        assertNull(repository.removeAuthorizationRequest(request, response));
    }
}
