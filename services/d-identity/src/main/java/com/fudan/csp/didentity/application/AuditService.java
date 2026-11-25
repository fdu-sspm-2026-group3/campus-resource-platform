package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.AuditRepository;
import com.fudan.csp.didentity.infrastructure.AuditRepository.Filter;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditService {
    private final AuditAccess access;
    private final AuditRepository repository;
    private final Clock clock;

    public AuditService(AuditAccess access,AuditRepository repository,Clock clock) {
        this.access=access; this.repository=repository; this.clock=clock;
    }

    @Transactional
    public void accept(long caller,String signedService,String header,String key,JsonNode body) {
        String service=access.service(caller,signedService,header);
        if(key==null || key.isBlank() || key.length()>128) {
            throw IdentityException.invalidArgument("缺少或非法的 Idempotency-Key");
        }
        AuditInput input=AuditInput.parse(body);
        if(!service.equals(input.service())) throw AuditAccess.forbidden();
        repository.accept(caller,key,input,OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> query(long caller,String from,String to,String service,Long actor,
            String resourceType,String resourceId,int page,int size) {
        access.require(caller,"AUDIT_READ");
        OffsetDateTime start=date(from),end=date(to);
        if(page<0 || size<1 || size>100 || (actor!=null && actor<1)
                || (start!=null && end!=null && !start.isBefore(end))) throw invalid();
        for(String text:new String[]{service,resourceType,resourceId}) {
            if(text!=null && text.isBlank()) throw invalid();
        }
        return repository.query(new Filter(start,end,service,actor,resourceType,resourceId,page,size));
    }

    private OffsetDateTime date(String input) {
        if(input==null) return null;
        try { return OffsetDateTime.parse(input); }
        catch(Exception e) { throw invalid(); }
    }

    private IdentityException invalid() {
        return IdentityException.invalidArgument("审计查询范围或分页参数无效");
    }
}
