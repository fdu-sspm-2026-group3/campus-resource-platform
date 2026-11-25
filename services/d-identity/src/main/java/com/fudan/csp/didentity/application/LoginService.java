package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.application.LoginModels.Credential;
import com.fudan.csp.didentity.application.LoginModels.LoginResult;
import com.fudan.csp.didentity.application.LoginModels.UserView;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * REQ-D-002：校验凭据并签发 JWT。
 *
 * <p>顺序是刻意的——<b>先校验凭据，后读幂等回执</b>：否则口令变更后，
 * 旧幂等键仍能换出可用令牌。这也让"同键异体"的 409 无法被用来试探账号。</p>
 *
 * <p>签发与回执写入在同一事务内完成，避免"令牌已发出但回执未落库"导致重放时重复签发。</p>
 */
@Service
public class LoginService {

    private static final String SCOPE = "auth/login";

    private final IdentityUserRepository users;
    private final RbacAuthorization rbac;
    private final PasswordEncoder passwords;
    private final JwtEncoder encoder;
    private final ObjectMapper json;
    private final Clock clock;
    private final long ttlSeconds;
    private final String issuer;

    public LoginService(IdentityUserRepository users, RbacAuthorization rbac, PasswordEncoder passwords,
            JwtEncoder encoder, ObjectMapper json, Clock clock,
            @Value("${d-identity.jwt.ttl-seconds:3600}") long ttlSeconds,
            @Value("${d-identity.jwt.issuer:csp-d-identity}") String issuer) {
        this.users = users;
        this.rbac = rbac;
        this.passwords = passwords;
        this.encoder = encoder;
        this.json = json;
        this.clock = clock;
        this.ttlSeconds = ttlSeconds;
        this.issuer = issuer;
    }

    @Transactional
    public LoginResult login(LoginModels.LoginRequest request, String idempotencyKey) {
        String username = request == null ? null : request.username();
        String password = request == null ? null : request.password();
        String channel = request == null || request.channel() == null ? "WEB" : request.channel();
        // 契约 LoginRequest 仅允许 WEB；其他取值按参数错误处理，不静默降级
        if (!"WEB".equals(channel)) {
            throw IdentityException.invalidArgument("不支持的登录渠道");
        }
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw IdentityException.invalidArgument("用户名与密码不能为空");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw IdentityException.invalidArgument("缺少或非法的 Idempotency-Key");
        }

        // ① 凭据校验：用户不存在与密码错误返回同一错误，防账号枚举
        Credential credential = users.findByUsername(username).orElseThrow(IdentityException::badCredentials);
        if (!credential.enabled()) {
            throw IdentityException.accountDisabled();
        }
        if (!passwords.matches(password, credential.passwordHash())) {
            throw IdentityException.badCredentials();
        }

        // ② 幂等回执：同键同体返回首次签发的响应，不重复签发
        String fingerprint = IdentityUserRepository.fingerprint(username, password, channel);
        // Serialize before lookup/issuance; an INSERT conflict alone cannot reuse the first response.
        users.lockReceipt(SCOPE, idempotencyKey);
        var existing = users.findReceipt(SCOPE, idempotencyKey, fingerprint);
        if (existing.isPresent()) {
            if (!existing.get().sameRequest()) {
                throw new IdentityException(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY",
                        "相同请求键不能用于不同的登录请求");
            }
            return readReceipt(existing.get().responseJson());
        }

        // ③ 解析角色与权限、签发令牌、写入回执（同一事务）
        Set<String> roles = rbac.resolveRoles(credential.id());
        Set<String> permissions = rbac.resolvePermissions(credential.id());
        LoginResult result = issue(credential, roles, permissions);
        try {
            users.saveReceipt(SCOPE, idempotencyKey, fingerprint, json.writeValueAsString(result));
        } catch (JsonProcessingException e) {
            // 回执写不进去就宁可不返回令牌，避免重放时重复签发
            throw new IllegalStateException("登录回执序列化失败", e);
        }
        return result;
    }

    private LoginResult issue(Credential credential, Set<String> roles, Set<String> permissions) {
        Instant now = clock.instant();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .issuedAt(now)
                .expiresAt(now.plusSeconds(ttlSeconds))
                // 契约：sub 为用户 ID 字符串；roles/permissions 为字符串数组；exp 为 Unix 秒
                .subject(Long.toString(credential.id()))
                .claim("roles", List.copyOf(roles))
                .claim("permissions", List.copyOf(permissions));
        // Only the current identity database can designate this account as a service.
        users.findServiceCode(credential.id()).ifPresent(service -> claims.claim("service", service));
        if (credential.departmentId() != null) {
            // REQ-M1-001：院系可见性过滤依赖此声明，且不能由查询参数指定
            claims.claim("departmentId", credential.departmentId());
        }
        // 令牌不得写入日志（R-27）
        String token = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(), claims.build())).getTokenValue();
        UserView user = new UserView(credential.id(), credential.username(), credential.displayName(),
                credential.departmentId(), List.copyOf(roles), List.copyOf(permissions));
        return new LoginResult(token, ttlSeconds, user);
    }

    private LoginResult readReceipt(String jsonText) {
        try {
            return json.readValue(jsonText, LoginResult.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("登录回执无法解析", e);
        }
    }
}
