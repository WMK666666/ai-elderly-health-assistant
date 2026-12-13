package com.example.backend.service.ai;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.backend.common.util.PackageSizeParser.PackageSize;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.model.entity.DrugBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「按药名取一盒装量」单测。
 * <p>
 * 两条约束值得单独立测，因为它们在真库上很难重现：
 * <ol>
 *   <li><b>先按商品名查</b>。库里的规格是按行存的——同为「感冒灵颗粒」，
 *       999感冒灵那行是 {@code 10g*9袋}、三九感冒灵那行是 {@code 10g*10袋}。
 *       一行 OR 加 LIMIT 1 等于随便挑一行，问出来的装量会飘；</li>
 *   <li><b>拿不到就返回 null，绝不编</b>。规格串里读不出「一整份装多少」时只能认不知道：
 *       编一个「1」出来，老人按它答的份数就会被算错。</li>
 * </ol>
 * <p>
 * <b>2026-09-21 口径修正：</b>「{@code 100ml}」这种整瓶型<b>不再算查不到</b>——
 * 一整瓶本身就是装量，读出来是「100 毫升 / 一瓶」。原先一律返回 null 时，
 * 库里五分之一（20/96 条，几乎全是糖浆、滴剂、软膏）永远答不出「一盒多少」，
 * 而提问那边还在拿「比如一盒」举例，成了「先说能、后说查不到」。
 * 真正该返回 null 的是<b>拿不准</b>的：片重（{@code 每片重0.7克}）、多瓶装
 * （{@code 60g+60g}）、只有单次剂量没有装量（{@code 0.25mg}）。
 */
@ExtendWith(MockitoExtension.class)
class DrugSpecLookupTest {

    @Mock private DrugBaseMapper drugBaseMapper;

    private DrugSpecLookup lookup;

    @BeforeEach
    void setUp() {
        lookup = new DrugSpecLookup(drugBaseMapper);
    }

    @Test
    void 先按商品名查_老人说的是药盒上印的那个名字() {
        // 老人手里那盒印的是「999感冒灵」，就该落到那一行的 10g*9袋 上
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any()))
                .thenReturn(drug("感冒灵颗粒", "999感冒灵", "10g*9袋"));

        PackageSize size = lookup.packageSizeOf("999感冒灵");

        assertEquals("9袋", size.describe());
        verify(drugBaseMapper, times(1)).selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any());
    }

    @Test
    void 商品名查不到才退到通用名() {
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any()))
                .thenReturn(null)                                   // 商品名那一列没有
                .thenReturn(drug("感冒灵颗粒", null, "10g*10袋"));    // 通用名命中

        assertEquals("10袋", lookup.packageSizeOf("感冒灵颗粒").describe());
    }

    @Test
    void 一整瓶的规格_读得出装量_不再是查不到() {
        // 糖浆按瓶说：「一盒」在老人嘴里就是「一瓶」，照他手上的东西问才对
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any()))
                .thenReturn(drug("对乙酰氨基酚混悬液", "泰诺林混悬液", "100ml"));

        PackageSize size = lookup.packageSizeOf("泰诺林混悬液");

        assertEquals("100毫升", size.describe());
        assertEquals("瓶", size.containerWord(), "问「一共买了多少」该问他买了几瓶，不是几盒");
    }

    @Test
    void 拿不准的还是必须空着_绝不猜() {
        // 片重不是装量：当成「一盒 0.7 克」会毁掉「还能吃几天」
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any()))
                .thenReturn(drug("辛伐他汀片", null, "每片重0.7克（薄膜衣片）"))
                // 两瓶装：一整盒到底 60 还是 120 得问老人才知道，猜哪个都是编
                .thenReturn(drug("云南白药气雾剂", null, "60g+60g"))
                // 只有单次剂量、没有装量（地高辛片）
                .thenReturn(drug("地高辛片", null, "0.25mg"));

        assertNull(lookup.packageSizeOf("辛伐他汀片"), "片重不是一盒装量");
        assertNull(lookup.packageSizeOf("云南白药气雾剂"), "多瓶装算不准");
        assertNull(lookup.packageSizeOf("地高辛片"), "只有单次剂量，不是装量");
    }

    @Test
    void 查库出错也不把老人正在办的事弄挂() {
        when(drugBaseMapper.selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any()))
                .thenThrow(new RuntimeException("连接池超时"));

        assertNull(lookup.packageSizeOf("999感冒灵"),
                "取装量只是「把问题问得更好答」，查库失败不该抛到语音链路上");
    }

    @Test
    void 名字为空或过长_连库都不查() {
        // 过长的一定是「拿一整句话当药名」，查了也是白查
        assertNull(lookup.packageSizeOf(""));
        assertNull(lookup.packageSizeOf(null));
        assertNull(lookup.packageSizeOf("这是一整句话而不是药名".repeat(5)));

        verify(drugBaseMapper, never()).selectOne(ArgumentMatchers.<Wrapper<DrugBase>>any());
    }

    private static DrugBase drug(String genericName, String tradeName, String specification) {
        DrugBase drug = new DrugBase();
        drug.setGenericName(genericName);
        drug.setTradeName(tradeName);
        drug.setSpecification(specification);
        return drug;
    }
}
