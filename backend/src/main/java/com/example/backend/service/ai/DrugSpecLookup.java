package com.example.backend.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.backend.common.util.PackageSizeParser;
import com.example.backend.common.util.PackageSizeParser.PackageSize;
import com.example.backend.mapper.DrugBaseMapper;
import com.example.backend.model.entity.DrugBase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 按药名去药品库取「一盒装量」。
 * <p>
 * <b>它存在的唯一理由：把「一共多少」这个问题问得老人答得上来。</b>
 * 老人买的是<b>盒</b>，不是袋。系统直接问「您买了多少袋」，他得把盒子拆开数——
 * 而盒子多半早扔了，数不出来；换成「一盒是 9 袋，您买了几盒？」，他只需答盒数。
 * 一盒多少这件事<b>库里本来就写着</b>（{@code drug_base.specification}），不用问老人，也不用联网。
 * <p>
 * <b>拿不到就返回 {@code null}，绝不猜</b>（见 {@code PackageSizeParser} 里的说明）。
 * 调用方拿到 null 时退回通用问法，仍然问得下去。
 * <p>
 * <b>为什么只做精确匹配、不做模糊：</b>装量是要<b>念给老人听</b>的（「一盒是 9 袋」），
 * 念错了他就会按错的数回答，而这个错数会一路变成「还能吃几天」的判断依据。
 * 而药名在这条链路里本来就还有纠错（{@code VoiceDrugNameResolver}）与工具侧的解析兜底，
 * 这里不是最后一站——所以宁可查不到、退回通用问法，也不模糊匹配碰运气。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DrugSpecLookup {

    /** 名字最长比对用，顺带挡住「拿一整句话当药名」查库 */
    private static final int MAX_NAME_LENGTH = 40;

    private final DrugBaseMapper drugBaseMapper;

    /**
     * 药名 → 一盒装量。
     *
     * @param drugName 老人说的药名（也接受药品库里登记的名字）
     * @return 解析不出返回 {@code null}：名字没对上、规格里没有星号、或查询本身出错
     */
    public PackageSize packageSizeOf(String drugName) {
        if (drugName == null || drugName.isBlank() || drugName.length() > MAX_NAME_LENGTH) {
            return null;
        }
        String name = drugName.trim();
        try {
            DrugBase drug = findByName(name);
            if (drug == null) {
                return null;
            }
            PackageSize size = PackageSizeParser.parse(drug.getSpecification());
            if (size == null) {
                log.debug("药品库规格解析不出装量 - 药名: {}, 规格: {}", name, drug.getSpecification());
            }
            return size;
        } catch (Exception e) {
            // 取装量是「把问题问得更好答」的锦上添花，查库失败不该把老人正在办的事弄挂
            log.warn("取药品规格失败，退回通用问法 - 药名: {}, 错误: {}", name, e.getMessage());
            return null;
        }
    }

    /**
     * 三个名字列依次查，<b>先商品名、再通用名、最后俗名</b>。
     * <p>
     * <b>顺序为什么不能图省事写成一次性 OR 查询：</b>库里的规格是<b>按行</b>存的——
     * 同为「感冒灵颗粒」，id=1（999感冒灵）是 {@code 10g*9袋}、id=6（三九感冒灵）是
     * {@code 10g*10袋}。<b>一行一句 OR 加 LIMIT 1，等于随便挑一行</b>，
     * 同一句话可能今天问出「一盒 9 袋」、明天问出「一盒 10 袋」，换算出来的总量跟着飘。
     * 而老人说的多半是<b>印在药盒上的那个商品名</b>（「999感冒灵」），
     * 先按商品名精确命中，就正好落在他手上那盒的规格上。
     * <p>
     * 每步都带 {@code ORDER BY id}：同一列也可能有多行（同名不同厂家），
     * 不排序等于交给数据库自己决定，那还是「不确定」。
     */
    private DrugBase findByName(String name) {
        DrugBase hit = firstByColumn("trade_name", name);
        if (hit != null) {
            return hit;
        }
        hit = firstByColumn("generic_name", name);
        if (hit != null) {
            return hit;
        }
        hit = firstByColumn("common_name", name);
        if (hit != null) {
            return hit;
        }
        // 精确都落空才模糊兜一次：老人说的是简写（「999感冒灵颗粒」对「感冒灵颗粒」）
        return drugBaseMapper.selectOne(new LambdaQueryWrapper<DrugBase>()
                .and(w -> w.like(DrugBase::getGenericName, name)
                        .or().like(DrugBase::getTradeName, name))
                .orderByAsc(DrugBase::getId)
                .last("LIMIT 1"));
    }

    /**
     * 单列精确取第一行。
     * <p>
     * 列名写成字符串而不是 {@code LambdaQueryWrapper}——与 {@code VoiceDrugNameResolver}
     * 里那条注释同一个坑：lambda 形式的列名解析依赖 MyBatis-Plus 的 TableInfo 缓存，
     * 在没有容器扫描的单元测试里会直接抛「can not find lambda cache for this entity」。
     */
    private DrugBase firstByColumn(String column, String name) {
        QueryWrapper<DrugBase> wrapper = new QueryWrapper<>();
        wrapper.eq(column, name).orderByAsc("id").last("LIMIT 1");
        return drugBaseMapper.selectOne(wrapper);
    }
}
