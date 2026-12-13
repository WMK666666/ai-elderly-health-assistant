package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

/**
 * 「过期的药我扔了」那件半成品的槽位草稿。
 *
 * <p>与 {@link FinishMedicineBoxSlotDraft}、{@link StopMedicineSlotDraft} 共用
 * {@link NamedBoxSlotDraft} 的实现，只有文案不同 —— 它们缺的字段都是同一个（药名）。
 *
 * <p><b>问法必须顺着老人的话</b>：他刚说的是「扔了」，
 * 回一句「您是说哪一盒吃完了」会让他以为上一句没被听懂，还容易把「扔了」改口成「吃完了」。
 */
@Component
public class DiscardExpiredMedicineSlotDraft extends NamedBoxSlotDraft {

    public DiscardExpiredMedicineSlotDraft() {
        super(MedicineBoxDraft.DISCARD_EXPIRED_TOOL_NAME,
                MedicineBoxDraft.discardExpiredQuestion(),
                // 药箱没被动过要说清：老人以为扔掉了、系统里却还挂着，也是坏结果
                "是哪一盒过期的药扔了我没听清，药箱先不动，您照着药盒再说一遍");
    }
}
