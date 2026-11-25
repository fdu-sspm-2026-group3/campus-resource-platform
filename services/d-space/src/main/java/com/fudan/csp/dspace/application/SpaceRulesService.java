package com.fudan.csp.dspace.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fudan.csp.dspace.infrastructure.SpaceManagementRepository;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SpaceRulesService {
    private final SpaceManagementRepository repository;
    private final SpaceManagementService management;
    private final ObjectMapper json;
    public SpaceRulesService(SpaceManagementRepository repository, SpaceManagementService management, ObjectMapper json) {
        this.repository=repository; this.management=management; this.json=json;
    }
    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public JsonNode rules(long room, boolean v2) {
        management.room(room,v2);
        return configuration(room);
    }
    public JsonNode configuration(long room) {
        var result=json.createObjectNode(); var weekly=result.putArray("weeklyOpenWindows");
        var groups=new TreeMap<Integer,ArrayNode>();
        for(var row:repository.weekly(room)) {
            int day=((Number)row.get("day_of_week")).intValue();
            groups.computeIfAbsent(day,d -> json.createArrayNode()).add(window(row));
        }
        groups.forEach((day,windows) -> weekly.addObject().put("dayOfWeek",day).set("windows",windows));
        var exceptions=result.putArray("openWindowExceptions");
        for(var row:repository.exceptions(room)) {
            var item=exceptions.addObject().put("date",row.get("exception_date").toString()).put("reason",row.get("reason").toString());
            var windows=item.putArray("windows");
            repository.exceptionWindows(((Number)row.get("id")).longValue()).forEach(w -> windows.add(window(w)));
        }
        return result;
    }
    private JsonNode window(Map<String,Object> row) {
        return json.createObjectNode().put("from",time(((Number)row.get("start_minute")).intValue()))
                .put("to",time(((Number)row.get("end_minute")).intValue()));
    }
    private String time(int minute) { return String.format(Locale.ROOT,"%02d:%02d",minute/60,minute%60); }
}
