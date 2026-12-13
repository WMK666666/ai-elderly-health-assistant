package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

/**
 * 「这药以后不吃了」那件半成品的槽位草稿。
 *
 * <p>与 {@link FinishMedicineBoxSlotDraft}、{@link DiscardExpiredMedicineSlotDraft} 共用
 * {@link NamedBoxSlotDraft} 的实现，只有文案不同 —— 它们缺的字段都是同一个（药名）。
 *
 * <p>问法用「哪一种药」而不是「哪一盒」：老人说「以后不吃了」时心里想的是<b>这个药</b>
 * （医生换药了、吃着不舒服），不是柜子里具体哪一盒。顺着他的说法问，
 * 他答得上；问「哪一盒」会让他去纠结「是六月买的那盒还是上个月那盒」，
 * 而那两盒本来就是同一种药，这个区别对他毫无意义。
 */
@Component
public class StopMedicineSlotDraft extends NamedBoxSlotDraft {

    public StopMedicineSlotDraft() {
        super(MedicineBoxDraft.STOP_TOOL_NAME,
                MedicineBoxDraft.stopQuestion(),
                "是哪一种药以后不吃了，我没听清，药箱先不动，您照着药盒再说一遍");
    }
}
