package com.fudan.csp.didentity.application;

/** REQ-D-004：扫描持久收件箱；失败事件保留到后续调度或进程重启后恢复。 */
public interface AuditDelivery {
    int drain();
}
