package com.fudan.csp.dnotify.api;

import com.fudan.csp.dnotify.application.InboxService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/notify/v1/inbox")
public class InboxController {
    private final InboxService service;
    public InboxController(InboxService service) { this.service = service; }
    @GetMapping
    public InboxService.Page list(@RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return service.list(unreadOnly, page, size);
    }
    @PutMapping("/{messageId}/read")
    public InboxService.ReadReceipt read(@PathVariable String messageId) { return service.read(messageId); }
}
