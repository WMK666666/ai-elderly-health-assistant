package com.example.backend.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.backend.mapper.VitalRecordMapper;
import com.example.backend.model.entity.VitalRecord;
import com.example.backend.service.VitalRecordService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * 体征记录读写实现。
 *
 * <p>⚠️ <b>全部日期判断走 {@link #today()}（北京时间）</b>，不用 SQL 的 {@code CURDATE()}／{@code NOW()} ——
 * MySQL 会话时区是 UTC，用 SQL 取"今天"在北京时间 00:00–08:00 之间会少一天，
 * 于是"今天已经记过"判不出来，覆盖修改变成同一天两行（同 {@code BusinessTimeZoneConfig} 的判据）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VitalRecordServiceImpl implements VitalRecordService {

    private final VitalRecordMapper vitalRecordMapper;

    /** 北京时间下的"今天" —— 本类全部日期判断的唯一来源 */
    private static LocalDate today() {
        return LocalDate.now(BUSINESS_ZONE);
    }

    @Override
    public VitalRecord findToday(Long userId, String signType) {
        return findByDate(userId, signType, today());
    }

    @Override
    public VitalRecord findByDate(Long userId, String signType, LocalDate date) {
        // 用 selectList 取首条而不是 selectOne：库里的唯一键保证了只有一行，
        // 但万一有历史脏数据（同一天两行），selectOne 会直接抛异常、把整条链路打断；
        // 取首条则最多是"读到旧的那行"，比崩掉好。
        List<VitalRecord> list = vitalRecordMapper.selectList(new LambdaQueryWrapper<VitalRecord>()
                .eq(VitalRecord::getUserId, userId)
                .eq(VitalRecord::getSignType, signType)
                .eq(VitalRecord::getRecordDate, date)
                .orderByDesc(VitalRecord::getMeasuredAt));
        return list.isEmpty() ? null : list.get(0);
    }

    @Override
    public VitalRecord findLatest(Long userId, String signType) {
        List<VitalRecord> list = vitalRecordMapper.selectList(new LambdaQueryWrapper<VitalRecord>()
                .eq(VitalRecord::getUserId, userId)
                .eq(VitalRecord::getSignType, signType)
                .orderByDesc(VitalRecord::getMeasuredAt)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    @Override
    public VitalRecord saveOrUpdateToday(VitalRecord record) {
        VitalRecord existing = findToday(record.getUserId(), record.getSignType());
        if (existing == null) {
            record.setGuardianNotified(0);
            vitalRecordMapper.insert(record);
            log.info("体征记录·新建 - userId: {}, type: {}, level: {}, band: {}, diabetic: {}",
                    record.getUserId(), record.getSignType(), record.getLevel(),
                    record.getLevelAgeBand(), record.getLevelDiabetic());
            return record;
        }

        // 覆盖写入：显式 set 每一列业务列。
        // ⚠️ 刻意不用 updateById —— 它的"非 null 才更新"策略会让"第二次没报的列"留着旧值
        //    （第一次填了脉搏、第二次没填，脉搏会一直留着），而本行的语义是
        //    "现在代表最新那次测量"，不是"把两次合并"。
        // ⚠️ guardian_notified 不在 set 列表里：它必须保持原值，否则同一天会重复通知家属。
        LambdaUpdateWrapper<VitalRecord> update = new LambdaUpdateWrapper<VitalRecord>()
                .eq(VitalRecord::getId, existing.getId())
                .set(VitalRecord::getSystolic, record.getSystolic())
                .set(VitalRecord::getDiastolic, record.getDiastolic())
                .set(VitalRecord::getPulse, record.getPulse())
                .set(VitalRecord::getGlucose, record.getGlucose())
                .set(VitalRecord::getMeasureTiming, record.getMeasureTiming())
                .set(VitalRecord::getLevel, record.getLevel())
                .set(VitalRecord::getLevelAgeBand, record.getLevelAgeBand())
                .set(VitalRecord::getLevelDiabetic, record.getLevelDiabetic())
                .set(VitalRecord::getMeasuredAt, record.getMeasuredAt())
                .set(VitalRecord::getSource, record.getSource());

        // 传一个空实体是为了让 MyMetaObjectHandler.updateFill 填上 updated_at（北京时间）；
        // 它所有字段都是 null，不会额外 SET 任何列。
        int rows = vitalRecordMapper.update(new VitalRecord(), update);
        if (rows <= 0) {
            // 唯一键在、却没改到行：说明这一行刚被删或主键变了。
            // 只记 warn 不抛异常 —— 老人的语音已经说完，这时候报错对他没有任何帮助。
            log.warn("体征记录·覆盖写入改到 0 行 - userId: {}, type: {}, recordId: {}",
                    record.getUserId(), record.getSignType(), existing.getId());
        } else {
            log.info("体征记录·覆盖更新 - userId: {}, type: {}, recordId: {}, level: {}",
                    record.getUserId(), record.getSignType(), existing.getId(), record.getLevel());
        }

        record.setId(existing.getId());
        record.setGuardianNotified(existing.getGuardianNotified());
        return record;
    }

    @Override
    public boolean markGuardianNotified(Long recordId) {
        if (recordId == null) {
            return false;
        }
        LambdaUpdateWrapper<VitalRecord> update = new LambdaUpdateWrapper<VitalRecord>()
                .eq(VitalRecord::getId, recordId)
                .set(VitalRecord::getGuardianNotified, 1);
        return vitalRecordMapper.update(new VitalRecord(), update) > 0;
    }

    @Override
    public List<VitalRecord> listRecent(Long userId, int days) {
        LocalDate to = today();
        LocalDate from = to.minusDays(Math.max(days, 1) - 1L);
        return vitalRecordMapper.selectList(new LambdaQueryWrapper<VitalRecord>()
                .eq(VitalRecord::getUserId, userId)
                .ge(VitalRecord::getRecordDate, from)
                .le(VitalRecord::getRecordDate, to)
                .orderByDesc(VitalRecord::getMeasuredAt));
    }

    @Override
    public List<VitalRecord> listByTypeAndRange(Long userId, String signType, LocalDate from, LocalDate to) {
        return vitalRecordMapper.selectList(new LambdaQueryWrapper<VitalRecord>()
                .eq(VitalRecord::getUserId, userId)
                .eq(VitalRecord::getSignType, signType)
                .ge(VitalRecord::getRecordDate, from)
                .le(VitalRecord::getRecordDate, to)
                .orderByAsc(VitalRecord::getMeasuredAt));
    }
}
