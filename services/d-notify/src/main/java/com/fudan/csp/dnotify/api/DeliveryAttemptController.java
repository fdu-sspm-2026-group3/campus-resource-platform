package com.fudan.csp.dnotify.api;

import java.util.List;
import com.fudan.csp.dnotify.application.DeliveryAttempts;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/notify/v1/messages")
public class DeliveryAttemptController {
    private final DeliveryAttempts attempts;
    public DeliveryAttemptController(DeliveryAttempts attempts) { this.attempts = attempts; }
    @GetMapping("/{messageId}/attempts")
    public List<DeliveryAttempts.Attempt> list(@PathVariable String messageId) { return attempts.list(messageId); }
}
