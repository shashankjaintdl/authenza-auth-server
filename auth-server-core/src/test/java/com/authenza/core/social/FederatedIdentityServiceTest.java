package com.authenza.core.social;

import com.authenza.common.enums.SocialProviderId;
import com.authenza.core.social.plugin.GoogleOidcPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FederatedIdentityServiceTest {

    @Mock JdbcTemplate masterJdbc;
    @Mock JdbcTemplate tenantJdbc;
    @Mock SocialAuthPolicy policy;
    @Mock PasswordEncoder passwordEncoder;
    @Mock TransactionTemplate masterTx;

    private FederatedIdentityService service;

    @BeforeEach
    void setUp() {
        when(passwordEncoder.encode(anyString())).thenReturn("{bcrypt}unusable");
        when(masterTx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        service = new FederatedIdentityService(masterJdbc, tenantJdbc, policy, passwordEncoder, masterTx);
    }

    @Test
    void unverifiedEmailFailsClosed() {
        SocialAssertion assertion = assertion("user@x.com", false);
        assertThrows(SocialIdentityException.class, () -> service.resolveOrProvision("t", assertion));
        verifyNoInteractions(masterJdbc, tenantJdbc);
    }

    @Test
    void disabledFlagsFailClosed() {
        when(policy.masterEnabled("t")).thenReturn(false);
        assertThrows(SocialIdentityException.class,
                () -> service.resolveOrProvision("t", assertion("user@x.com", true)));
    }

    @Test
    void jitDeniedWhenNoExistingIdentity() {
        enablePolicy(false);
        when(policy.emailDomainAllowed(eq("t"), any())).thenReturn(true);
        when(masterJdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenReturn(List.of());
        when(masterJdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(List.of());
        when(tenantJdbc.query(anyString(), any(RowMapper.class), any(), any())).thenReturn(List.of());

        SocialIdentityException ex = assertThrows(SocialIdentityException.class,
                () -> service.resolveOrProvision("t", assertion("user@x.com", true)));
        assertEquals("Invite-only tenant", ex.getMessage());
    }

    @Test
    void knownSubjectReturnsLinkedUser() throws Exception {
        enablePolicy(false);
        when(policy.emailDomainAllowed(eq("t"), any())).thenReturn(true);

        when(masterJdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("account_id")).thenReturn(9L);
            when(rs.getString("email")).thenReturn("user@x.com");
            when(rs.getString("status")).thenReturn("ACTIVE");
            return List.of(mapper.mapRow(rs, 0));
        });
        when(masterJdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(1);
        stubExistingShadowUser(42L);
        stubRoleAlreadyGranted();

        FederatedIdentityService.LinkedUser linked =
                service.resolveOrProvision("t", assertion("user@x.com", true));
        assertEquals(42L, linked.userId());
        assertEquals("user@x.com", linked.username());
        assertEquals(9L, linked.accountId());
    }

    @Test
    void silentLinkCopiesExistingPasswordHash() throws Exception {
        enablePolicy(false);
        when(policy.emailDomainAllowed(eq("t"), any())).thenReturn(true);

        when(masterJdbc.query(anyString(), any(RowMapper.class), any(), any(), any())).thenReturn(List.of());
        when(masterJdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(List.of());
        when(tenantJdbc.query(anyString(), any(RowMapper.class), any(), any())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            RowMapper<?> mapper = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            if (sql.contains("preferred_username") && sql.contains("password")) {
                when(rs.getLong("id")).thenReturn(42L);
                when(rs.getString("preferred_username")).thenReturn("user@x.com");
                when(rs.getString("email")).thenReturn("user@x.com");
                when(rs.getString("password")).thenReturn("{bcrypt}existing");
                when(rs.getString("status")).thenReturn("ACTIVE");
                return List.of(mapper.mapRow(rs, 0));
            }
            when(rs.getLong("id")).thenReturn(42L);
            return List.of(mapper.mapRow(rs, 0));
        });

        when(masterJdbc.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(inv -> {
            KeyHolder keys = inv.getArgument(1);
            Map<String, Object> map = new HashMap<>();
            map.put("GENERATED_KEY", 11L);
            keys.getKeyList().add(map);
            return 1;
        });
        when(masterJdbc.update(anyString(), any(), any(), any())).thenReturn(1);
        when(masterJdbc.update(anyString(), any(), any(), any(), any(), any())).thenReturn(1);
        stubRoleAlreadyGranted();

        FederatedIdentityService.LinkedUser linked =
                service.resolveOrProvision("t", assertion("user@x.com", true));
        assertEquals(42L, linked.userId());
        assertEquals(11L, linked.accountId());

        verify(masterJdbc).update(any(PreparedStatementCreator.class), any(KeyHolder.class));
        verify(tenantJdbc).update(
                contains("password = ?"),
                eq(FederatedIdentityService.SHADOW_PASSWORD),
                eq(42L));
        verify(passwordEncoder, never()).encode(anyString());
    }

    private void enablePolicy(boolean jit) {
        when(policy.masterEnabled("t")).thenReturn(true);
        when(policy.providerEnabled("t", SocialProviderId.GOOGLE)).thenReturn(true);
        when(policy.jitProvisioning("t")).thenReturn(jit);
    }

    private void stubExistingShadowUser(long userId) throws Exception {
        when(tenantJdbc.query(anyString(), any(RowMapper.class), any(), any())).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getLong("id")).thenReturn(userId);
            return List.of(mapper.mapRow(rs, 0));
        });
    }

    private void stubRoleAlreadyGranted() {
        when(tenantJdbc.queryForObject(contains("FROM role"), eq(Long.class), any())).thenReturn(7L);
        when(tenantJdbc.queryForObject(contains("FROM user_role"), eq(Integer.class), any(), any()))
                .thenReturn(1);
    }

    @Test
    void unusablePasswordFitsBcryptLimit() {
        PasswordEncoder real = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        FederatedIdentityService withRealEncoder =
                new FederatedIdentityService(masterJdbc, tenantJdbc, policy, real, masterTx);
        String hash = assertDoesNotThrow(withRealEncoder::unusablePasswordHash);
        assertTrue(hash.startsWith("{bcrypt}"));
        assertFalse(real.matches("not-the-secret", hash));
    }

    private static SocialAssertion assertion(String email, boolean verified) {
        return new SocialAssertion(
                SocialProviderId.GOOGLE,
                GoogleOidcPlugin.ISSUER,
                "sub-1",
                email,
                verified,
                "Ada",
                "Lovelace",
                null);
    }
}
