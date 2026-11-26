package com.fudan.csp.dnotify.application;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fudan.csp.dnotify.domain.NotifyException;
import com.fudan.csp.dnotify.infrastructure.NotifyTemplateEntity;
import com.fudan.csp.dnotify.infrastructure.NotifyTemplateRepository;
import com.fudan.csp.dnotify.infrastructure.TemplateWriteReceipts;
import jakarta.persistence.EntityManager;

/**
 * 模板管理（G3-09，REQ-D-014）。
 *
 * <p><b>为什么要有这个服务</b>：模板不再只能靠迁移脚本预置。管理端可以新建、
 * 修改模板，修改 {@code variables} 会立即影响后续发送——因为发送链路每次都从
 * 数据库读模板，不做任何缓存（{@code MessageService.create} 里的
 * {@code templates.findByCode}）。这条"没有缓存"的约定是刻意的，
 * 否则改了模板要重启才生效，管理端就成了摆设。</p>
 *
 * <p>{@code code} 是模板的身份，创建后不可变：修改接口的路径参数是权威来源，
 * 请求体里即便带了 {@code code} 也不会被采用。</p>
 */
@Service
public class TemplateService {

    private final NotifyTemplateRepository templates;
    private final Clock clock;
    private final TemplateWriteReceipts receipts;
    private final EntityManager entities;

    public TemplateService(NotifyTemplateRepository templates, Clock clock,
                           TemplateWriteReceipts receipts, EntityManager entities) {
        this.templates = templates;
        this.clock = clock;
        this.receipts = receipts;
        this.entities = entities;
    }

    /**
     * 查询模板列表。
     *
     * @param enabled {@code null} 表示不过滤；否则只返回该启用状态
     */
    @Transactional(readOnly = true)
    public List<TemplateView> list(Boolean enabled) {
        List<NotifyTemplateEntity> rows = enabled == null
                ? templates.findAllByOrderByCodeAsc()
                : templates.findByEnabledOrderByCodeAsc(enabled);
        return rows.stream().map(TemplateService::toView).toList();
    }

    @Transactional(readOnly = true)
    public TemplateView get(String code) {
        return templates.findByCode(code)
                .map(TemplateService::toView)
                .orElseThrow(() -> NotifyException.templateNotFound(code));
    }

    @Transactional
    public TemplateView create(CreateTemplateCommand cmd) {
        receipts.lock(receipts.encode(List.of("template-create", cmd.code())));
        if (templates.existsByCode(cmd.code())) {
            throw NotifyException.templateCodeConflict(cmd.code());
        }
        TemplateRenderer.validateDefinition(cmd.subject(), cmd.body(), cmd.variables());

        Instant now = clock.instant();
        NotifyTemplateEntity entity = new NotifyTemplateEntity();
        entity.setCode(cmd.code());
        entity.setName(cmd.name());
        entity.setSubject(cmd.subject());
        entity.setBody(cmd.body());
        entity.setVariables(cmd.variables());
        // 新建模板默认为启用：管理端没有"建一个立刻废掉"的场景，
        // 需要停用时走修改（契约 UpdateTemplateRequest 目前不含 enabled，
        // 停用能力见 docs/05 的登记项）。
        entity.setEnabled(true);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        return toView(templates.save(entity));
    }

    /**
     * 修改模板。
     *
     * <p>只改可变字段；{@code code} 是身份，创建后不可变。
     * {@code enabled} 只在请求体显式给出时才覆盖——省略表示"保持原值"，
     * 否则一次只想改文案的调用会把模板意外停用（GAP-041）。</p>
     */
    @Transactional
    public TemplateView update(String code, UpdateTemplateCommand cmd) {
        NotifyTemplateEntity entity = templates.findForUpdateByCode(code)
                .orElseThrow(() -> NotifyException.templateNotFound(code));
        TemplateRenderer.validateDefinition(cmd.subject(), cmd.body(), cmd.variables());

        entity.setName(cmd.name());
        entity.setSubject(cmd.subject());
        entity.setBody(cmd.body());
        entity.setVariables(cmd.variables());
        if (cmd.enabled() != null) {
            entity.setEnabled(cmd.enabled());
        }
        entity.setUpdatedAt(clock.instant());

        return toView(templates.save(entity));
    }

    @Transactional
    public String create(CreateTemplateCommand cmd, String key) {
        long actor = currentAdmin();
        if (key == null) return receipts.encode(create(cmd));
        String fingerprint = receipts.fingerprint(cmd);
        var replay = receipts.replay(actor, "CREATE", cmd.code(), key, fingerprint);
        if (replay.isPresent()) return replay.get();
        create(cmd);
        String response = persistedResponse(cmd.code());
        receipts.save(actor, "CREATE", cmd.code(), key, fingerprint, response, clock.instant());
        return response;
    }

    @Transactional
    public String update(String code, UpdateTemplateCommand cmd, String key) {
        long actor = currentAdmin();
        if (key == null) return receipts.encode(update(code, cmd));
        String fingerprint = receipts.fingerprint(cmd);
        var replay = receipts.replay(actor, "UPDATE", code, key, fingerprint);
        if (replay.isPresent()) return replay.get();
        update(code, cmd);
        String response = persistedResponse(code);
        receipts.save(actor, "UPDATE", code, key, fingerprint, response, clock.instant());
        return response;
    }

    private String persistedResponse(String code) {
        templates.flush();
        NotifyTemplateEntity entity = templates.findByCode(code).orElseThrow();
        // Snapshot PostgreSQL's stored microseconds so first/replayed JSON stays byte-identical.
        entities.refresh(entity);
        return receipts.encode(toView(entity));
    }

    private static long currentAdmin() {
        NotifyActor actor = NotifyActor.current();
        if (!actor.admin()) throw NotifyActor.forbidden();
        return actor.userId();
    }

    private static TemplateView toView(NotifyTemplateEntity e) {
        return new TemplateView(
                e.getCode(),
                e.getName(),
                e.getSubject(),
                e.getBody(),
                e.getVariables() == null ? List.of() : List.copyOf(e.getVariables()),
                e.isEnabled(),
                e.getCreatedAt(),
                e.getUpdatedAt());
    }
}
