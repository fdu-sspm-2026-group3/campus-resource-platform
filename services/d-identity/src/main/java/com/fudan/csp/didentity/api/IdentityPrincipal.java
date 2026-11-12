package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.domain.IdentityException;
import org.springframework.security.oauth2.jwt.Jwt;

/** 从安全过滤器已验证的凭证中读取项目约定的正整数用户编号。 */
final class IdentityPrincipal {

    private IdentityPrincipal() {}

    static long subjectId(Jwt jwt) {
        try {
            long id = Long.parseLong(jwt == null ? null : jwt.getSubject());
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException e) {
            throw IdentityException.unauthenticated();
        }
        throw IdentityException.unauthenticated();
    }
}
