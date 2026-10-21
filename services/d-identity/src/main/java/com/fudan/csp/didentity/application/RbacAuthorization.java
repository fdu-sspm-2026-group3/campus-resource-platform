package com.fudan.csp.didentity.application;

import java.util.Set;

/**
 * REQ-D-001：身份服务内部的 RBAC 读取契约，供后续测试与实现共享类型边界。
 *
 * <p>权限来自用户、角色、权限及两层绑定的有效关联，不从角色名称推断。
 * 用户必须存在、处于启用状态且未软删除；停用、软删除或不存在的主体没有
 * 有效角色和权限。角色、权限及对应绑定的软删除记录均不参与授权。</p>
 *
 * <p>调用方提供有效主体标识和权限码；本接口不承担调用方认证、资源级策略，
 * 也不定义 HTTP 响应中的 matchedRoles 或 reason。接口本身不注册实现 Bean，
 * 不提供占位返回；G2-03 通过该类型测试，G2-04 再提供业务实现。</p>
 */
public interface RbacAuthorization {

    /**
     * 判断请求权限是否来自主体的有效授权；无有效授权时拒绝。
     *
     * @param subjectId 主体用户标识
     * @param permissionCode 权限码，按原值匹配，不根据角色名称推断
     * @return 有效授权包含该权限时为 true，否则为 false
     */
    boolean hasPermission(long subjectId, String permissionCode);

    /**
     * 解析主体全部有效绑定的角色码；角色没有有效权限时仍保留该角色。
     *
     * @param subjectId 主体用户标识
     * @return 去重且不承诺迭代顺序的角色码集合；主体无有效角色时为空集
     */
    Set<String> resolveRoles(long subjectId);

    /**
     * 汇总全部有效角色提供的权限码；撤销一条路径不撤销其他有效路径。
     *
     * @param subjectId 主体用户标识
     * @return 去重且不承诺迭代顺序的权限码集合；主体无有效权限时为空集
     */
    Set<String> resolvePermissions(long subjectId);
}
