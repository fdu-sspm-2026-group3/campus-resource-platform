package com.fudan.csp.dnotify.infrastructure;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 通知模板仓储。
 */
public interface NotifyTemplateRepository extends JpaRepository<NotifyTemplateEntity, Long> {

    Optional<NotifyTemplateEntity> findByCode(String code);

    List<NotifyTemplateEntity> findByEnabledOrderByCodeAsc(boolean enabled);

    List<NotifyTemplateEntity> findAllByOrderByCodeAsc();

    boolean existsByCode(String code);
}
