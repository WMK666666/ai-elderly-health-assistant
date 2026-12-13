package com.example.backend.service;

import com.example.backend.common.BusinessException;
import com.example.backend.common.ResponseCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * 数据归属判据 —— <b>全项目只此一处</b>。
 *
 * <p><b>为什么要有这个类（2026-10-26 安全审计）</b>：
 * 紧急联系人与老人通知这两组接口，原先都是「传什么 id 就操作什么 id」，
 * 登录用户换个数字就能读写别人家的数据。四组漏洞里最严重的一组就是它们
 * （实测：只绑定了老人1 的家属账号，能读到老人6 的联系人姓名与电话，还能改、能加、能删）。
 *
 * <p>修法不是在每个接口里各写一段 if —— 那样下次加接口又会漏。
 * 判据收在这里，谁要碰「某个老人的数据」，就先调 {@link #requireSelfOrGuardian(Long)}。
 *
 * <p><b>判据</b>：
 * <ol>
 *   <li>请求人就是这位老人本人 → 放行；</li>
 *   <li>请求人是家属，且与该老人存在 {@code active} 的监护关系 → 放行；</li>
 *   <li>其余一律 403。</li>
 * </ol>
 *
 * <p>⚠️ <b>调用方注意</b>：elderId 必须是从库里查出来的真实归属，
 * <b>绝不能直接信任请求体里的 elderId</b> —— 否则攻击者把 body 里的 elderId 改成自己的就绕过了。
 */
@Component
public class OwnershipGuard {

    private final GuardianService guardianService;

    public OwnershipGuard(GuardianService guardianService) {
        this.guardianService = guardianService;
    }

    /**
     * 当前登录用户的 id（数据库主键）。未认证直接抛 401，不返回 null ——
     * 返回 null 会让调用方写成「null 就跳过校验」，那正好是漏洞的形状。
     */
    public Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof Long)) {
            throw new BusinessException(ResponseCode.UNAUTHORIZED, "未认证或认证已过期，请重新登录");
        }
        return (Long) authentication.getPrincipal();
    }

    /**
     * 要求「本人 或 已绑定家属」，否则 403。
     *
     * @param elderId 这条数据真实所属的老人 id（应从库里查出，不要用请求体里的值）
     */
    public void requireSelfOrGuardian(Long elderId) {
        if (elderId == null) {
            throw new BusinessException(ResponseCode.PARAM_ERROR, "无法确认这条数据属于哪位老人");
        }
        Long me = currentUserId();
        if (me.equals(elderId)) {
            return;
        }
        // hasPermission 只认 status=active 的监护关系，解绑过的、待确认的都过不去
        if (guardianService.hasPermission(me, elderId)) {
            return;
        }
        throw new BusinessException(ResponseCode.FORBIDDEN, "无权访问该老人数据");
    }
}
