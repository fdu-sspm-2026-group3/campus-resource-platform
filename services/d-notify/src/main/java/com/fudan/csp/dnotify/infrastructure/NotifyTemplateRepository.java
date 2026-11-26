package com.fudan.csp.dnotify.infrastructure;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

/**
 * 通知模板仓储。
 */
public interface NotifyTemplateRepository extends JpaRepository<NotifyTemplateEntity, Long> {

    Optional<NotifyTemplateEntity> findByCode(String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from NotifyTemplateEntity t where t.code = :code")
    Optional<NotifyTemplateEntity> findForUpdateByCode(@Param("code") String code);

    List<NotifyTemplateEntity> findByEnabledOrderByCodeAsc(boolean enabled);

    List<NotifyTemplateEntity> findAllByOrderByCodeAsc();

    boolean existsByCode(String code);
}
