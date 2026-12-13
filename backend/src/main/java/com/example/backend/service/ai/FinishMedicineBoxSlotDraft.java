package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

/**
 * 「这盒吃完了」那件半成品的槽位草稿。
 *
 * <p><b>与加药箱那一份（{@link MedicineBoxSlotDraft}）刻意不共用</b>：
 * 加药箱要问药名 + 一共多少，而这里只问药名。若为了省一个类让两边共用一份
 * {@code missing}，老人说「板蓝根吃完了」就会被追着问「您一共买了多少」——
 * 药都吃完了，问这个数既问不出也毫无用处，只会让他觉得这系统不着调。
 *
 * <p>与另外两件「先认出是哪一盒」的事（{@link DiscardExpiredMedicineSlotDraft} 扔过期药、
 * {@link StopMedicineSlotDraft} 以后不吃了）共用 {@link NamedBoxSlotDraft} 的实现，
 * 只有文案不同 —— 它们缺的字段本来就是同一个（药名）。
 */
@Component
public class FinishMedicineBoxSlotDraft extends NamedBoxSlotDraft {

    public FinishMedicineBoxSlotDraft() {
        super(MedicineBoxDraft.FINISH_TOOL_NAME,
                MedicineBoxDraft.finishQuestion(),
                // 必须有明确否定：老人得知道药箱没被动过，那盒药还在列表里
                "哪一盒吃完了我没听清，药箱先不动，您照着药盒再说一遍");
    }
}
