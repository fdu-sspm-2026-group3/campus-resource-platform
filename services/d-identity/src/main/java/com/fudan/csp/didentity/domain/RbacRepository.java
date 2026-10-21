package com.fudan.csp.didentity.domain;

import java.util.Set;

/** REQ-D-001：身份库中有效授权的只读投影端口。 */
public interface RbacRepository {
    Set<String> findRoleCodes(long subjectId);

    Set<String> findPermissionCodes(long subjectId);
}
