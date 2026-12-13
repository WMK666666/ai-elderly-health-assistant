package com.example.backend.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 监护关系绑定请求DTO
 * guardianId从SecurityContext获取，不接受前端传入
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GuardianRelationRequest {

    /**
     * 老人ID（与elderUsername二选一）
     */
    private Long elderId;

    /**
     * 老人用户名（与elderId二选一）
     */
    private String elderUsername;

    /**
     * 关系类型
     */
    private String relationType;

    /**
     * 老人的登录密码（2026-10-26 新增）。
     * <p>
     * <b>为什么绑定要老人密码</b>：原来只要知道一个 elderId 就能绑到任意老人身上，
     * 绑上之后家属端所有数据接口的归属校验全部放行 —— 等于把老人的用药、健康数据交出去。
     * 现在要求「老人账号 + 老人密码」同时对，才算真家属。
     * <p>
     * ⚠️ 这个字段只在服务端比对一次，不落库、不进日志。
     */
    private String elderPassword;
}
