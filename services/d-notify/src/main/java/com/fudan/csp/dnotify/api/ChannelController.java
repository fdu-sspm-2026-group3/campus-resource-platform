package com.fudan.csp.dnotify.api;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fudan.csp.dnotify.api.dto.ChannelInfoResponse;
import com.fudan.csp.dnotify.application.ChannelService;

/**
 * 渠道查询接口（契约 paths./channels，REQ-D-013）。
 *
 * <p>供调用方决定 {@code channel} 取值：返回的 {@code enabled} 已经取过
 * "配置打开 且 有实现"的交集，调用方不必自己去猜哪个渠道会返回
 * {@code CHANNEL_UNAVAILABLE}。</p>
 */
@RestController
@RequestMapping("/api/d/notify/v1")
public class ChannelController {

    private final ChannelService service;

    public ChannelController(ChannelService service) {
        this.service = service;
    }

    @GetMapping("/channels")
    public List<ChannelInfoResponse> list() {
        return service.list().stream().map(ChannelInfoResponse::from).toList();
    }
}
