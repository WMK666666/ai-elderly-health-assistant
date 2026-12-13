package com.example.backend.service;

import com.example.backend.common.util.UserDiseaseFlags;
import com.example.backend.common.util.VitalAgeBand;
import com.example.backend.common.util.VitalThresholds;
import com.example.backend.mapper.UserMapper;
import com.example.backend.model.dto.VitalAnalysis;
import com.example.backend.model.dto.VitalRecordOutcome;
import com.example.backend.model.dto.VitalRecordRequest;
import com.example.backend.model.entity.SysUser;
import com.example.backend.model.entity.VitalRecord;
import com.example.backend.model.entity.VitalRecord.Level;
import com.example.backend.model.entity.VitalRecord.MeasureTiming;
import com.example.backend.model.entity.VitalRecord.SignType;
import com.example.backend.model.entity.VitalRecord.Source;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static com.example.backend.config.BusinessTimeZoneConfig.BUSINESS_ZONE;

/**
 * <b>录入一次体征的唯一入口</b> —— 页面按钮与语音两条路都走这里。
 *
 * <p>它负责把这四件事<b>只做一遍</b>：数字齐不齐 → 按年龄档与糖尿病目标判定 →
 * 覆盖写入（同一天一类型一行）→ 判断要不要通知家属。
 *
 * <p>⚠️ <b>为什么必须有这么一层</b>：项目里"同一条说法两处各判"踩过好几次坑
 * （{@code data.spot} 的前后端两份真源、糖尿病判据的两处 {@code contains}）。
 * 这里更严重 —— 页面按一套标准判"偏高"、语音按另一套判"正常"的话，
 * 老人先听语音说没事、再看见页面写偏高，<b>他不知道该信哪个，而两边看起来都没坏</b>。
 *
 * <p>⚠️ <b>数字不全时反问，绝不替他补</b>：血压少了低压、血糖没说时机，
 * 都是"这次测量不完整"。补一个上去，他自己、以及之后看记录的医生，都会拿到一份假数据，
 * 且<b>两人都看不出来</b>。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VitalRecordingService {

    private final VitalRecordService vitalRecordService;
    private final VitalAnalysisService vitalAnalysisService;
    private final VitalAlertNotifier vitalAlertNotifier;
    private final UserAgeResolver userAgeResolver;
    private final UserMapper userMapper;

    /**
     * 录一次，返回"录进去了没有 + 该说什么"。
     *
     * <p>{@code success=false} 只有一种原因：数字不全 —— 这时 {@code needInfoField}
     * 指出缺的是哪一项，调用方据此反问他。
     */
    public VitalRecordOutcome record(Long userId, VitalRecordRequest request) {
        if (userId == null || request == null) {
            return refuse("signType", "我没听清您测的是多少，您再说一次？");
        }

        SignType signType = SignType.fromCode(request.getSignType());
        if (signType == null) {
            // 老人说「一百五」这种，听不出是血压还是血糖 —— 必须问，不能替他选。
            // 选错的后果：血糖 6.8 被当成高压记下来，他量了三次都"正常得很"。
            return refuse("signType", "您测的是血压还是血糖呀？");
        }

        SysUser user = userMapper.selectById(userId);
        Integer age = userAgeResolver.currentAge(user);
        VitalAgeBand band = VitalAgeBand.of(age);
        boolean diabetic = UserDiseaseFlags.hasDiabetes(user);

        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);

        VitalRecord record = new VitalRecord();
        record.setUserId(userId);
        record.setSignType(signType.getCode());
        record.setRecordDate(today);
        record.setMeasuredAt(now);
        record.setLevelAgeBand(band.getCode());
        record.setLevelDiabetic(diabetic ? 1 : 0);
        record.setSource(Source.fromCode(request.getSource()) == null
                ? Source.MANUAL.getCode() : request.getSource());

        // 血糖没说时机时要追问他一句。⚠️ 这个"他这次没说"是<b>请求本身的事实</b>，
        // 不能靠 analysis 里回读出来的 label —— 那是分析服务的产物，改它就会静默改掉这里的行为
        // （回话里少一句追问，而功能看起来正常）。
        boolean askTiming = false;
        String reading;
        if (signType == SignType.BLOOD_PRESSURE) {
            if (request.getSystolic() == null) {
                return refuse("systolic", "高压是多少？");
            }
            if (request.getDiastolic() == null) {
                return refuse("diastolic", "低压是多少？");
            }
            record.setSystolic(request.getSystolic());
            record.setDiastolic(request.getDiastolic());
            record.setPulse(request.getPulse());
            record.setLevel(VitalThresholds
                    .assessBloodPressure(request.getSystolic(), request.getDiastolic(), band).getCode());
            reading = "高压" + request.getSystolic() + "、低压" + request.getDiastolic();
            if (request.getPulse() != null) {
                reading = reading + "、脉搏" + request.getPulse();
            }
        } else {
            if (request.getGlucose() == null) {
                return refuse("glucose", "血糖是多少？");
            }
            MeasureTiming timing = MeasureTiming.fromCode(request.getTiming());
            record.setGlucose(request.getGlucose());
            // 没说时机就按"随机"记着（判定走非空腹的宽松线），并在回话里追问他一句
            record.setMeasureTiming((timing == null ? MeasureTiming.RANDOM : timing).getCode());
            record.setLevel(VitalThresholds
                    .assessBloodSugar(request.getGlucose(), timing, band, diabetic).getCode());
            reading = "血糖" + request.getGlucose().stripTrailingZeros().toPlainString();
            askTiming = timing == null;
            if (timing != null) {
                reading = reading + "（" + timing.getDescription() + "）";
            }
        }

        // ⚠️ 必须在覆盖写入之前取 —— 覆盖之后这里的"第一次的数值"就不存在了，
        //    而通知家属的文案要说清"前一次是多少"。
        VitalRecord before = vitalRecordService.findToday(userId, signType.getCode());
        VitalRecord saved = vitalRecordService.saveOrUpdateToday(record);

        VitalAnalysis analysis = vitalAnalysisService.analyze(userId, signType.getCode());

        boolean notified = false;
        try {
            notified = vitalAlertNotifier.notifyGuardianIfNeeded(userId, before, saved, analysis);
        } catch (Exception e) {
            // 通知家属是"额外动作"，失败不能把"已经记下了"这件事盖掉 ——
            // 老人听到"没记上"会再测一遍，反而多出一条覆盖记录。
            log.error("体征异常·通知家属链路异常 - userId: {}, type: {}", userId, signType.getCode(), e);
        }

        String message = buildReply(reading, analysis, askTiming);

        return VitalRecordOutcome.builder()
                .success(true)
                .message(message)
                .recordId(saved.getId())
                .signType(signType.getCode())
                .signTypeLabel(signType.getDescription())
                .level(saved.getLevel())
                .levelLabel(Level.fromCode(saved.getLevel()) == null ? "" : Level.fromCode(saved.getLevel()).getDescription())
                .ageBand(band.getCode())
                .ageBandLabel(band.getDescription())
                .diabetic(diabetic)
                .reading(reading)
                .summary(analysis == null ? null : analysis.getSummary())
                .advice(analysis == null ? null : analysis.getAdvice())
                .spokenText(analysis == null ? null : analysis.getSpokenText())
                .guardianNotified(notified)
                .secondTimeToday(before != null)
                .build();
    }

    /**
     * 组织给老人念的话：<b>复述数字 → 结论 + 建议</b>。
     *
     * <p>⚠️ 异常时<b>不重复念结论</b>：{@link VitalAnalysisService#abnormalAdvice} 的话术
     * 自带"这血压有点高"开头，前面再垫一句 summary 就变成"偏高。这血压有点高，…"。
     */
    private String buildReply(String reading, VitalAnalysis analysis, boolean askTiming) {
        StringBuilder sb = new StringBuilder();
        sb.append("记好了，").append(reading).append("。");
        if (analysis == null) {
            return sb.toString();
        }
        boolean abnormal = !Level.NORMAL.getCode().equals(analysis.getLevel());
        if (abnormal) {
            sb.append(analysis.getAdvice());
        } else {
            sb.append(analysis.getSummary()).append("。").append(analysis.getAdvice());
        }
        // 血糖没说时机时追一句 —— 空腹和饭后用的判定线完全不同，他补一句就能重判
        if (askTiming) {
            sb.append("您这次是饭前还是饭后量的？跟我说一声，我记准一点。");
        }
        return sb.toString();
    }

    private static VitalRecordOutcome refuse(String field, String message) {
        return VitalRecordOutcome.builder()
                .success(false)
                .needInfoField(field)
                .message(message)
                .build();
    }
}
