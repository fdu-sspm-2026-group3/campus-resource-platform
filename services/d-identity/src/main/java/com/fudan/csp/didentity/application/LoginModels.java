package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** REQ-D-002：登录相关的对外 DTO 与内部凭据载体，均与数据库行分离（AGENTS.md §6）。 */
public final class LoginModels {

    private LoginModels() {
    }

    /** 契约 LoginRequest：additionalProperties:false，channel 当前仅 WEB。 */
    public record LoginRequest(String username, String password, String channel) {
    }

    /** 契约 User：departmentId 未关联院系时为 null，必须显式返回（示例场景为管理员）。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record UserView(long id, String username, String displayName, Long departmentId,
            List<String> roles, List<String> permissions) {
    }

    /** 契约 LoginResult：refreshToken 为可选字段，本实现不签发（刷新流程未定义）。 */
    public record LoginResult(String accessToken, long expiresIn, UserView user) {
    }

    /** 内部载体：含口令哈希，绝不出现在任何 API 响应或日志中。 */
    public record Credential(long id, String username, String displayName, Long departmentId,
            boolean enabled, String passwordHash) {
    }
}
