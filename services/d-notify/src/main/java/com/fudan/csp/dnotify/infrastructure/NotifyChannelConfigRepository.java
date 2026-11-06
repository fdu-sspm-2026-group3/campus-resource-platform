package com.fudan.csp.dnotify.infrastructure;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 渠道配置仓储。
 */
public interface NotifyChannelConfigRepository extends JpaRepository<NotifyChannelConfigEntity, Long> {

    List<NotifyChannelConfigEntity> findAllByOrderByPriorityAsc();

    Optional<NotifyChannelConfigEntity> findByCode(String code);
}
