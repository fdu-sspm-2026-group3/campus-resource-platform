package com.fudan.csp.didentity.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.stereotype.Component;

/**
 * 向 /actuator/info 暴露服务名与 Git 元信息。
 *
 * <p>依据 AGENTS.md R-32 与 REQ-P-015：必须能说明「当前运行的是哪个版本」。
 * GIT_COMMIT_ID / GIT_COMMIT_BRANCH 由 docker-compose 或 CI 通过环境变量注入，
 * 不使用 Maven 插件，避免每次提交都让镜像构建缓存失效。</p>
 *
 * <p>示例输出：</p>
 * <pre>
 * {
 *   "service": "d-identity",
 *   "git": { "commit": { "id": "a1b2c3d", "branch": "main" } },
 *   "build": { "version": "0.1.0-SNAPSHOT" }
 * }
 * </pre>
 */
@Component
public class AppInfoContributor implements InfoContributor {

    private static final String SERVICE = "d-identity";

    @Override
    public void contribute(Info.Builder builder) {
        Map<String, Object> commit = new LinkedHashMap<>();
        commit.put("id", env("GIT_COMMIT_ID"));
        commit.put("branch", env("GIT_COMMIT_BRANCH"));

        Map<String, Object> git = new LinkedHashMap<>();
        git.put("commit", commit);

        builder.withDetail("service", SERVICE);
        builder.withDetail("git", git);
    }

    private static String env(String key) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? "unknown" : value;
    }
}
