package com.authenza.core.social;

import com.authenza.common.enums.SocialProviderId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;

/**
 * Account linker: IdP {@code sub} → global account → membership → tenant shadow user.
 * Fail closed on identity. Silent-link copies the existing password hash.
 */
@Service
public class FederatedIdentityService {

    private static final Logger log = LoggerFactory.getLogger(FederatedIdentityService.class);
    public static final String SHADOW_PASSWORD = "[GLOBAL_ACCOUNT]";
    public static final String JIT_MEMBERSHIP_ROLE = "COLLABORATOR";
    public static final String JIT_RBAC_ROLE = "ROLE_USER";

    private final JdbcTemplate masterJdbc;
    private final JdbcTemplate tenantJdbc;
    private final SocialAuthPolicy socialAuthPolicy;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate masterTx;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public FederatedIdentityService(
            @Qualifier("masterDataSource") DataSource masterDataSource,
            DataSource tenantDataSource,
            SocialAuthPolicy socialAuthPolicy,
            PasswordEncoder passwordEncoder) {
        this(new JdbcTemplate(masterDataSource),
                new JdbcTemplate(tenantDataSource),
                socialAuthPolicy,
                passwordEncoder,
                masterTransactionTemplate(masterDataSource));
    }

    FederatedIdentityService(JdbcTemplate masterJdbc,
                             JdbcTemplate tenantJdbc,
                             SocialAuthPolicy socialAuthPolicy,
                             PasswordEncoder passwordEncoder,
                             TransactionTemplate masterTx) {
        this.masterJdbc = masterJdbc;
        this.tenantJdbc = tenantJdbc;
        this.socialAuthPolicy = socialAuthPolicy;
        this.passwordEncoder = passwordEncoder;
        this.masterTx = masterTx;
    }

    private static TransactionTemplate masterTransactionTemplate(DataSource masterDataSource) {
        DataSourceTransactionManager tm = new DataSourceTransactionManager(masterDataSource);
        tm.afterPropertiesSet();
        return new TransactionTemplate(tm);
    }

    public LinkedUser resolveOrProvision(String tenantId, SocialAssertion assertion) {
        if (assertion == null || !assertion.emailVerified()) {
            throw new SocialIdentityException("Unverified social email");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new SocialIdentityException("Missing tenant");
        }
        if (!socialAuthPolicy.masterEnabled(tenantId)
                || !socialAuthPolicy.providerEnabled(tenantId, assertion.provider())) {
            throw new SocialIdentityException("Social login disabled");
        }
        if (assertion.subject().isEmpty() || assertion.email().isEmpty()) {
            throw new SocialIdentityException("Incomplete social assertion");
        }
        if (!socialAuthPolicy.emailDomainAllowed(tenantId, assertion.emailDomain())) {
            log.info("[Social] domain denied tenant={} sub={}", tenantId, hashSub(assertion.subject()));
            throw new SocialIdentityException("Email domain not allowed");
        }

        try {
            return doResolveOrProvision(tenantId, assertion);
        } catch (SocialIdentityException e) {
            throw e;
        } catch (Exception e) {
            log.error("[Social] linker failed tenant={} sub={}: {}",
                    tenantId, hashSub(assertion.subject()), e.getMessage(), e);
            throw new SocialIdentityException("Unable to link social identity", e);
        }
    }

    private LinkedUser doResolveOrProvision(String tenantId, SocialAssertion assertion) {
        FederatedRow bySub = findFederated(assertion.provider(), assertion.issuer(), assertion.subject());
        if (bySub != null) {
            return completeKnownSubject(tenantId, assertion, bySub);
        }

        GlobalRow byEmail = findGlobalByEmail(assertion.email());
        if (byEmail != null) {
            if (!"ACTIVE".equalsIgnoreCase(byEmail.status())) {
                throw new SocialIdentityException("Account is not active");
            }
            if (hasOtherSubject(byEmail.id(), assertion.provider(), assertion.subject())) {
                log.info("[Social] collision tenant={} account={} sub={}",
                        tenantId, byEmail.id(), hashSub(assertion.subject()));
                throw new SocialIdentityException("Identity collision");
            }
            insertFederated(byEmail.id(), assertion);
            return completeKnownAccount(tenantId, assertion, byEmail, false, true);
        }

        LocalUser local = findLocalUser(assertion.email());
        if (local != null) {
            if (!"ACTIVE".equalsIgnoreCase(local.status())) {
                throw new SocialIdentityException("Account is not active");
            }
            return promoteLocalUser(tenantId, assertion, local);
        }

        if (!socialAuthPolicy.jitProvisioning(tenantId)) {
            log.info("[Social] jit_denied tenant={} sub={}", tenantId, hashSub(assertion.subject()));
            throw new SocialIdentityException("Invite-only tenant");
        }
        return jitProvision(tenantId, assertion);
    }

    private LinkedUser completeKnownSubject(String tenantId, SocialAssertion assertion, FederatedRow row) {
        if (!"ACTIVE".equalsIgnoreCase(row.status())) {
            throw new SocialIdentityException("Account is not active");
        }
        return completeKnownAccount(tenantId, assertion,
                new GlobalRow(row.accountId(), row.email(), null, row.status()),
                false, false);
    }

    private LinkedUser completeKnownAccount(String tenantId, SocialAssertion assertion,
                                            GlobalRow account, boolean createdAccount,
                                            boolean createdFederated) {
        boolean hasMembership = membershipExists(account.id(), tenantId);
        boolean createdMembership = false;
        if (!hasMembership) {
            if (!socialAuthPolicy.jitProvisioning(tenantId)) {
                if (createdFederated) {
                    deleteFederated(account.id(), assertion.provider(), assertion.subject());
                }
                throw new SocialIdentityException("Invite-only tenant");
            }
            insertMembership(account.id(), tenantId);
            createdMembership = true;
        }
        try {
            long userId = ensureShadowUser(assertion, false);
            touchFederatedLogin(assertion);
            return new LinkedUser(userId, assertion.email(), account.id());
        } catch (RuntimeException e) {
            compensate(account.id(), tenantId, assertion, createdAccount, createdMembership, createdFederated);
            throw e;
        }
    }

    private LinkedUser promoteLocalUser(String tenantId, SocialAssertion assertion, LocalUser local) {
        String passwordHash = usablePassword(local.password()) ? local.password() : unusablePasswordHash();
        MasterInserts inserts = masterTx.execute(status -> {
            long accountId = insertGlobalAccount(assertion, passwordHash);
            insertMembership(accountId, tenantId);
            insertFederated(accountId, assertion);
            return new MasterInserts(accountId, true, true, true);
        });
        if (inserts == null) {
            throw new SocialIdentityException("Failed to promote local user");
        }
        try {
            long userId = ensureShadowUser(assertion, true);
            return new LinkedUser(userId, assertion.email(), inserts.accountId());
        } catch (RuntimeException e) {
            compensate(inserts.accountId(), tenantId, assertion, true, true, true);
            throw e;
        }
    }

    private LinkedUser jitProvision(String tenantId, SocialAssertion assertion) {
        String passwordHash = unusablePasswordHash();
        MasterInserts inserts = masterTx.execute(status -> {
            long accountId = insertGlobalAccount(assertion, passwordHash);
            insertMembership(accountId, tenantId);
            insertFederated(accountId, assertion);
            return new MasterInserts(accountId, true, true, true);
        });
        if (inserts == null) {
            throw new SocialIdentityException("Failed to provision account");
        }
        try {
            long userId = ensureShadowUser(assertion, false);
            return new LinkedUser(userId, assertion.email(), inserts.accountId());
        } catch (RuntimeException e) {
            compensate(inserts.accountId(), tenantId, assertion, true, true, true);
            throw e;
        }
    }

    private long ensureShadowUser(SocialAssertion assertion, boolean promotedLocal) {
        List<Long> existing = tenantJdbc.query(
                "SELECT id FROM application_user WHERE email = ? OR preferred_username = ?",
                (rs, i) -> rs.getLong("id"),
                assertion.email(), assertion.email());
        if (!existing.isEmpty()) {
            long userId = existing.get(0);
            if (promotedLocal) {
                tenantJdbc.update(
                        "UPDATE application_user SET password = ?, email_verified = TRUE, updated_at = CURRENT_TIMESTAMP "
                                + "WHERE id = ?",
                        SHADOW_PASSWORD, userId);
            }
            ensureRole(userId, JIT_RBAC_ROLE);
            return userId;
        }

        String username = assertion.email();
        String given = assertion.givenName() != null ? assertion.givenName() : "";
        String family = assertion.familyName() != null ? assertion.familyName() : "";
        String name = (given + " " + family).trim();
        if (name.isEmpty()) {
            name = username;
        }
        tenantJdbc.update("""
                        INSERT INTO application_user
                            (preferred_username, email, given_name, family_name, name,
                             password, status, email_verified, mfa_enabled,
                             phone_number_verified, failed_login_attempts, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', TRUE, FALSE, FALSE, 0, CURRENT_TIMESTAMP)
                        """,
                username, assertion.email(), emptyToNull(given), emptyToNull(family), name, SHADOW_PASSWORD);

        Long userId = tenantJdbc.queryForObject(
                "SELECT id FROM application_user WHERE email = ?", Long.class, assertion.email());
        if (userId == null) {
            throw new SocialIdentityException("Shadow user insert did not return id");
        }
        ensureRole(userId, JIT_RBAC_ROLE);
        return userId;
    }

    private void ensureRole(long userId, String roleName) {
        Long roleId;
        try {
            roleId = tenantJdbc.queryForObject(
                    "SELECT id FROM role WHERE name = ?", Long.class, roleName);
        } catch (EmptyResultDataAccessException e) {
            throw new SocialIdentityException("Missing role " + roleName);
        }
        Integer count = tenantJdbc.queryForObject(
                "SELECT COUNT(*) FROM user_role WHERE user_id = ? AND role_id = ?",
                Integer.class, userId, roleId);
        if (count == null || count == 0) {
            tenantJdbc.update("INSERT INTO user_role (user_id, role_id) VALUES (?, ?)", userId, roleId);
        }
    }

    private FederatedRow findFederated(SocialProviderId provider, String issuer, String subject) {
        List<FederatedRow> rows = masterJdbc.query("""
                        SELECT fi.account_id, ga.email, ga.status
                        FROM federated_identities fi
                        INNER JOIN global_accounts ga ON ga.id = fi.account_id
                        WHERE fi.provider = ? AND fi.issuer = ? AND fi.subject = ?
                        """,
                (rs, i) -> new FederatedRow(
                        rs.getLong("account_id"),
                        rs.getString("email"),
                        rs.getString("status")),
                provider.name(), issuer, subject);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private GlobalRow findGlobalByEmail(String email) {
        List<GlobalRow> rows = masterJdbc.query(
                "SELECT id, email, password_hash, status FROM global_accounts WHERE email = ?",
                (rs, i) -> new GlobalRow(
                        rs.getLong("id"),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        rs.getString("status")),
                email);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean hasOtherSubject(long accountId, SocialProviderId provider, String subject) {
        List<String> subjects = masterJdbc.query(
                "SELECT subject FROM federated_identities WHERE account_id = ? AND provider = ?",
                (rs, i) -> rs.getString("subject"),
                accountId, provider.name());
        return subjects.stream().anyMatch(existing -> existing != null && !existing.equals(subject));
    }

    private boolean membershipExists(long accountId, String tenantId) {
        Integer count = masterJdbc.queryForObject(
                "SELECT COUNT(*) FROM tenant_memberships WHERE account_id = ? AND tenant_id = ?",
                Integer.class, accountId, tenantId);
        return count != null && count > 0;
    }

    private LocalUser findLocalUser(String email) {
        List<LocalUser> rows = tenantJdbc.query(
                "SELECT id, preferred_username, email, password, status FROM application_user "
                        + "WHERE email = ? OR preferred_username = ?",
                (rs, i) -> new LocalUser(
                        rs.getLong("id"),
                        rs.getString("preferred_username"),
                        rs.getString("email"),
                        rs.getString("password"),
                        rs.getString("status")),
                email, email);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long insertGlobalAccount(SocialAssertion assertion, String passwordHash) {
        KeyHolder keys = new GeneratedKeyHolder();
        String given = assertion.givenName();
        String family = assertion.familyName();
        masterJdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO global_accounts (email, password_hash, given_name, family_name, status, created_at) "
                            + "VALUES (?, ?, ?, ?, 'ACTIVE', CURRENT_TIMESTAMP)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, assertion.email());
            ps.setString(2, passwordHash);
            ps.setString(3, given);
            ps.setString(4, family);
            return ps;
        }, keys);
        Number id = keys.getKey();
        if (id == null) {
            throw new SocialIdentityException("global_accounts insert returned no id");
        }
        return id.longValue();
    }

    private void insertMembership(long accountId, String tenantId) {
        masterJdbc.update(
                "INSERT INTO tenant_memberships (account_id, tenant_id, platform_role, created_at) "
                        + "VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                accountId, tenantId, JIT_MEMBERSHIP_ROLE);
    }

    private void insertFederated(long accountId, SocialAssertion assertion) {
        masterJdbc.update("""
                        INSERT INTO federated_identities
                            (account_id, provider, issuer, subject, email_at_link, created_at, last_login_at)
                        VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                        """,
                accountId,
                assertion.provider().name(),
                assertion.issuer(),
                assertion.subject(),
                assertion.email());
    }

    private void touchFederatedLogin(SocialAssertion assertion) {
        masterJdbc.update(
                "UPDATE federated_identities SET last_login_at = CURRENT_TIMESTAMP "
                        + "WHERE provider = ? AND issuer = ? AND subject = ?",
                assertion.provider().name(), assertion.issuer(), assertion.subject());
    }

    private void deleteFederated(long accountId, SocialProviderId provider, String subject) {
        masterJdbc.update(
                "DELETE FROM federated_identities WHERE account_id = ? AND provider = ? AND subject = ?",
                accountId, provider.name(), subject);
    }

    private void compensate(long accountId, String tenantId, SocialAssertion assertion,
                            boolean createdAccount, boolean createdMembership, boolean createdFederated) {
        try {
            if (createdFederated) {
                masterJdbc.update(
                        "DELETE FROM federated_identities WHERE account_id = ? AND provider = ? AND subject = ?",
                        accountId, assertion.provider().name(), assertion.subject());
            }
            if (createdMembership) {
                masterJdbc.update(
                        "DELETE FROM tenant_memberships WHERE account_id = ? AND tenant_id = ?",
                        accountId, tenantId);
            }
            if (createdAccount) {
                masterJdbc.update("DELETE FROM global_accounts WHERE id = ?", accountId);
            }
        } catch (Exception e) {
            log.error("[Social] compensate failed account={} tenant={}: {}",
                    accountId, tenantId, e.getMessage());
        }
    }

    /**
     * Random secret hashed for social-only accounts so password login cannot succeed.
     * BCrypt rejects raw passwords longer than 72 bytes — keep the material well under that.
     */
    String unusablePasswordHash() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return passwordEncoder.encode(HexFormat.of().formatHex(bytes));
    }

    private static boolean usablePassword(String password) {
        return password != null
                && !password.isBlank()
                && !SHADOW_PASSWORD.equals(password);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static String hashSub(String subject) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(subject.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            return "unknown";
        }
    }

    public record LinkedUser(long userId, String username, long accountId) {
    }

    private record FederatedRow(long accountId, String email, String status) {
    }

    private record GlobalRow(long id, String email, String passwordHash, String status) {
    }

    private record LocalUser(long id, String username, String email, String password, String status) {
    }

    private record MasterInserts(long accountId, boolean createdAccount, boolean createdMembership,
                                 boolean createdFederated) {
    }
}
