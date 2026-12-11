package com.fudan.csp.dnotify.api;

import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fudan.csp.dnotify.api.dto.CreateMessageRequest;
import com.fudan.csp.dnotify.api.dto.MessagePageResponse;
import com.fudan.csp.dnotify.api.dto.MessageResponse;
import com.fudan.csp.dnotify.application.CreateResult;
import com.fudan.csp.dnotify.application.MessageService;
import com.fudan.csp.dnotify.application.MessageView;
import com.fudan.csp.dnotify.domain.ErrorCode;
import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.MessageStatus;
import com.fudan.csp.dnotify.domain.NotifyException;

import jakarta.validation.Valid;

/**
 * 通知消息接口（契约 paths./messages）。
 *
 * <p>路径前缀 {@code /api/d/notify/v1} 由 {@code @RequestMapping} 声明，
 * 与契约 servers 的 basePath 一致。</p>
 */
@RestController
@RequestMapping("/api/d/notify/v1")
public class MessageController {

    private final MessageService service;

    public MessageController(MessageService service) {
        this.service = service;
    }

    /**
     * 创建通知（REQ-D-012）。
     *
     * <p>{@code Idempotency-Key} 必填，由 {@code @RequestHeader} 强制；
     * 缺失时由 {@link GlobalExceptionHandler} 转为 400。</p>
     *
     * <p>返回码区分幂等命中：新建 → 202，命中已有 bizKey → 200（契约约定）。</p>
     */
    @PostMapping("/messages")
    public ResponseEntity<MessageResponse> create(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Caller-Service", required = false) String callerService,
            @Valid @RequestBody CreateMessageRequest request) {

        if (!idempotencyKey.equals(request.bizKey())) {
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400,
                    "Idempotency-Key 必须等于 bizKey");
        }
        if (request.channel() == Channel.EMAIL
                && request.recipients().stream().anyMatch(r -> r.email() == null || r.email().isBlank())
                || request.channel() == Channel.WECHAT
                && request.recipients().stream().anyMatch(r -> r.wechatOpenId() == null || r.wechatOpenId().isBlank())) {
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "指定渠道需要每位收件人的对应地址");
        }
        CreateResult result = service.create(request.toCommand());
        HttpStatus status = result.idempotentHit() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(MessageResponse.from(service.findById(result.view().messageId())));
    }

    /** 查询单条（REQ-D-016）。 */
    @GetMapping("/messages/{messageId}")
    public MessageResponse get(@PathVariable String messageId) {
        return MessageResponse.from(service.findById(messageId));
    }

    /**
     * 取消未发送的定时通知（REQ-D-015）。
     *
     * <p>用于预约取消 / 申请撤销时撤销待发提醒。非 {@code SCHEDULED} 状态返回 409。</p>
     */
    @DeleteMapping("/messages/{messageId}")
    public MessageResponse cancel(@PathVariable String messageId) {
        return MessageResponse.from(service.cancel(messageId));
    }

    /** 查询列表（REQ-D-016）。 */
    @GetMapping("/messages")
    public MessagePageResponse list(
            @RequestParam(required = false) String bizKey,
            @RequestParam(required = false) MessageStatus status,
            @RequestParam(required = false) Channel channel,
            @RequestParam(required = false) Long recipientUserId,
            @RequestParam(required = false) String businessKind,
            @RequestParam(required = false) Long businessId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        if (page < 0 || size < 1 || size > 100 || bizKey != null && bizKey.length() > 200) {
            throw new NotifyException(ErrorCode.INVALID_ARGUMENT, 400, "分页或业务键参数超出允许范围");
        }
        Page<MessageView> result = service.search(bizKey, status == null ? null : status.name(),
                channel == null ? null : channel.name(), recipientUserId, businessKind, businessId, page, size);
        List<MessageResponse> items = result.getContent().stream()
                .map(MessageResponse::from)
                .toList();
        return new MessagePageResponse(items, result.getTotalElements(), page, size);
    }
}
