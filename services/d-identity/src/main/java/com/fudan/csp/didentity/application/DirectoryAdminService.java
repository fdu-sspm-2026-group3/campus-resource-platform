package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.domain.IdentityException;
import com.fudan.csp.didentity.infrastructure.DirectoryRepository;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DirectoryAdminService {
    private final DirectoryRepository repository;
    private final AdminMutation mutations;
    private final AuditAccess access;
    private final ObjectMapper json;

    public DirectoryAdminService(DirectoryRepository repository,AdminMutation mutations,AuditAccess access,ObjectMapper json) {
        this.repository=repository; this.mutations=mutations; this.access=access; this.json=json;
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> list(long caller,String kind,int page,int size) {
        access.require(caller,"IDENTITY_MANAGE");
        if(page<0 || size<1 || size>100) throw invalid();
        return repository.list(kind,page,size);
    }

    public JsonNode create(long caller,String kind,String key,JsonNode body) {
        fields(body,Set.of("code","name","description"));
        String code=text(body,"code",64),name=text(body,"name",128),description=description(body);
        if(!code.matches("[A-Z][A-Z0-9_-]{0,63}")) throw invalid();
        return mutations.execute(caller,"POST:/admin/"+kind,key,mutations.fingerprint(body),()->{
            JsonNode after=repository.create(kind,code,name,description);
            return new AdminMutation.Change(kind,after.path("id").asLong(),"CREATE",null,after,after);
        });
    }

    public JsonNode update(long caller,String kind,long id,String key,JsonNode body) {
        if(id<1) throw invalid();
        fields(body,Set.of("name","description"));
        String name=text(body,"name",128),description=description(body);
        return mutations.execute(caller,"PUT:/admin/"+kind+"/"+id,key,mutations.fingerprint(body),()->{
            JsonNode before=repository.find(kind,id);
            JsonNode after=repository.update(kind,id,name,description);
            return new AdminMutation.Change(kind,id,"UPDATE",before,after,after);
        });
    }

    public void delete(long caller,String kind,long id,String key) {
        if(id<1) throw invalid();
        mutations.execute(caller,"DELETE:/admin/"+kind+"/"+id,key,mutations.fingerprint(json.createObjectNode().put("id",id)),()->{
            JsonNode before=repository.find(kind,id);
            if(before.path("builtIn").asBoolean()) throw AdminMutation.conflict("内置角色和权限不能删除");
            repository.delete(kind,id);
            JsonNode after=json.createObjectNode().put("id",id).put("deleted",true);
            return new AdminMutation.Change(kind,id,"DELETE",before,after,after);
        });
    }

    private void fields(JsonNode body,Set<String> allowed) {
        if(body==null || !body.isObject()) throw invalid();
        var names=body.fieldNames();
        while(names.hasNext()) if(!allowed.contains(names.next())) throw invalid();
    }
    private String text(JsonNode body,String field,int max) {
        JsonNode value=body.path(field);
        if(!value.isTextual() || value.textValue().isBlank() || value.textValue().length()>max) throw invalid();
        return value.textValue();
    }
    private String description(JsonNode body) {
        if(!body.hasNonNull("description")) return null;
        JsonNode value=body.path("description");
        if(!value.isTextual() || value.textValue().length()>512) throw invalid();
        return value.textValue();
    }
    private IdentityException invalid() { return IdentityException.invalidArgument("目录字段、标识或分页参数无效"); }
}
