package com.example.backend.common.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 「这一盒药叫什么」的<b>唯一判据</b>。
 *
 * <h3>为什么要有这个类（2026-09-21，#42）</h3>
 * 在此之前，同一盒药在不同地方会念出<b>不同的名字</b>，因为取名字的写法散在 8 处、
 * 优先级各家自己定：
 * <ul>
 *   <li>药箱列表 / 详情（{@code UserMedicineBoxMapper.xml}）：俗名 → 通用名 → 备注里的机器标记；</li>
 *   <li>用药日历里同一个 DTO 上，{@code drugName} 取<b>俗名</b>、{@code boxDrugName} 取<b>通用名</b>
 *       —— 同一条数据自己跟自己不一致（{@code PlanServiceImpl} 两处都这样）；</li>
 *   <li>AI 侧（{@code DrugRef.displayName}）：通用名 → 商品名 → 俗名；</li>
 *   <li>家属短信（{@code ProgressiveReminderServiceImpl}）：俗名，取不到就印字面量「药物」。</li>
 * </ul>
 * 后果都是老人能撞见的：屏幕上是「三九感冒灵」，语音回话念「感冒灵颗粒」，
 * 家属收到的短信写着「今日睡前的<b>药物</b>已超时10分钟未服用」。
 *
 * <h3>口径</h3>
 * <b>箱里存的名字 → 俗名 → 通用名 → 商品名 → {@value #UNKNOWN}</b>。
 * <ul>
 *   <li>「箱里存的名字」放在最前，是因为它记的是<b>这一盒</b>当时的名字；
 *       有 {@code drug_id} 时它会是空（名字以药品库为准，避免同一件药因入箱路径不同而两个名字）。</li>
 *   <li>后面三个取<b>俗名优先</b>，与界面现行口径一致 —— 屏幕是老人唯一能"看"到的事实，
 *       回话、日历、短信都跟着屏幕走，才不会出现「听见一个名字、看见另一个名字」。</li>
 * </ul>
 * 凡是要"念出来 / 显示出来 / 存下来"的药名，都必须走本类，<b>不要在各处自己写 if-else 挑字段</b>。
 */
public final class DrugDisplayName {

    /** 三个字段都没有时印出来的兜底名。 */
    public static final String UNKNOWN = "未知药品";

    private DrugDisplayName() {
    }

    /**
     * 一盒药叫什么。用在「手上已经有药箱记录」的场合（列表、详情、日历、短信）。
     *
     * @param boxName     药箱那一行存的名字（{@code user_medicine_box.drug_name}），可为空
     * @param commonName  药品库俗名，可为空
     * @param genericName 药品库通用名，可为空
     * @param tradeName   药品库商品名，可为空
     * @return 一定非空；全都没有时返回 {@value #UNKNOWN}
     */
    public static String ofBox(String boxName, String commonName, String genericName, String tradeName) {
        String picked = firstPresent(boxName, commonName, genericName, tradeName);
        return picked == null ? UNKNOWN : picked;
    }

    /**
     * 只有药品库身份、还没有药箱记录时叫什么（AI 加药的回话、歧义候选名单）。
     */
    public static String ofDrug(String commonName, String genericName, String tradeName) {
        String picked = firstPresent(commonName, genericName, tradeName);
        return picked == null ? UNKNOWN : picked;
    }

    /**
     * 按本类口径取出第一个有内容的名字。
     *
     * @return 一个都没填时返回 {@code null}（而不是空串）——调用方要能分清
     *         「没有名字」和「名字是空字符串」这两种事，前者要兜底、后者要当成没填
     */
    public static String firstPresent(String... names) {
        if (names == null) {
            return null;
        }
        for (String name : names) {
            if (!missing(name)) {
                return name.trim();
            }
        }
        return null;
    }

    /**
     * 一件药的全部名字，按<b>念给老人听的先后</b>排好、去重去空。
     * <p>
     * 用于歧义反问（「您说的是「氯雷他定片」，还是「地氯雷他定片」？」）——
     * 老人不认字，只能靠耳朵分辨，所以念出来的第一个必须是屏幕上那个名字。
     */
    public static List<String> orderedNames(String commonName, String genericName, String tradeName) {
        List<String> names = new ArrayList<>(3);
        for (String name : new String[]{commonName, genericName, tradeName}) {
            if (missing(name)) {
                continue;
            }
            String trimmed = name.trim();
            if (!names.contains(trimmed)) {
                names.add(trimmed);
            }
        }
        return names;
    }

    /** 这个名字算不算「没填」。空串、纯空白都算。 */
    public static boolean missing(String name) {
        return name == null || name.isBlank();
    }

    /**
     * 界面上跟在主名后面的那个「另一个名字」，没有就返回 {@code null}。
     * <p>
     * 为什么需要它：药箱详情和用药日历都会写「三九感冒灵（999感冒灵）」——
     * 老人认得的可能是其中任意一个，两个都摆出来他能自己对上。
     * 但<b>括号里的名字必须不是主名自己</b>：从前详情页写的是
     * 「三九感冒灵（999感冒灵，三九感冒灵）」，把主名又抄了一遍，看着像系统犯糊涂。
     *
     * @param mainName   已经定好的主名
     * @param candidates 按口径排好的其它名字（俗名、通用名、商品名）
     */
    public static String aliasOf(String mainName, String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String candidate : candidates) {
            if (missing(candidate)) {
                continue;
            }
            String trimmed = candidate.trim();
            if (!trimmed.equals(mainName)) {
                return trimmed;
            }
        }
        return null;
    }

    /** 兜底值判定：拿到的是不是本类的兜底名（写日志/判"该不该去补名字"时用）。 */
    public static boolean isUnknown(String name) {
        return UNKNOWN.equals(name);
    }
}
