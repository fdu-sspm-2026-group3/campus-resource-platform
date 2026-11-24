package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.infrastructure.AdminBindingRepository;
import com.fudan.csp.didentity.infrastructure.AdminChangeRepository;
import com.fudan.csp.didentity.infrastructure.DirectoryRepository;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BindingAdminService {
    private final AdminBindingRepository bindings;
    private final DirectoryRepository directories;
    private final AdminChangeRepository changes;
    private final AdminMutation mutations;
    private final AuditAccess access;
    private final ObjectMapper json;
    public BindingAdminService(AdminBindingRepository bindings,DirectoryRepository directories,AdminChangeRepository changes,
            AdminMutation mutations,AuditAccess access,ObjectMapper json) {
        this.bindings=bindings; this.directories=directories; this.changes=changes;
        this.mutations=mutations; this.access=access; this.json=json;
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public JsonNode get(long caller,long role) {
        access.require(caller,"IDENTITY_MANAGE"); AdminInputs.id(role); return view(role);
    }

    public JsonNode replace(long caller,long role,String key,JsonNode body) {
        AdminInputs.id(role); AdminInputs.fields(body,Set.of("permissionIds"));
        Set<Long> ids=AdminInputs.ids(body.path("permissionIds"));
        return mutations.execute(caller,"PUT:/admin/roles/"+role+"/permissions",key,mutations.fingerprint(body),()->{
            JsonNode before=view(role);
            Set<String> codes=bindings.validatePermissions(ids);
            if(bindings.serviceRole(role) && !ServiceAccountService.GRANTS.containsAll(codes)) throw AdminInputs.invalid();
            bindings.rolePermissions(role,ids);
            JsonNode after=view(role);
            return new AdminMutation.Change("roles",role,"REPLACE_PERMISSIONS",before,after,after);
        });
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> changes(long caller,String kind,Long resource,int page,int size) {
        access.require(caller,"IDENTITY_MANAGE"); AdminInputs.page(page,size);
        if(resource!=null) AdminInputs.id(resource);
        if(kind!=null && !Set.of("users","roles","permissions","departments","service-accounts").contains(kind)) throw AdminInputs.invalid();
        return changes.list(kind,resource,page,size);
    }

    private JsonNode view(long role) {
        directories.find("roles",role);
        var result=json.createObjectNode().put("roleId",role);
        result.set("permissionIds",json.valueToTree(bindings.permissionIds(role)));
        return result;
    }
}
