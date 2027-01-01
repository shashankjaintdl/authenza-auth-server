# Social Login — Phase A as built

| Field | Value |
|-------|--------|
| Scope | **Google MVP (Phase A)** as shipped in code |
| Status | Shipped — Google broker; GitHub / Microsoft / BYO **not** in this phase |
| Parent PRD | [PRD.md](PRD.md) |
| Diagrams | [PHASE-A-DIAGRAMS.md](PHASE-A-DIAGRAMS.md) |
| Design | [`planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md`](../../../../planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md) |
| Packages | `com.authenza.core.social` (+ `plugin`) · `com.authenza.core.security.LoginCompletionService` · IAM `/api/v1/settings/social-login` |

This document describes **what the code does today**. Prefer it over the design when they disagree — code is source of truth for Phase A. Visual flows live in [PHASE-A-DIAGRAMS.md](PHASE-A-DIAGRAMS.md).

---

## 1. What Phase A is

Authenza is still the **OIDC provider** for tenant apps (portal, customer RPs). Google is an **upstream IdP**. After Google asserts a verified email + stable `sub`, Authenza:

1. Resolves or provisions a tenant user (`FederatedIdentityService`).
2. Replaces Spring’s `OidcUser` with `TenantUserDetails`.
3. Runs the **same post-credential pipeline** as password login (`LoginCompletionService`), with `RiskContext.AuthMethod.SOCIAL`.

Tenant apps never see Google tokens. They receive Authenza authorization codes / JWTs with `tenant_id`.

**Shipped:** Google OIDC only. Platform Google OAuth client from env. Tenant flags in `tenant_settings`. Master table `federated_identities`. Login page **Continue with Google**. Portal Social Connections (flags only).

**Not shipped:** GitHub, Microsoft, per-tenant BYO Google Cloud project, `hd` enforcement after callback, portal editors for domain/`hd`, `login_method` audit, start-rate-limit, dedicated cancel vs fail UX.

---

## 2. Trust boundary

```
Tenant app  →  Authenza OP (/{tenantId}/oauth2/authorize)
                  ↓ user has no session
               Authenza login page
                  ↓ Continue with Google
               Google accounts.google.com
                  ↓ code + id_token
               Authenza callback
                  ↓ linker + LoginCompletionService
               Authenza session / replay authorize
                  ↓ Authenza code + JWT
               Tenant app
```

Naïve `oauth2Login()` against Google as the app’s IdP would skip Adaptive, MFA, sessions, and revoke. Phase A therefore nests Google **inside** Authenza’s existing login completion path.

---

## 3. HTTP surface (auth-server-core)

| Method | Path | Role |
|--------|------|------|
| GET | `/{tenantId}/login` | Renders password form + social buttons. `tx` (HMAC OAuth transaction) is preserved across the Google round-trip. |
| GET | `/{tenantId}/oauth2/authorization/google` | **Start.** Guard checks flags + platform client. Resolver writes HMAC `state` (tenant, nonce, optional `tx`) and Redis-stores the Spring `OAuth2AuthorizationRequest`. Redirects to Google. |
| GET | `/{tenantId}/login/oauth2/code/google` | **Callback.** Guard consumes HMAC `state` (tenant match, HMAC, TTL, Redis nonce GETDEL). Spring exchanges code for tokens. Plugin extracts `SocialAssertion`. Success handler links the user and completes login. |
| GET/PUT | IAM `/api/v1/settings/social-login` | Allow-list of six **flag** keys. Never accepts `client_id` / `client_secret`. |

Redirect URI registered in Google Cloud Console:

```
http://localhost:8081/{tenantId}/login/oauth2/code/google
```

(Replace host/port in prod. This is **Authenza**, not the Angular portal on 4200.)

---

## 4. Tenant settings (flags only)

Keys: `com.authenza.common.constant.SocialAuthSettings`.

| Key | Seed | Meaning |
|-----|------|---------|
| `social_login_enabled` | `false` | Master switch. Button and start URL stay off until true. |
| `social_google_enabled` | `true` | Google provider flag. Still requires the master switch. |
| `social_github_enabled` | `false` | Seeded for later. No GitHub plugin in Phase A. |
| `social_jit_provisioning` | `false` | Invite-only by default. Unknown Google users are denied. |
| `social_allowed_email_domains` | empty | CSV allow-list. Empty = all domains. Enforced in the linker. |
| `social_google_hosted_domain` | empty | Stored. Sent as Google `hd` **hint** on start. **Not** enforced after callback in Phase A. |

`tenant_settings` is **not** a secrets store. Early seeds for `social_google_client_id` / `social_google_client_secret` are deleted by Liquibase. IAM PUT rejects unknown keys.

IAM GET/PUT allow-list is those six keys only (`TenantSettingsController.SOCIAL_KEYS`).

---

## 5. Platform Google client (Option 1)

`application.yaml` → `app.social.google`:

- `GOOGLE_CLIENT_ID`
- `GOOGLE_CLIENT_SECRET`

One Authenza Google Cloud OAuth client is shared across tenants (Auth0-style developer keys). `SocialProviderRegistry` only registers Google when both values are present (`SocialAuthProperties.Provider.configured()`).

**Later (Phase D):** per-tenant BYO Google Cloud project in tenant `social_connections` with encrypted secret. Not implemented. Auth0 connection form fields (Name, Client ID/Secret, Allowed Audiences, sync profile) are specified in design [§12.6.2](../../../../planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md#1262-auth0-social-connection-form-parity).

**Later (Phase E):** Auth0 “Purpose → Connected Accounts / Token Vault”, Offline Access, and Gmail/Calendar/… API scopes — not login. See same design section.

**Ops:** do not commit real secrets. Prefer env / secret manager. Yaml currently has `${GOOGLE_CLIENT_ID:…}` defaults — treat those as local-dev only.

---

## 6. When the Google button appears

`LoginController` adds `socialButtons` from `SocialProviderRegistry.enabledButtons(...)`.

Shown only when **all** of:

1. `social_login_enabled=true`
2. `social_google_enabled=true` (default true if unset, but master is still required)
3. Platform `GOOGLE_CLIENT_ID` + `GOOGLE_CLIENT_SECRET` are configured
4. `GoogleOidcPlugin` can build a `ClientRegistration`

Start URL is also denied by `SocialLoginGuardFilter` if any of those fail.

---

## 7. State, nonce, and Redis

`SocialStateCodec` HMAC-signs `state` (payload: `tenantId`, `nonce`, optional `tx`, `exp`). Redis key `social:state:{nonce}` = `"1"`, TTL 10 minutes.

On callback the guard:

1. Verifies HMAC.
2. Requires `payload.tenantId` == path tenant.
3. Rejects expired payload.
4. **Consumes** the nonce (`GETDEL`, fallback GET+DEL on Redis &lt; 6.2). Replay fails.

Spring’s `OAuth2AuthorizationRequest` is stored separately in Redis (`RedisSocialAuthorizationRequestRepository`, key `social:oauth2req:{state}`, TTL 10m) because the HTTP session is often lost after the Google redirect.

If state fails, the user lands on `/{tenantId}/login?error=social`. No session is established.

---

## 8. Assertion (Google OIDC)

`GoogleOidcPlugin` maps the ID token to `SocialAssertion`:

| Field | Source |
|-------|--------|
| provider | `GOOGLE` |
| issuer | `iss` (default `https://accounts.google.com`) |
| subject | ID token `sub` (stable Google user id) |
| email | ID token / userinfo email |
| emailVerified | must be true — otherwise deny |
| given/family | claims |
| hostedDomain | `hd` claim stored on the assertion; **not** used as a hard check yet |

**`sub` is identity. Email is a hint** used for first-time match and JIT. Google can change email; `sub` does not.

---

## 9. Linking algorithm (`FederatedIdentityService`)

Fail **closed** on identity. Generic UI error. Logs hash the `sub` (SHA-256 prefix), not the raw subject.

Order:

1. **Unverified / incomplete / flags off / domain deny** → exception.
2. **Hit `federated_identities` by (provider, issuer, sub)** → known Google user. Require `global_accounts.status=ACTIVE`. Ensure membership for **this** tenant (JIT or deny). Ensure tenant `application_user` + `ROLE_USER`. Touch `last_login_at`.
3. **Else hit `global_accounts` by email** → silent-link: insert federated row (unless another Google `sub` already exists → **collision**). Then same membership + shadow-user path. If invite-only and no membership, **delete the federated row just inserted** and deny.
4. **Else hit tenant `application_user` by email** → **promote**: create `global_accounts` (copy usable password hash, else unusable hash), membership `COLLABORATOR`, federated row; set local password to `[GLOBAL_ACCOUNT]`; ensure `ROLE_USER`.
5. **Else JIT** if `social_jit_provisioning=true`: create global account with unusable BCrypt hash (16 random bytes hex, stays under BCrypt’s 72-byte limit), membership `COLLABORATOR`, federated row, shadow `application_user` with password `[GLOBAL_ACCOUNT]`, `ROLE_USER`.
6. **Else invite-only deny.** No master or tenant rows.

Compensation: if shadow-user insert fails after master inserts, delete the federated / membership / account rows that this request created.

Silent-link copies the existing global password hash so password login still works. JIT users cannot password-login (random unusable hash).

---

## 10. Where data lives (and why)

| Store | Table / key | Why |
|-------|-------------|-----|
| **Master** | `federated_identities` | `(provider, issuer, subject)` → `global_accounts`. One human, many tenants (owners / collaborators). |
| **Master** | `global_accounts`, `tenant_memberships` | Canonical email + which tenants the human may enter. |
| **Tenant** | `application_user`, `user_role` | RBAC, MFA enrollment, lockout, sessions. Shadow user password is `[GLOBAL_ACCOUNT]` for social-only. |
| **Tenant** | `tenant_settings` | Flags only. |
| **Redis** | `social:state:{nonce}`, `social:oauth2req:{state}` | Replay-proof state + auth request across Google redirect. |

This is correct for **platform humans** (tenant owners who switch tenants). It is **leaky for tenant-app end users**: JIT writes every Google user into `global_accounts` + `COLLABORATOR` membership. Tenant-local `user_federated_identities` is a later segregation design, not Phase A.

`COLLABORATOR` is a **platform membership label** (`tenant_memberships.platform_role`), not tenant RBAC. Login only checks membership existence. Social also assigns tenant `ROLE_USER`.

---

## 11. Completion pipeline (shared with password)

`SocialAuthenticationSuccessHandler` → `LoginCompletionService.complete(..., AuthMethod.SOCIAL, tx)`:

1. **Skip** force-password-change (social users have no usable password).
2. `LoginRiskGate.evaluateAfterCredentials(..., SOCIAL)` — Adaptive Phase A (new device / IP / recent failures). Fail-open on evaluator errors. STEP_UP / BLOCK halt here.
3. **Policy MFA** if `isMfaRequired` — enrolled → `/mfa-verify`; unenrolled → `/mfa-setup`. Adaptive does not force MFA setup on social if the user is unenrolled (same as password).
4. **Skip** brute-force counter reset (social is not a password guess).
5. Record trusted device / session.
6. Follow saved request, or replay HMAC `tx` authorize URL, or redirect `/{tenantId}/`.

Principal in session is `TenantUserDetails`, not Google `OidcUser`.

---

## 12. Errors

Every identity / OAuth / state failure redirects to:

```
/{tenantId}/login?error=social
```

Login template copy: **Social sign-in could not be completed.** Do not leak “this Google account belongs to tenant B”, collision, invite-only, or domain deny in the UI.

`SocialAuthenticationFailureHandler` also uses that URL for Google `access_denied` (user cancel), token errors, and missing session/auth-request. Phase A does **not** distinguish cancel vs fail in the UI.

---

## 13. Portal (tenant admin)

IAM:

- `GET /api/v1/settings/social-login`
- `PUT /api/v1/settings/social-login`

Portal **Social Connections** lists Google (`google-oauth2`). Admin can enable social login / Google / JIT. Credentials are **not** saved (platform env). Try Connection and Setup Guide were removed.

Portal cannot yet edit `social_allowed_email_domains` or `social_google_hosted_domain` (API keys exist; UI does not).

---

## 14. Local ops checklist

1. Set `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET`.
2. In Google Cloud Console, add authorized redirect URI `http://localhost:8081/{tenantId}/login/oauth2/code/google` (every tenant you test, or use a path pattern if Google allows). **Not** `http://localhost:4200/...`.
3. Portal → Social Connections → enable Social Login (master) for that tenant.
4. For first-time unknown emails, also enable JIT — seed is invite-only (`false`).
5. Auth-server on **8081**. After picking a Google account, a generic social error is almost always: wrong redirect URI, missing Redis, flags off, invite-only, or unverified email. Check `[Social]` logs.

---

## 15. Known Phase A gaps (honest)

| Gap | Effect |
|-----|--------|
| `hd` hint only | Workspace restriction is not a hard post-callback check. |
| Portal no domain/`hd` editors | Operators must set CSV via API/SQL. |
| Linker tests incomplete | Collision / domain deny / JIT create not fully covered. No WireMock Google callback. |
| No start-path rate limit | Authorization URL can be hammered. |
| No `login_method` on session/audit | Cannot distinguish Google vs password in session list. |
| Yaml default-looking Google secret | Must be env-only in real deploys. |
| Cancel vs fail same copy | `access_denied` looks like a bug. |
| No duplicate-key retry on JIT | Concurrent first logins can fail instead of converging. |
| Master `federated_identities` for all JIT users | Tenant-app users land in platform identity tables. |

GitHub, Microsoft, BYO Google Cloud project: **Phase B / D**, not missing Phase A bugs.

---

## 16. Tests present

| Class | Covers |
|-------|--------|
| `FederatedIdentityServiceTest` | Unverified, flags off, invite-only, known sub, silent-link, BCrypt length |
| `SocialStateCodecTest` | HMAC round-trip, tenant mismatch, GETDEL fallback |
| `RedisSocialAuthorizationRequestRepositoryTest` | Redis save/load/remove |
| `GoogleOidcPluginTest` | Assertion mapping |
| `SocialAuthPolicyTest` | Flag defaults / domain allow-list |
| `SocialProviderRegistryTest` | Button / registration gating |
| `LoginRiskGateRegressionTest` | Password + social still share the gate |

---

## 17. Links

- Diagrams (architecture + every Phase A scenario): [PHASE-A-DIAGRAMS.md](PHASE-A-DIAGRAMS.md)
- Product PRD: [PRD.md](PRD.md)
- Design (principles, later GitHub/BYO): [`SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md`](../../../../planning/designs/SOCIAL_LOGIN_IDENTITY_BROKER_DESIGN.md)
- Adaptive after social: [Adaptive FEATURES](../../phase-2-security-authentication/adaptive-risk-based-auth/FEATURES.md)
