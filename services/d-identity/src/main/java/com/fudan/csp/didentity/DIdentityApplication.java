package com.fudan.csp.didentity;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * D-identity RBAC 身份权限与审计
 *
 * <ul>
 *   <li>owner  ：G2 / P4</li>
 *   <li>契约   ：contracts/d-identity.v1.yaml（唯一真源，AGENTS.md R-08）</li>
 *   <li>基础路径：/api/d/identity/v1</li>
 *   <li>数据库 ：db_d_identity_&lt;env&gt;（只能访问本库，AGENTS.md R-05）</li>
 * </ul>
 *
 * <p>实现顺序必须是：契约 → 测试 → 实现（AGENTS.md R-08 / R-15）。
 * 提交按四段式拆分：contract → test → feat → docs（R-42）。</p>
 */
@SpringBootApplication
public class DIdentityApplication {

    public static void main(String[] args) {
        SpringApplication.run(DIdentityApplication.class, args);
    }
}
