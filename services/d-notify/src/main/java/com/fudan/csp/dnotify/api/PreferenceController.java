package com.fudan.csp.dnotify.api;

import com.fudan.csp.dnotify.application.PreferenceService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/d/notify/v1/preferences")
public class PreferenceController {
    private final PreferenceService service;
    public PreferenceController(PreferenceService service) { this.service = service; }
    @GetMapping public PreferenceService.Preferences get() { return service.get(); }
    @PutMapping public PreferenceService.Preferences put(@RequestHeader("Idempotency-Key") String key,
            @RequestBody PreferenceService.Preferences body) { return service.put(key, body.channels()); }
}
