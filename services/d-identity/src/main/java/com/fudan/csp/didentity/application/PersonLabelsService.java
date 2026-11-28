package com.fudan.csp.didentity.application;

import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.IdentityUserRepository;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 业务服务负责记录关系；身份层只核实服务证明和最小当前姓名。 */
@Service
public class PersonLabelsService {
    private final AuditAccess access;
    private final IdentityUserRepository users;
    private final JdbcTemplate jdbc;
    public PersonLabelsService(AuditAccess access, IdentityUserRepository users, JdbcTemplate jdbc) {
        this.access=access;this.users=users;this.jdbc=jdbc;
    }
    public record Label(long id,String displayName) {}
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> labels(long actor,String signedService,String caller,String ids) {
        access.require(actor,"IDENTITY_AUTHORIZE_ANY");
        String registered=users.findServiceCode(actor).orElseThrow(AuditAccess::forbidden);
        if(!List.of("m2-room","m3-ticket").contains(registered)
                || !registered.equals(signedService) || !registered.equals(caller)) throw AuditAccess.forbidden();
        if(ids==null || ids.length()>639 || !ids.matches("[1-9][0-9]*(,[1-9][0-9]*){0,31}"))
            throw IdentityException.invalidArgument("姓名查询编号无效");
        var selected=new LinkedHashSet<Long>();
        try {
            for(String part:ids.split(",")) if(!selected.add(Long.parseLong(part)))
                throw IdentityException.invalidArgument("姓名查询编号不可重复");
        } catch(NumberFormatException invalid) { throw IdentityException.invalidArgument("姓名查询编号无效"); }
        var marks=String.join(",",java.util.Collections.nCopies(selected.size(),"?"));
        var items=jdbc.query("SELECT u.id,u.display_name FROM app_user u WHERE u.id IN ("+marks+")"
                +" AND u.enabled AND u.deleted_at IS NULL"
                +" AND NOT EXISTS(SELECT 1 FROM service_identity s WHERE s.user_id=u.id) ORDER BY u.id",
                (rs,n)->new Label(rs.getLong(1),rs.getString(2)),selected.toArray());
        return Map.of("items",items);
    }
}
