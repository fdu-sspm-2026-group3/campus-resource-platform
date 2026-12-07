package com.fudan.csp.m1seat.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m1seat.api.SearchFailure;
import com.fudan.csp.m1seat.infrastructure.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class CheckinService {
    public record Result(long reservationId,String status,Instant checkedInAt,boolean alreadyApplied) {}
    public record Code(long roomId,LocalDate date,String code,Instant expiresAt) {}
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private final CheckinRepository repository;
    private final BookingConfigClient config;
    private final Clock clock;
    private final ReservationDeadlineRepository deadlines;
    private final ReservationAuditRepository audit;
    private final ReservationCreationRepository rooms;
    private final ReservationCancellationRepository previews;
    private final MaintenanceRepository maintenance;
    private final Map<Long,String> devices;
    private final SecureRandom random=new SecureRandom();
    public CheckinService(CheckinRepository repository,BookingConfigClient config,Clock clock,ObjectMapper json,
            @Value("${m1.checkin.device-hashes:{}}") String hashes,ReservationAuditRepository audit, ReservationDeadlineRepository deadlines,
            ReservationCreationRepository rooms,ReservationCancellationRepository previews,MaintenanceRepository maintenance) {
        this.repository=repository; this.config=config; this.clock=clock;
        this.audit=audit;
        this.deadlines=deadlines;
        this.rooms=rooms; this.previews=previews; this.maintenance=maintenance;
        try {
            Map<Long,String> parsed=hashes.isBlank()?Map.of():json.readValue(hashes,new TypeReference<Map<Long,String>>() {});
            if(parsed==null || parsed.entrySet().stream().anyMatch(e->e.getKey()<1 || e.getValue()==null
                    || !e.getValue().matches("[0-9a-f]{64}")) || new HashSet<>(parsed.values()).size()!=parsed.size())
                throw new IllegalArgumentException();
            devices=Map.copyOf(parsed);
        } catch(Exception e) {throw new IllegalArgumentException("设备摘要配置无效或跨教室重复");}
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Code code(long room,String authorization) {
        if(room<1) throw new IllegalArgumentException();
        if(authorization==null || !authorization.startsWith("Bearer ") || authorization.length()>2048)
            throw failure(401,"UNAUTHENTICATED");
        String digest=hash(authorization.substring(7));
        Long bound=devices.entrySet().stream().filter(e->MessageDigest.isEqual(e.getValue().getBytes(StandardCharsets.US_ASCII),
                digest.getBytes(StandardCharsets.US_ASCII))).map(Map.Entry::getKey).findFirst().orElseThrow(()->failure(401,"UNAUTHENTICATED"));
        if(bound!=room) throw failure(403,"FORBIDDEN_MISSING_PERMISSION");
        LocalDate date=clock.instant().atZone(ZONE).toLocalDate();
        for(int attempt=0;attempt<3;attempt++) {
            var existing=repository.code(room,date);
            if(existing.isPresent()) return new Code(room,date,existing.get(),date.plusDays(1).atStartOfDay(ZONE).toInstant());
            byte[] bytes=new byte[6]; random.nextBytes(bytes); repository.createCode(room,date,HexFormat.of().formatHex(bytes));
        }
        throw failure(503,"UPSTREAM_UNAVAILABLE");
    }
    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=30)
    public Result check(long id,String code,String key,Jwt jwt,String trace) {
        Object permissions=jwt.getClaims().get("permissions");
        if(!(permissions instanceof Collection<?> p) || !p.contains("SEAT_BOOK")) throw failure(403,"FORBIDDEN_MISSING_PERMISSION");
        long user;
        try { user=Long.parseLong(jwt.getSubject()); if(user<1) throw new NumberFormatException(); }
        catch(NumberFormatException e) {throw failure(403,"FORBIDDEN_MISSING_PERMISSION");}
        if(key==null || key.isBlank() || key.length()>128 || code==null || code.isBlank() || code.length()>256 || id<1)
            throw new IllegalArgumentException();
        String fingerprint=hash(id+"|"+code);
        repository.lockKey(user,key);
        var receipt=repository.receipt(user,key);
        if(receipt.isPresent()) {
            if(!receipt.get().hash().equals(fingerprint)) throw failure(409,"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY");
            return receipt.get().result();
        }
        var preview=previews.preview(id,user).orElseThrow(()->failure(404,"RESOURCE_NOT_FOUND"));
        rooms.lockRoom(preview.room());
        var b=repository.booking(id).filter(r->r.user()==user).orElseThrow(()->failure(404,"RESOURCE_NOT_FOUND"));
        if(List.of("RESERVED","CHECKED_IN").contains(b.status()) && maintenance.blocked(b))
            throw failure(409,"SEAT_BLOCKED_BY_ROOM");
        Instant now=clock.instant();
        if(!b.status().equals("CHECKED_IN")) {
            if(!b.status().equals("RESERVED") || now.isBefore(b.from())) throw failure(409,"CONFLICT");
            Instant deadline=deadlines.saved(b).orElseGet(() -> b.from().plusSeconds(
                    config.positiveInteger("m1.checkin.window-minutes",jwt,trace)*60L));
            if(!now.isBefore(deadline) || !now.isBefore(b.to())) throw failure(409,"CHECKIN_WINDOW_EXPIRED");
        }
        long room=repository.codeRoom(code,now.atZone(ZONE).toLocalDate()).orElseThrow(()->failure(409,"CHECKIN_CODE_INVALID"));
        if(room!=b.room()) throw failure(409,"CHECKIN_CODE_ROOM_MISMATCH");
        boolean already=b.status().equals("CHECKED_IN");
        Instant checked=already?b.checkedIn():now.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if(!already) {
            repository.checkin(b,checked);
            audit.enqueue(id,ReservationAuditRepository.Kind.CHECKED_IN,b.status(),user,checked,trace);
        }
        var result=new Result(id,"CHECKED_IN",checked,already); repository.save(user,key,fingerprint,result); return result;
    }
    private static String hash(String value) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }
    private static SearchFailure failure(int status,String code) {return new SearchFailure(status,code,"签到请求未满足认证、预约或编码要求");}
}
