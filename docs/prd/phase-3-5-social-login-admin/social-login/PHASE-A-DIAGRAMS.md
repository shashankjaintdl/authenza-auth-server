# Social Login — Phase A Diagrams

| Field | Value |
|-------|--------|
| Scope | **Google MVP (Phase A)** only — GitHub / Microsoft / BYO are later |
| Status | Shipped |
| Parent PRD | [PRD.md](PRD.md) |
| Feature explanation | [FEATURES.md](FEATURES.md) — flags, linker, Redis, completion, gaps |
| Design | [`planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md`](../../../../planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md) |

> **Read first:** [FEATURES.md](FEATURES.md) is the as-built product/code reference. This file is the visual companion (architecture, pipeline, linker, sequences).

Every identity failure in the UI is the same: `/{tenantId}/login?error=social`. Sequences name the **internal** reason so operators can match `[Social]` logs.

---

## 1. Architecture (Phase A)

```mermaid
flowchart TB
  subgraph Clients
    Portal["Tenant Portal / RP"]
    Browser["Browser"]
  end

  subgraph AuthCore["auth-server-core"]
    Login["GET /{tenantId}/login"]
    Guard["SocialLoginGuardFilter"]
    Resolver["SocialAuthorizationRequestResolver"]
    RedisRepo["RedisSocialAuthorizationRequestRepository"]
    OAuth2["oauth2Login @Order(2)"]
    Plugin["GoogleOidcPlugin"]
    Linker["FederatedIdentityService"]
    Success["SocialAuthenticationSuccessHandler"]
    FailH["SocialAuthenticationFailureHandler"]
    Complete["LoginCompletionService"]
    Gate["LoginRiskGate AuthMethod.SOCIAL"]
    MFA["MFA verify / setup"]
  end

  subgraph IAM["auth-iam-service"]
    Settings["GET/PUT /api/v1/settings/social-login"]
  end

  subgraph Google["Google"]
    Accounts["accounts.google.com"]
    Token["token + userinfo"]
  end

  subgraph Data
    Master[(Master DB<br/>global_accounts<br/>tenant_memberships<br/>federated_identities)]
    TenantDB[(Tenant DB<br/>application_user<br/>user_role<br/>tenant_settings)]
    Redis[(Redis<br/>social:state<br/>social:oauth2req<br/>pending MFA)]
  end

  Portal -->|"authorize + tx"| Login
  Browser --> Login
  Login -->|"Continue with Google"| Guard
  Guard --> Resolver
  Resolver --> RedisRepo
  Resolver --> Accounts
  Accounts -->|"code"| Guard
  Guard --> OAuth2
  OAuth2 --> Token
  Token --> Plugin
  Plugin --> Success
  OAuth2 --> FailH
  Success --> Linker
  Linker --> Master
  Linker --> TenantDB
  Success --> Complete
  Complete --> Gate
  Complete --> MFA
  Settings --> TenantDB
  RedisRepo --> Redis
  Guard --> Redis
```

| Component | Role |
|-----------|------|
| `SocialLoginGuardFilter` | Denies start when flags/client missing; consumes HMAC `state` on callback |
| `SocialAuthorizationRequestResolver` | Tenant redirect URI + HMAC `state` overlay + optional Google `hd` hint |
| `RedisSocialAuthorizationRequestRepository` | Survives lost HTTP session after Google |
| `GoogleOidcPlugin` | `ClientRegistration` + `SocialAssertion` from ID token |
| `FederatedIdentityService` | Fail-closed linker (sub → email → local → JIT / invite-only) |
| `LoginCompletionService` | Shared Adaptive / MFA / `tx` replay with password login |
| IAM social-login API | Six flag keys; no secrets |

---

## 2. Request pipeline

```mermaid
flowchart TD
  A["GET /{tenantId}/login"] --> B{"social_login_enabled<br/>AND google enabled<br/>AND GOOGLE_CLIENT_* set?"}
  B -->|no| C["Password form only"]
  B -->|yes| D["Continue with Google"]
  D --> E["GET /{tenantId}/oauth2/authorization/google"]
  E --> F{"Guard: flags + plugin?"}
  F -->|no| Z["login?error=social"]
  F -->|yes| G["HMAC state + Redis nonce + Redis auth request"]
  G --> H["Redirect to Google"]
  H --> I["User picks Google account"]
  I --> J{"Google returns code?"}
  J -->|user cancel / error| Z
  J -->|yes| K["GET /{tenantId}/login/oauth2/code/google"]
  K --> L{"HMAC + tenant + nonce consume?"}
  L -->|no| Z
  L -->|yes| M["Exchange code · extract assertion"]
  M --> N{"email_verified + sub + email?"}
  N -->|no| Z
  N -->|yes| O["FederatedIdentityService.resolveOrProvision"]
  O --> P{"LinkedUser?"}
  P -->|no| Z
  P -->|yes| Q["Session = TenantUserDetails"]
  Q --> R["LoginCompletionService SOCIAL"]
  R --> S{"Adaptive / MFA halt?"}
  S -->|yes| T["mfa-verify / mfa-setup / blocked"]
  S -->|no| U{"tx present?"}
  U -->|yes| V["Replay /oauth2/authorize"]
  U -->|no| W["/{tenantId}/ or saved request"]
```

---

## 3. Linker decision tree

```mermaid
flowchart TD
  A["SocialAssertion"] --> B{"verified email<br/>flags on<br/>domain allowed?"}
  B -->|no| X["SocialIdentityException"]
  B -->|yes| C{"federated_identities<br/>provider+issuer+sub?"}
  C -->|hit| D{"global ACTIVE?"}
  D -->|no| X
  D -->|yes| E["completeKnownAccount"]
  C -->|miss| F{"global_accounts by email?"}
  F -->|hit| G{"ACTIVE and no other Google sub?"}
  G -->|no| X
  G -->|yes| H["insert federated · silent-link"]
  H --> E
  F -->|miss| I{"tenant application_user by email?"}
  I -->|hit ACTIVE| J["promoteLocalUser"]
  I -->|miss| K{"jit_provisioning?"}
  K -->|false| X
  K -->|true| L["jitProvision"]
  E --> M{"membership for this tenant?"}
  M -->|yes| N["ensureShadowUser + ROLE_USER"]
  M -->|no| O{"JIT?"}
  O -->|no| P["delete federated if we just inserted · deny"]
  O -->|yes| Q["insert COLLABORATOR membership"]
  Q --> N
  J --> N
  L --> N
  N --> R["LinkedUser"]
```

---

## 4. Scenario index

| ID | Scenario | Outcome |
|----|----------|---------|
| [S1](#s1-returning-google-user--membership-exists--allow) | Returning Google user, membership exists, Adaptive ALLOW | Authenza session / `tx` replay |
| [S2](#s2-portal-oidc--google--authenza-code) | Portal authorize → Google → Authenza code | RP gets Authenza code, not Google tokens |
| [S3](#s3-jit-first-login) | Unknown email, JIT on | Create global + membership + federated + shadow user |
| [S4](#s4-invite-only-deny) | Unknown email, JIT off | No rows; generic error |
| [S5](#s5-silent-link-existing-global-email) | Email already in `global_accounts`, no federated row | Insert federated; keep password hash |
| [S6](#s6-promote-local-application_user) | Tenant-only user, no global account | Promote to master + link |
| [S7](#s7-identity-collision) | Email linked to a **different** Google `sub` | Deny |
| [S8](#s8-known-sub-no-membership--jit-on) | Same Google `sub`, new tenant, JIT on | Add membership + shadow user |
| [S9](#s9-known-sub-no-membership--invite-only) | Same Google `sub`, new tenant, JIT off | Deny; no membership |
| [S10](#s10-email-domain-deny) | Allow-list set, domain not in list | Deny before linking |
| [S11](#s11-unverified-google-email) | `email_verified != true` | Deny |
| [S12](#s12-start-denied--flags-or-missing-client) | Master off / Google off / no env client | Button hidden; start URL errors |
| [S13](#s13-tenant-mismatch--stolen-state) | `state` tenant ≠ path tenant | Deny; no session |
| [S14](#s14-expired-or-replayed-state) | TTL or nonce already consumed | Deny |
| [S15](#s15-google-token-or-missing-auth-request) | Code exchange / Redis auth-request fail | `error=social` |
| [S16](#s16-user-cancels-google) | Google `access_denied` | Same generic error (Phase A) |
| [S17](#s17-adaptive-step_up--mfa-enrolled) | Social success + Adaptive STEP_UP | `/mfa-verify` then `tx` |
| [S18](#s18-policy-mfa-without-adaptive-step-up) | User MFA-required, Adaptive ALLOW | `/mfa-verify` or `/mfa-setup` |
| [S19](#s19-inactive-account) | Global or local status not ACTIVE | Deny |
| [S20](#s20-ops-redirect_uri_mismatch) | Google Cloud URI is portal 4200 or wrong tenant path | Google Error 400 — never hits linker |

---

## S1. Returning Google user + membership exists + ALLOW

Second login of the same Google `sub`. No new rows except `federated_identities.last_login_at`.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Login as Authenza login
  participant Guard as SocialLoginGuardFilter
  participant Redis
  participant Google
  participant Plugin as GoogleOidcPlugin
  participant Linker as FederatedIdentityService
  participant Complete as LoginCompletionService
  participant Gate as LoginRiskGate

  User->>Login: GET /{tenant}/login?tx=...
  Login-->>User: Continue with Google
  User->>Guard: GET /{tenant}/oauth2/authorization/google
  Guard->>Redis: social:state:{nonce}=1
  Guard->>Redis: social:oauth2req:{state}
  Guard-->>User: 302 Google authorize
  User->>Google: Pick account
  Google-->>User: 302 /{tenant}/login/oauth2/code/google?code&state
  User->>Guard: callback
  Guard->>Redis: GETDEL nonce
  Guard->>Redis: load+delete OAuth2AuthorizationRequest
  Guard->>Google: token exchange
  Google-->>Plugin: id_token (sub, email_verified)
  Plugin->>Linker: resolveOrProvision
  Linker->>Linker: hit federated_identities
  Linker->>Linker: membership exists
  Linker->>Linker: ensureShadowUser (existing)
  Linker->>Complete: LinkedUser
  Complete->>Gate: evaluateAfterCredentials SOCIAL
  Gate-->>Complete: ALLOW
  Complete-->>User: 302 replay /oauth2/authorize (tx)
```

---

## S2. Portal OIDC → Google → Authenza code

The RP never talks to Google. `tx` binds the original authorize request across the IdP round-trip.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Portal as Tenant Portal
  participant AS as Authenza /oauth2/authorize
  participant Login as Authenza login
  participant Google
  participant Complete as LoginCompletionService
  participant Token as Authenza /oauth2/token

  User->>Portal: Sign in
  Portal->>AS: authorize (PKCE, redirect_uri=portal)
  AS-->>Login: 302 /{tenant}/login?tx=HMAC
  User->>Login: Continue with Google
  Login->>Google: OIDC (Authenza redirect_uri)
  Google-->>Login: code
  Login->>Complete: SOCIAL complete + tx
  Complete->>AS: replay authorize (authenticated session)
  AS-->>Portal: 302 portal?code=Authenza
  Portal->>Token: code + PKCE verifier
  Token-->>Portal: JWT with tenant_id
```

---

## S3. JIT first login

`social_jit_provisioning=true`. Email unknown on master and tenant.

```mermaid
sequenceDiagram
  autonumber
  participant Plugin as GoogleOidcPlugin
  participant Linker as FederatedIdentityService
  participant Master as Master DB
  participant Tenant as Tenant DB
  participant Complete as LoginCompletionService

  Plugin->>Linker: assertion (verified email, new sub)
  Linker->>Master: federated miss
  Linker->>Master: global_accounts by email miss
  Linker->>Tenant: application_user miss
  Linker->>Linker: jit=true
  Linker->>Master: INSERT global_accounts (unusable BCrypt)
  Linker->>Master: INSERT tenant_memberships COLLABORATOR
  Linker->>Master: INSERT federated_identities
  Linker->>Tenant: INSERT application_user password=[GLOBAL_ACCOUNT]
  Linker->>Tenant: INSERT user_role ROLE_USER
  Linker->>Complete: LinkedUser
  Complete-->>Complete: skip force-password-change
  Complete-->>Complete: Adaptive SOCIAL then session / tx
```

If the tenant insert fails, compensation deletes the master rows created in this request.

---

## S4. Invite-only deny

Default seed: `social_jit_provisioning=false`. Unknown Google email must not create rows.

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Master as Master DB
  participant Tenant as Tenant DB
  participant Success as SocialAuthenticationSuccessHandler
  actor User

  Success->>Linker: resolveOrProvision
  Linker->>Master: sub miss, email miss
  Linker->>Tenant: local user miss
  Linker->>Linker: jit=false
  Linker-->>Success: SocialIdentityException Invite-only tenant
  Note over Master,Tenant: no INSERT
  Success-->>User: 302 /{tenant}/login?error=social
```

---

## S5. Silent-link existing global email

Password (or invited) user already in `global_accounts`. First Google login with the **same verified email**. Password login remains possible (hash copied / kept).

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Master as Master DB

  Linker->>Master: federated miss
  Linker->>Master: global_accounts hit by email ACTIVE
  Linker->>Master: no other Google subject
  Linker->>Master: INSERT federated_identities
  alt membership missing and JIT on
    Linker->>Master: INSERT tenant_memberships COLLABORATOR
  else membership missing and JIT off
    Linker->>Master: DELETE federated just inserted
    Linker-->>Linker: deny invite-only
  else membership exists
    Linker->>Linker: ensureShadowUser
  end
```

---

## S6. Promote local `application_user`

User exists only in the tenant DB (legacy / invited locally, no `global_accounts`).

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Master as Master DB
  participant Tenant as Tenant DB

  Linker->>Master: sub miss, email miss
  Linker->>Tenant: application_user hit ACTIVE
  Linker->>Master: INSERT global_accounts (copy usable password or unusable hash)
  Linker->>Master: INSERT membership COLLABORATOR
  Linker->>Master: INSERT federated_identities
  Linker->>Tenant: UPDATE password=[GLOBAL_ACCOUNT], email_verified=TRUE
  Linker->>Tenant: ensure ROLE_USER
```

---

## S7. Identity collision

`global_accounts` email is already linked to a **different** Google `sub`. Fail closed. Do not attach a second Google identity.

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Master as Master DB
  participant Success as SocialAuthenticationSuccessHandler
  actor User

  Linker->>Master: federated miss for this sub
  Linker->>Master: email hits global_accounts
  Linker->>Master: federated_identities has another subject for GOOGLE
  Linker-->>Success: Identity collision
  Success-->>User: login?error=social
```

---

## S8. Known sub, no membership — JIT on

Same Google account used on a **second tenant** that allows JIT. Platform model: one `federated_identities` row, additional `tenant_memberships`.

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Master as Master DB
  participant TenantB as Tenant B DB

  Linker->>Master: federated hit (same sub)
  Linker->>Master: membership for tenant B missing
  Linker->>Linker: jit=true
  Linker->>Master: INSERT tenant_memberships COLLABORATOR
  Linker->>TenantB: ensureShadowUser + ROLE_USER
```

---

## S9. Known sub, no membership — invite-only

Same Google `sub` must be **invited** into tenant B. No new membership.

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Master as Master DB
  participant Success as SocialAuthenticationSuccessHandler
  actor User

  Linker->>Master: federated hit
  Linker->>Master: no membership for this tenant
  Linker->>Linker: jit=false
  Linker-->>Success: Invite-only tenant
  Note over Master: federated row unchanged
  Success-->>User: login?error=social
```

---

## S10. Email domain deny

`social_allowed_email_domains=acme.com`. User’s Google email is `user@gmail.com`. Checked **before** any lookup.

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Policy as SocialAuthPolicy
  actor User

  Linker->>Policy: emailDomainAllowed(gmail.com)
  Policy-->>Linker: false
  Linker-->>User: login?error=social
  Note over Linker: no master/tenant writes
```

---

## S11. Unverified Google email

```mermaid
sequenceDiagram
  autonumber
  participant Plugin as GoogleOidcPlugin
  participant Success as SocialAuthenticationSuccessHandler
  actor User

  Plugin->>Plugin: email_verified != true
  Plugin-->>Success: SocialIdentityException
  Success-->>User: login?error=social
```

The linker also rejects `assertion.emailVerified()==false` if a plugin skipped the check.

---

## S12. Start denied — flags or missing client

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Login as LoginController
  participant Guard as SocialLoginGuardFilter
  participant Registry as SocialProviderRegistry

  User->>Login: GET /{tenant}/login
  Login->>Registry: enabledButtons
  alt flags off or GOOGLE_CLIENT_* empty
    Registry-->>Login: no buttons
    Login-->>User: password form only
  end
  User->>Guard: GET /{tenant}/oauth2/authorization/google (crafted)
  Guard->>Guard: providerAllowed=false
  Guard-->>User: 302 login?error=social
```

---

## S13. Tenant mismatch / stolen state

`state` was issued for tenant `acme` but posted to `bank` (or HMAC tenant ≠ path).

```mermaid
sequenceDiagram
  autonumber
  actor Attacker
  participant Guard as SocialLoginGuardFilter
  participant Codec as SocialStateCodec

  Attacker->>Guard: GET /bank/login/oauth2/code/google?state=acme-state
  Guard->>Codec: decodeAndConsume(state, bank)
  Codec-->>Guard: empty (tenant mismatch)
  Guard-->>Attacker: 302 /bank/login?error=social
  Note over Guard: no token exchange, no session
```

---

## S14. Expired or replayed state

Nonce lives in Redis 10 minutes and is consumed once.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Guard as SocialLoginGuardFilter
  participant Redis

  User->>Guard: callback state (first time)
  Guard->>Redis: GETDEL social:state:{nonce} → "1"
  Guard->>Guard: proceed to token exchange
  User->>Guard: same state again
  Guard->>Redis: GETDEL → null
  Guard-->>User: login?error=social
```

Expired HMAC `exp` is rejected **before** Redis consume.

---

## S15. Google token or missing auth-request

Typical after Google account picker if Redis lost the `OAuth2AuthorizationRequest`, or Google token endpoint fails.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Spring as oauth2Login
  participant Redis
  participant Fail as SocialAuthenticationFailureHandler

  User->>Spring: callback with code+state
  Spring->>Redis: load OAuth2AuthorizationRequest
  alt missing request or token error
    Spring->>Fail: OAuth2AuthenticationException
    Fail-->>User: login?error=social
  end
```

---

## S16. User cancels Google

Google returns `error=access_denied`. Phase A uses the **same** generic copy as a bug.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Google
  participant Fail as SocialAuthenticationFailureHandler

  User->>Google: Cancel
  Google-->>Fail: error=access_denied
  Fail-->>User: login?error=social
```

---

## S17. Adaptive STEP_UP + MFA enrolled

Social is another credential success path into `LoginRiskGate`. Adaptive Phase A still applies (`NEW_DEVICE`, `NEW_IP`, `RECENT_FAILURES`). Unenrolled users are **not** forced into `/mfa-setup` by Adaptive (same as password).

```mermaid
sequenceDiagram
  autonumber
  participant Success as SocialAuthenticationSuccessHandler
  participant Complete as LoginCompletionService
  participant Gate as LoginRiskGate
  participant MFA as /mfa-verify
  actor User

  Success->>Complete: complete SOCIAL + tx
  Complete->>Gate: evaluateAfterCredentials SOCIAL
  Gate-->>Complete: STEP_UP halted
  Complete-->>User: 302 /{tenant}/mfa-verify?mfaToken
  User->>MFA: TOTP OK
  MFA-->>User: 302 replay authorize (tx) or /{tenant}/
```

---

## S18. Policy MFA without Adaptive step-up

`LoginRiskGate` returns ALLOW. Tenant policy still requires MFA.

```mermaid
sequenceDiagram
  autonumber
  participant Complete as LoginCompletionService
  participant UDS as JdbcTenantUserDetailsService
  actor User

  Complete->>UDS: isMfaRequired
  alt fully enrolled
    Complete-->>User: /mfa-verify?mfaToken
  else secret present but not enrolled
    Complete-->>User: /mfa-setup?mfaToken
  end
```

Social **skips** force-password-change and brute-force reset.

---

## S19. Inactive account

Known `sub` or email match whose `global_accounts.status` (or local user status) is not `ACTIVE`.

```mermaid
sequenceDiagram
  autonumber
  participant Linker as FederatedIdentityService
  participant Success as SocialAuthenticationSuccessHandler
  actor User

  Linker->>Linker: row found but status != ACTIVE
  Linker-->>Success: Account is not active
  Success-->>User: login?error=social
```

---

## S20. Ops: `redirect_uri_mismatch`

This never reaches Authenza’s linker. Google shows **Error 400: redirect_uri_mismatch**.

```mermaid
sequenceDiagram
  autonumber
  actor User
  participant Authenza
  participant Google

  User->>Authenza: Continue with Google
  Authenza-->>Google: redirect_uri=http://localhost:8081/{tenant}/login/oauth2/code/google
  Google-->>User: Error 400 if that URI is not in the OAuth client
```

Register the **Authenza** callback (8081 in local), not the Angular origin (4200). Each tenant path is a distinct redirect URI unless you add every tenant you test.

---

## 5. Security filter order (why start must not hit the AS)

Authorization Server (`@Order(1)`) must **not** treat `/{tenant}/oauth2/authorization/google` as an AS endpoint. Phase A uses `AndRequestMatcher` + `NegatedRequestMatcher` so social start/callback belong to `oauth2Login` (`@Order(2)`).

```mermaid
flowchart LR
  R["HTTP request"] --> AS{"AS @Order(1)<br/>oauth2/authorize|token|jwks<br/>AND NOT social start/callback?"}
  AS -->|yes| ASh["Authorization Server"]
  AS -->|no| SC{"SecurityConfig @Order(2)"}
  SC --> Guard["SocialLoginGuardFilter"]
  Guard --> O2["oauth2Login"]
  Guard --> Form["formLogin / login page"]
```

---

## 6. Data written per scenario (cheat sheet)

| Scenario | `federated_identities` | `global_accounts` | `tenant_memberships` | `application_user` |
|----------|------------------------|-------------------|----------------------|--------------------|
| S1 returning | update `last_login_at` | — | — | ensure `ROLE_USER` if missing |
| S3 JIT | INSERT | INSERT (unusable hash) | INSERT COLLABORATOR | INSERT shadow + ROLE_USER |
| S4 invite-only | — | — | — | — |
| S5 silent-link | INSERT | — | INSERT only if missing and JIT | ensure shadow |
| S6 promote | INSERT | INSERT | INSERT | UPDATE password sentinel |
| S7 collision | — | — | — | — |
| S8 known sub + JIT | — | — | INSERT | ensure on that tenant |
| S9 known sub + invite-only | — | — | — | — |
| S10–S16, S19, S20 | — | — | — | — |

---

## 7. Links

- As-built explanation: [FEATURES.md](FEATURES.md)
- Product PRD: [PRD.md](PRD.md)
- Design (later GitHub / BYO): [`SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md`](../../../../planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md)
- Adaptive diagrams (what happens inside `LoginRiskGate`): [Adaptive PHASE-A-DIAGRAMS](../../phase-2-security-authentication/adaptive-risk-based-auth/PHASE-A-DIAGRAMS.md)
