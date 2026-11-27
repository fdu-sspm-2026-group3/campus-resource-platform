package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.domain.ReservationCreated;
import com.fudan.csp.m1seat.infrastructure.ReservationReminderRepository;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class ReservationReminderPlanner {
    private final ReservationReminderRepository repository;
    private final ObjectMapper json;
    public ReservationReminderPlanner(ReservationReminderRepository repository,ObjectMapper json) {this.repository=repository; this.json=json;}
    public void plan(ReservationCreated b,long user,int before,int grace,Instant now) {
        for(String kind:List.of("BEFORE","GRACE")) {
            Instant due=kind.equals("BEFORE")?b.timeFrom().minusSeconds(before*60L):b.timeFrom().plusSeconds(grace*60L);
            String key="m1:reservation:"+b.reservationId()+":remind-"+kind.toLowerCase(Locale.ROOT);
            try {
                String body=json.writeValueAsString(Map.of("bizKey",key,"templateCode","SEAT_REMIND_"+kind+"_DEADLINE","channel","AUTO",
                        "recipients",List.of(Map.of("userId",user)),"variables",Map.of("roomName",b.roomName(),"seatNo",b.seatNo(),
                                "timeFrom",local(b.timeFrom()),"timeTo",local(b.timeTo()),
                                "checkinDeadline",local(b.checkinDeadline())),"scheduledAt",due.toString()));
                repository.plan(b.reservationId(),kind,body,due,now);
            } catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new IllegalStateException("提醒载荷无法保存",e);}
        }
    }
    private String local(Instant instant) {return instant.atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime().toString();}
}
