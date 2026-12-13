package com.example.backend.service;

import com.example.backend.common.util.ChineseNewYear;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.entity.SysUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;

import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * <b>年龄的唯一出口</b> —— 凡是"要拿年龄来判断、或要回答年龄"的地方都走这里。
 *
 * <p><b>为什么必须有这么一个类（2026-09-27 少爷拍板「过年自动加一岁」）</b>：
 * {@code sys_user.age} 存的是<b>老人注册时填的那个数字</b>，它是<b>死值</b> ——
 * 2026 年填 79，到 2027 年库里还是 79。而本项目的健康判定<b>按年龄分档</b>
 * （见 {@code VitalThresholds}），跨了档（65 / 80 岁）就会一直用旧标准。
 *
 * <p>解决办法是"注册还是填年龄，之后每年春节自动长一岁"（老人记不清生日，这是本项目的真实用户特征）。
 * 推算算法在 {@link ChineseNewYear#currentAge}。
 *
 * <p>⚠️ <b>不要在业务代码里直接读 {@code user.getAge()}</b>。历史上项目吃过"两份真源"的亏
 * （AI 带路的 {@code data.spot}：前后端各算一份，改一处漏一处，结果"后端算了却在这一层丢掉"，
 * 不亮也不报错）。年龄也一样 —— 若是健康记录按推算年龄判、个人信息页按原值显示，
 * 就会出现"页面写 79 岁、系统按 80 岁判"，而老人<b>看不出来、也问不明白</b>。
 *
 * <p><b>唯一的例外</b>：个人信息页的输入框回显。那是在回显"他自己填的东西"，
 * 语义是"编辑原值"，不是"判断事实"，所以仍用 {@code getAge()}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserAgeResolver {

    private final UserMapper userMapper;

    /** 北京时间下的"今天" */
    private static LocalDate today() {
        return LocalDate.now(BUSINESS_ZONE);
    }

    /**
     * 推算某人的当前年龄。
     *
     * @return 年龄；<b>没填年龄时返回 {@code null}</b>（判定侧按最敏感档兜底，回答侧不要编年龄）
     */
    public Integer currentAge(Long userId) {
        if (userId == null) {
            return null;
        }
        return currentAge(userMapper.selectById(userId));
    }

    /** 已经有 {@link SysUser} 对象时用这个重载，免得再查一次库 */
    public Integer currentAge(SysUser user) {
        if (user == null) {
            return null;
        }
        Integer age = ChineseNewYear.currentAge(user.getAge(), user.getAgeSetAt(), today());
        if (log.isDebugEnabled()) {
            log.debug("推算年龄 - userId: {}, 申报年龄: {}, 申报日: {}, 推算结果: {}",
                    user.getUserId(), user.getAge(), user.getAgeSetAt(), age);
        }
        return age;
    }
}
