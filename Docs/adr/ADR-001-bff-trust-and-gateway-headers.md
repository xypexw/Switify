# ADR-001: BFF Trust Model & Gateway-Injected Identity Headers

- **Status:** Accepted *(Updated 2026-12-12: `AccessGuard` now serves as the authoritative authorization layer using `X-User-Id`)*
- **Date:** 2026-11-28 (Updated 2026-12-12)
- **Components:** `configuration/SecurityConfig.java`, `security/JwtService.java`, `security/guard/AccessGuard.java`, `filter/rest/MDCLogFilter.java`, `controller/*`

---

## Context

PeacockXTR sits behind an API Gateway / Backend-for-Frontend (APISIX + BFF) tier in deployment. Re-validating JWT signatures and repeatedly resolving session metadata in every internal Spring Security filter adds redundant overhead and couples internal microservice/modular-monolith controllers to external edge authentication concerns.

## Decision

1. **Perimeter Authentication at Gateway/BFF:** The APISIX Gateway / BFF validates the client's JWT (`HS256`, issued by `JwtService`) and translates verified claims/context into trusted internal HTTP headers forwarded to PeacockXTR.
2. **Permissive Internal `SecurityFilterChain`:** `SecurityConfig` disables CSRF and permits requests (`anyRequest().permitAll()`), assuming PeacockXTR is reachable only inside the trusted internal network behind the Gateway/BFF.
3. **Standard Trusted Headers:**
   - `X-User-Id`: **Authoritative** authenticated caller's Snowflake `userId`. Required across all protected REST endpoints.
   - `X-Membership-Id` *(optional / legacy compatibility)*: Accepted as `required = false` on existing endpoints for backward compatibility with older clients/BFFs, but **ignored for authorization** — `AccessGuard` always resolves the caller's actual membership directly from `(X-User-Id, teamId)` via Redis-cached `USER_TEAM_MBS`.
   - `X-Team-Id` *(optional)*: Target `teamId` sanity-check when not present in the URL path (e.g., `GET /api/v1/posts/{postId}/comments`).
   - `X-User-Role` *(optional / legacy compatibility)*: Accepted as `required = false` on `DELETE /api/v1/teams/{teamId}` but **never trusted** — `DeleteTeamService` verifies actual `OWNER`/`ADMIN` role via `AccessGuard.requireTeamAdmin`.
   - `X-Idempotency-Key`: Client/BFF-provided idempotency token for `@Idempotent` write endpoints.
   - `X-Trace-Id`: Distributed correlation ID; `MDCLogFilter` reads it (or generates a UUID if absent), binds `traceId` and `userId` to SLF4J MDC, echoes `X-Trace-Id` in the response header, and calls `MDC.clear()` in `finally`. `GlobalExceptionHandler` also includes `traceId` in JSON `ErrorResponse` payloads.
4. **Centralized Domain-Level Authorization (`AccessGuard`):** Even though `X-User-Id` is trusted from the perimeter, all REST services, Storage controllers, and `WebSocketSecurityService` delegate authorization to `security/guard/AccessGuard`. `AccessGuard` verifies active non-`DELETED` parent entities, enforces `ACTIVE`-only team membership (strictly rejecting `PENDING` and `DELETED` memberships with `403`), enforces RBAC roles (`READER` write blocks, `ADMIN`/`OWNER` guards), and prevents cross-team, cross-channel, cross-post, cross-session, or spoofed-header IDOR.

## Invariants & Security Boundaries

- **MUST NOT** expose PeacockXTR directly to the public internet without the APISIX/BFF perimeter enforcing header stripping and JWT validation.
- **MUST NOT** trust client/BFF-supplied `X-Membership-Id` or `X-User-Role` for authorization decisions; always resolve membership from `(X-User-Id, teamId)` via `AccessGuard`.
- **MUST** clear `MDC` in `MDCLogFilter.doFilterInternal`'s `finally` block to avoid leaking `traceId`/`userId` across Tomcat/servlet thread reuse.
- Password verification uses **Argon2id** (`Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` in `PasswordConfig`).

## Consequences

- **Pros:** Thin controllers, zero redundant JWT parsing on every internal call, zero reliance on BFF for team RBAC (`CreateMembershipService`, `UpdateMembershipService`, `DeleteTeamService`, etc. all self-enforce `AccessGuard`), simplified integration with a thin TypeScript BFF.
- **Cons:** Header spoofing of `X-User-Id` would still bypass perimeter identity if internal network isolation is misconfigured.
