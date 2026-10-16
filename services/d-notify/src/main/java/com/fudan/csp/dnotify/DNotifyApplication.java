package com.fudan.csp.dnotify;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * D-notify 通知服务
 *
 * <ul>
 *   <li>owner  ：G3 / P6</li>
 *   <li>契约   ：contracts/d-notify.v1.yaml（唯一真源，AGENTS.md R-08）</li>
 *   <li>基础路径：/api/d/notify/v1</li>
 *   <li>数据库 ：db_d_notify_&lt;env&gt;（只能访问本库，AGENTS.md R-05）</li>
 * </ul>
 *
 * <p>实现顺序必须是：契约 → 测试 → 实现（AGENTS.md R-08 / R-15）。
 * 提交按四段式拆分：contract → test → feat → docs（R-42）。</p>
 */
@SpringBootApplication
public class DNotifyApplication {

    public static void main(String[] args) {
        SpringApplication.run(DNotifyApplication.class, args);
    }
}
