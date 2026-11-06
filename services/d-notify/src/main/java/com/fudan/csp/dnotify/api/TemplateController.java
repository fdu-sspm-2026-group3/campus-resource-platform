package com.fudan.csp.dnotify.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fudan.csp.dnotify.api.dto.CreateTemplateRequest;
import com.fudan.csp.dnotify.api.dto.TemplateResponse;
import com.fudan.csp.dnotify.api.dto.UpdateTemplateRequest;
import com.fudan.csp.dnotify.application.TemplateService;

import jakarta.validation.Valid;

/**
 * 模板管理接口（契约 paths./templates 与 /templates/{templateCode}，REQ-D-014）。
 *
 * <p><b>权限现状</b>：契约注明写操作需 {@code NOTIFY_ADMIN} 权限，但 d-notify 目前
 * 没有接入 Spring Security（无 SecurityFilterChain、无 JWKS 校验），
 * 因此写接口实际未鉴权。这是已知缺口，已登记 docs/05，不是本块遗漏。</p>
 */
@RestController
@RequestMapping("/api/d/notify/v1")
public class TemplateController {

    private final TemplateService service;

    public TemplateController(TemplateService service) {
        this.service = service;
    }

    /** 模板列表（REQ-D-014）。 */
    @GetMapping("/templates")
    public List<TemplateResponse> list(@RequestParam(required = false) Boolean enabled) {
        return service.list(enabled).stream().map(TemplateResponse::from).toList();
    }

    /** 新建模板（REQ-D-014）。模板码全局唯一，重复返回 409。 */
    @PostMapping("/templates")
    public ResponseEntity<TemplateResponse> create(@Valid @RequestBody CreateTemplateRequest request) {
        TemplateResponse body = TemplateResponse.from(service.create(request.toCommand()));
        return ResponseEntity.status(HttpStatus.CREATED).body(body);
    }

    /** 查询单个模板（REQ-D-014）。 */
    @GetMapping("/templates/{templateCode}")
    public TemplateResponse get(@PathVariable String templateCode) {
        return TemplateResponse.from(service.get(templateCode));
    }

    /**
     * 修改模板（REQ-D-014）。
     *
     * <p>改动立即影响后续发送：发送链路每次从库里读模板，不缓存。</p>
     */
    @PutMapping("/templates/{templateCode}")
    public TemplateResponse update(@PathVariable String templateCode,
                                   @Valid @RequestBody UpdateTemplateRequest request) {
        return TemplateResponse.from(service.update(templateCode, request.toCommand()));
    }
}
