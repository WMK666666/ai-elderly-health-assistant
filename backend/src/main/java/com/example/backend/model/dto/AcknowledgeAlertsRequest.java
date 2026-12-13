package com.example.backend.model.dto;

import lombok.Data;

import java.util.List;

/**
 * 老人回应「过期药 / 缺药」提醒的请求 DTO。
 *
 * <p>对应老人端弹窗上的「我知道了」，以及他对 AI 说的同一句话。
 * <b>只记「今天不再念」</b>，不动任何药品数据。
 */
@Data
public class AcknowledgeAlertsRequest {

    /**
     * 要标记为已知晓的提醒键。
     * <p>
     * 传 {@code ["*"]} 表示整组已知晓（老人说「我知道了」就是这个意思）；
     * 也可以只传某几条，如 {@code ["expired", "shortage:12"]}。
     * 留空则什么都不记。
     */
    private List<String> keys;
}
