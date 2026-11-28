package com.fudan.csp.dnotify.api;

import com.fudan.csp.dnotify.application.DeliveryAddressService;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/notify/v1/delivery-address")
public class DeliveryAddressController {
    private final DeliveryAddressService service;
    public DeliveryAddressController(DeliveryAddressService service) { this.service = service; }
    @GetMapping public DeliveryAddressService.Address get() { return service.get(); }
    @PutMapping public DeliveryAddressService.Address put(@RequestHeader("Idempotency-Key") String key,
            @RequestBody Map<String, Object> body) {
        if (body.size() != 1 || !body.containsKey("email")
                || body.get("email") != null && !(body.get("email") instanceof String))
            throw new com.fudan.csp.dnotify.domain.NotifyException(
                    com.fudan.csp.dnotify.domain.ErrorCode.INVALID_ARGUMENT, 400, "只允许设置本人通知邮箱");
        return service.put(key, (String) body.get("email"));
    }
}
