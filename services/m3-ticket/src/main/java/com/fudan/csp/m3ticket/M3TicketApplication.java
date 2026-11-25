package com.fudan.csp.m3ticket;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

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
 * <p>开启定时任务是因为 outbox 补偿（REQ-X-007）需要定期重试对 M1 的写回：
 * 那次调用发生在本地事务提交之后，失败只能靠后台补，不能靠调用方重试。</p>
 *
 * <p>实现顺序必须是：契约 → 测试 → 实现（AGENTS.md R-08 / R-15）。
 * 提交按四段式拆分：contract → test → feat → docs（R-42）。</p>
 */
@SpringBootApplication
@EnableScheduling
public class M3TicketApplication {

    public static void main(String[] args) {
        SpringApplication.run(M3TicketApplication.class, args);
    }
}
