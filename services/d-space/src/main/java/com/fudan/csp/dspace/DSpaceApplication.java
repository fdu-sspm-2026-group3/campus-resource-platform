package com.fudan.csp.dspace;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * D-space 空间与座位主数据
 *
 * <ul>
 *   <li>owner  ：G1 / P2</li>
 *   <li>契约   ：contracts/d-space.v1.yaml（唯一真源，AGENTS.md R-08）</li>
 *   <li>基础路径：/api/d/space/v1</li>
 *   <li>数据库 ：db_d_space_&lt;env&gt;（只能访问本库，AGENTS.md R-05）</li>
 * </ul>
 *
 * <p>实现顺序必须是：契约 → 测试 → 实现（AGENTS.md R-08 / R-15）。
 * 提交按四段式拆分：contract → test → feat → docs（R-42）。</p>
 */
@SpringBootApplication
public class DSpaceApplication {

    public static void main(String[] args) {
        SpringApplication.run(DSpaceApplication.class, args);
    }
}
