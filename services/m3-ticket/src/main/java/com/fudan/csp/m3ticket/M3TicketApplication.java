package com.fudan.csp.m3ticket;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * M3 物业报修工单
 *
 * <ul>
 *   <li>owner  ：G3 / P5</li>
 *   <li>契约   ：contracts/m3-ticket.v1.yaml（唯一真源，AGENTS.md R-08）</li>
 *   <li>基础路径：/api/m3/v1</li>
 *   <li>数据库 ：db_m3_&lt;env&gt;（只能访问本库，AGENTS.md R-05）</li>
 * </ul>
 *
 * <p>实现顺序必须是：契约 → 测试 → 实现（AGENTS.md R-08 / R-15）。
 * 提交按四段式拆分：contract → test → feat → docs（R-42）。</p>
 */
@SpringBootApplication
public class M3TicketApplication {

    public static void main(String[] args) {
        SpringApplication.run(M3TicketApplication.class, args);
    }
}
