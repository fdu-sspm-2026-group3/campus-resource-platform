package com.fudan.csp.didentity.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.didentity.infrastructure.AdminBindingRepository;
import com.fudan.csp.didentity.infrastructure.AdminUserRepository;
import java.util.Map;
import java.util.Set;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserAdminService {
    private final AdminUserRepository users;
    private final AdminBindingRepository bindings;
    private final AdminMutation mutations;
    private final AuditAccess access;
    private final PasswordEncoder passwords;
    private final ObjectMapper json;
    public UserAdminService(AdminUserRepository users,AdminBindingRepository bindings,AdminMutation mutations,
            AuditAccess access,PasswordEncoder passwords,ObjectMapper json) {
        this.users=users; this.bindings=bindings; this.mutations=mutations;
        this.access=access; this.passwords=passwords; this.json=json;
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> list(long caller,int page,int size,String q,Long departmentId,boolean unassigned,Boolean enabled) {
        access.require(caller,"IDENTITY_MANAGE"); AdminInputs.page(page,size);
        if (q!=null && q.length()>128 || departmentId!=null && (departmentId<1 || unassigned)) throw AdminInputs.invalid();
        return users.list(page,size,q==null ? "" : q.strip(),departmentId,unassigned,enabled);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public JsonNode get(long caller,long id) {
        access.require(caller,"IDENTITY_MANAGE"); AdminInputs.id(id); return users.find(id);
    }

    public JsonNode create(long caller,String key,JsonNode body) {
        AdminInputs.fields(body,Set.of("username","password","displayName","departmentId","enabled","roleIds"));
        String username=AdminInputs.text(body,"username",64),name=AdminInputs.text(body,"displayName",128);
        if(!username.matches("[A-Za-z0-9][A-Za-z0-9._-]{2,63}")) throw AdminInputs.invalid();
        String password=AdminInputs.password(body);
        Long department=AdminInputs.department(body);
        boolean enabled=AdminInputs.enabled(body,true);
        Set<Long> roles=body.has("roleIds")?AdminInputs.ids(body.path("roleIds")):Set.of();
        return mutations.execute(caller,"POST:/admin/users",key,mutations.fingerprint(body),()->{
            department(department); bindings.validateRoles(roles);
            long id=users.create(username,passwords.encode(password),name,department,enabled);
            bindings.userRoles(id,roles);
            JsonNode after=users.find(id);
            return new AdminMutation.Change("users",id,"CREATE",null,after,after);
        });
    }

    public JsonNode update(long caller,long id,String key,JsonNode body) {
        AdminInputs.id(id);
        AdminInputs.fields(body,Set.of("displayName","departmentId","enabled","password"));
        String name=AdminInputs.text(body,"displayName",128);
        Long department=AdminInputs.department(body);
        boolean enabled=AdminInputs.enabled(body,false);
        String password=body.has("password")?AdminInputs.password(body):null;
        return mutations.execute(caller,"PUT:/admin/users/"+id,key,mutations.fingerprint(body),()->{
            JsonNode before=users.find(id); department(department);
            users.update(id,name,department,enabled,password==null?null:passwords.encode(password));
            JsonNode after=users.find(id);
            var history=after.deepCopy();
            if(password!=null) ((com.fasterxml.jackson.databind.node.ObjectNode)history).put("passwordChanged",true);
            return new AdminMutation.Change("users",id,"UPDATE",before,history,after);
        });
    }

    public void delete(long caller,long id,String key) {
        AdminInputs.id(id);
        mutations.execute(caller,"DELETE:/admin/users/"+id,key,mutations.fingerprint(json.createObjectNode().put("id",id)),()->{
            JsonNode before=users.find(id); users.delete(id);
            JsonNode after=json.createObjectNode().put("id",id).put("deleted",true);
            return new AdminMutation.Change("users",id,"DELETE",before,after,after);
        });
    }

    public JsonNode roles(long caller,long id,String key,JsonNode body) {
        AdminInputs.id(id); AdminInputs.fields(body,Set.of("roleIds"));
        Set<Long> roles=AdminInputs.ids(body.path("roleIds"));
        return mutations.execute(caller,"PUT:/admin/users/"+id+"/roles",key,mutations.fingerprint(body),()->{
            JsonNode before=users.find(id); bindings.validateRoles(roles); bindings.userRoles(id,roles);
            JsonNode after=users.find(id);
            return new AdminMutation.Change("users",id,"REPLACE_ROLES",before,after,after);
        });
    }

    private void department(Long id) { if(id!=null && !users.departmentExists(id)) throw AdminInputs.invalid(); }
}
