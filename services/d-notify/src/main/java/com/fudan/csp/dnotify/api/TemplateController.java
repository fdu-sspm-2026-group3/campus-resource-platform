package com.fudan.csp.dnotify.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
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
 * <p>模板写操作由安全过滤器使用当前 {@code NOTIFY_ADMIN} 权限保护。</p>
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
    public ResponseEntity<String> create(@Valid @RequestBody CreateTemplateRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ResponseEntity.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                .body(service.create(request.toCommand(), key));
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
    public ResponseEntity<String> update(@PathVariable String templateCode,
            @Valid @RequestBody UpdateTemplateRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(service.update(templateCode, request.toCommand(), key));
    }
}
