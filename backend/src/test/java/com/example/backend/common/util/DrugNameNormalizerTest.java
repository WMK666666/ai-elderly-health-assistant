package com.example.backend.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 药品名称提取工具单元测试
 * 覆盖:说明书文本提取、说明书内容过滤、空输入防护
 */
class DrugNameNormalizerTest {

    private final DrugNameNormalizer normalizer = new DrugNameNormalizer();

    @Test
    void extractDrugName_fromFullInstructionText_returnsDrugName() {
        String ocrText = "感冒灵颗粒\n"
                + "【药品名称】感冒灵颗粒\n"
                + "【成　份】三叉苦、金盏银盘、野菊花\n"
                + "【用法用量】开水冲服，一次1袋，一日3次\n"
                + "【生产企业】华润三九医药股份有限公司";
        String result = normalizer.extractDrugName(ocrText);
        assertNotNull(result);
        assertTrue(result.contains("感冒灵"), "应提取出药品名,实际: " + result);
    }

    @Test
    void extractDrugName_nullOrBlank_returnsNull() {
        assertNull(normalizer.extractDrugName(null));
        assertNull(normalizer.extractDrugName(""));
        assertNull(normalizer.extractDrugName("   "));
    }

    @Test
    void extractDrugName_onlyInstructionContent_returnsNull() {
        // 只有说明书内容,没有药品名模式
        String text = "【适应症】解热镇痛\n【用法用量】口服\n【贮藏】密封保存";
        assertNull(normalizer.extractDrugName(text));
    }

    @Test
    void extractDrugName_withSpecification_cleansSpec() {
        String ocrText = "阿莫西林胶囊 0.5g*24粒\n国药准字H20003263";
        String result = normalizer.extractDrugName(ocrText);
        assertNotNull(result);
        assertTrue(result.contains("阿莫西林"), "应提取出药品名,实际: " + result);
    }

    @Test
    void extractDrugName_shortNoiseLines_returnsNull() {
        assertNull(normalizer.extractDrugName("a\nb\n1\n2"));
    }

    // ---------- 别名：只能在整名对得上时才替换 ----------

    @Test
    void normalize_泰诺林_不被拆成别的东西() {
        // 原先用子串替换：表里的「泰诺 → 酚麻美敏片」会把「泰诺林」拼成「酚麻美敏片林」。
        // 而这盒药若在药品库里查不到，那个错名字会被当成新药入库、直接进老人的药箱
        assertEquals("泰诺林", normalizer.normalize("泰诺林"));
    }

    @Test
    void normalize_牛黄解毒丸_不被塞进别人的剂型() {
        assertEquals("牛黄解毒丸", normalizer.normalize("牛黄解毒丸"));
        assertEquals("黄连上清丸", normalizer.normalize("黄连上清丸"));
        // 「复方甘草口服液」原先两头受害：先被别名表拼成「复方甘草片口服液」，
        // 再被「砍冗余前缀」那一步削成「甘草口服液」。两步都已废止。
        assertEquals("复方甘草口服液", normalizer.normalize("复方甘草口服液"));
    }

    @Test
    void normalize_药名前半截不被当废话砍掉() {
        // 以前有一张「冗余前缀/后缀」表，把 复方/口服/外用/医用/药品 一律当废话砍掉。
        // 可这些都是药名的一部分：「口服补液盐」砍完就成了「补液盐」，老人对着药盒认不出。
        assertEquals("口服补液盐", normalizer.normalize("口服补液盐"));
        assertEquals("医用酒精", normalizer.normalize("医用酒精"));
        assertEquals("复方甘草片", normalizer.normalize("复方甘草片"));
    }

    @Test
    void normalize_整名对得上时仍然要换() {
        assertEquals("酚麻美敏片", normalizer.normalize("泰诺"));
        assertEquals("布洛芬缓释胶囊", normalizer.normalize("芬必得"));
        assertEquals("硝苯地平控释片", normalizer.normalize("拜新同"));
    }

    @Test
    void normalize_组合名也照旧生效() {
        assertEquals("999感冒灵", normalizer.normalize("三九感冒灵"));
        assertEquals("999感冒灵颗粒", normalizer.normalize("999感冒灵颗粒"));
    }

    @Test
    void normalize_表里没有的名字原样返回() {
        assertEquals("阿司匹林肠溶片", normalizer.normalize("阿司匹林肠溶片"));
        assertEquals("布洛芬混悬液", normalizer.normalize("布洛芬混悬液"));
    }
}
