package com.example.backend.service.ai;

import java.util.List;
import java.util.Map;

/**
 * 一件「老人还没说全的写操作」：还差什么、怎么问、他的补答怎么并进去。
 *
 * <p><b>为什么要这一层接口：</b>这套追问机制原先长在「往药箱加药」这一件事上
 *（{@link MedicineBoxDraft} + {@link VoiceCommandService} 里的追问分支），
 * 而「医生开的药、每天晚饭后一袋、先吃一周」这件事同样会缺信息——
 * 缺的是<b>疗程有多长</b>，而它根本不该往药箱里问。
 * 如果不抽这一层，第二个需要追问的工具只能再抄一遍「问一句 → 存半成品 → 接住补答 → 转确认」
 * 的流程，抄出来的那份迟早和第一份长得不一样。
 *
 * <p><b>实现方只负责「这件工具缺什么」，不负责流程</b>：什么时候问、问几轮、
 * 半成品存在哪、老人答非所问怎么办，全部由 {@link VoiceCommandService} 统一决定。
 * 这样两个工具在语音链路里的行为天生一致，老人不会因为做的是不同的事而被问得松紧不同。
 *
 * <p>实现方必须是<b>无状态</b>的：同一次对话里可能先问药箱、再问提醒，
 * 状态要存在 {@link PendingActionStore} 里（它会过期），不能挂在草稿对象上。
 */
public interface SlotDraft {

    /** 服务哪个工具（与 {@code AiToolServiceImpl} 注册的工具名一致） */
    String toolName();

    /**
     * 老人这句话像不像在回答追问。
     * <p>
     * 判成「不像」的后果是半成品被丢掉、他按新指令走——这是刻意的：
     * <b>追问不能用来劫持老人真正的需求</b>。他说「我今天心情不好」时，
     * 系统不该把它当成「一共多少」的答案，更不该继续追着问。
     */
    boolean looksLikeAnswer(String text);

    /**
     * 把他这一句并进半成品。
     * <p>
     * <b>能抽到的就覆盖</b>（他在回答，再说一遍就是最新的意思），
     * 抽不到的原样留着（他这句话里没提到的字段不该被清掉）。
     */
    Map<String, Object> merge(Map<String, Object> arguments, String text);

    /**
     * 同上，但带上<b>「刚才问的是哪一项」</b>。
     * <p>
     * 为什么需要这个上下文：有一类补答<b>两个槽位都说得通</b>。系统问「一次吃多少」，
     * 老人答「两片」——它既像一次的量，也像一共买了多少。判据本身只在
     * {@link DrugBoxSlotParser} 里有一份，但"该归到哪一项"必须由调用方告诉他：
     * 追问流程明明知道刚问的是哪一项，而那是此刻最可靠的一条信息。
     * <p>
     * 默认实现退回 {@link #merge(Map, String)}（没有上下文的工具照旧全并）。
     * 只有"槽位之间存在两可说法"的工具才需要覆写它——目前是加药箱
     * （见 {@link MedicineBoxDraft#merge}）。
     */
    default Map<String, Object> merge(Map<String, Object> arguments, String text, String askedSlot) {
        return merge(arguments, text);
    }

    /**
     * 这一句是不是在回答<b>刚才问的那一项</b>。
     * <p>
     * <b>为什么要单列（2026-09-21 端到端实测挖出）</b>：老人正在补答时，规则层可能同时对这句话
     * 命中一条指令（他答药名「阿司匹林肠溶片」，而规则层把光秃秃的药名认成「我吃了」）——
     * 于是这句补答被当成一件新事情，正在进行的追问被丢掉，他再答一遍还是丢。
     * 判据因此收窄：<b>只有这句话落在刚问的那一项上，才让补答优先</b>；
     * 落在别处（他答非所问地说了件新事）仍按规则层那条新指令走。
     * <p>
     * 默认实现用 {@link #looksLikeAnswer(String)}：单槽位的工具（比如只差药名的
     * "这盒吃完了"）没有"归错位"的可能，两者本来是一回事。
     */
    default boolean answersSlot(String slot, String text) {
        return looksLikeAnswer(text);
    }

    /** 还差哪些（含「想知道但不问也行」的），按该问的先后顺序 */
    List<String> missing(Map<String, Object> arguments);

    /**
     * 他这一句落在刚问的那一项上，却<b>没带来任何新东西</b>——把说过的又说了一遍。
     * <p>
     * <b>为什么要单列（2026-09-24，#49 单药疗程）：</b>有一类槽位的答案是一个<b>集合里的几项</b>，
     * 要凑够个数才停。这种槽位有个别的槽位没有的毛病：老人很容易把<b>刚点名过的又点一次</b>
     * （系统问「还差两顿，中午、晚上、睡前？」，他答「早上」——就为了把刚才那顿讲清楚）。
     * 默认那套判据在这里会走岔：
     * <ul>
     *   <li>按「缺什么问什么」走，他这句会被算成"这一项已经答过"，剩下的两顿再也问不出来；</li>
     *   <li>按「答非所问」走，整件半成品被丢掉，他前面答的全白说。</li>
     * </ul>
     * 所以这一类工具要能自己说「他这是重复」，让流程<b>提醒他一句、然后接着问剩下的</b>，
     * 而且<b>不占用追问轮次</b>（见 {@link #maxRounds()}）——他重复说一次不该拿额度抵账。
     * <p>
     * 默认返回 {@code false}：多数工具没有这回事，说第二遍通常是<b>改口</b>，
     * 而"改口以后说的算"是既有口径，不该被拦。
     *
     * @param before 他这一句之前已经记下的
     * @param after  并进他这一句之后的结果
     */
    default boolean repeatedAnswer(Map<String, Object> before, Map<String, Object> after, String askedSlot) {
        return false;
    }

    /**
     * 重复答时重念的那一句（默认与 {@link #questionFor} 一样）。
     * <p>
     * 与「我没听清，您再说一遍」是<b>两句不同的话</b>：那句说明系统没接收到，
     * 这句说明系统收到了、但他说的那一项刚才已经记下了。混成一句，
     * 老人会以为系统没听懂，于是把同一句再喊一遍（然后被当成"又重复"）。
     */
    default String repeatAnswerQuestion(String askedSlot, Map<String, Object> arguments, String text) {
        return questionFor(askedSlot, arguments);
    }

    /**
     * 下一句该问哪个槽位；没得可问了返回 {@code null}。
     * <p>
     * <b>判据是「缺、且没问过」，不是「缺」。</b>
     * 差别只在一种情形上，但那种情形很常见：老人答了<b>「不知道」</b>——
     * 这一项他还是空的，可他已经答过了。按「缺什么问什么」会再次问他同一句，
     * 而他仍然不知道，于是这一趟追问就钉死在这一句上（见
     * {@link PendingActionStore} 里 askedSlots 的说明）。
     * <p>
     * 返回 {@code null} = 缺的那几项都已经问过一遍了，该带着空字段往下走
     * （能办就办，办不成由 {@link #blocking(Map)} 决定）。追问是系统的责任，
     * 但问过一遍就够——再问下去是盘问，不是帮忙。
     *
     * @param askedSlots 这一趟已经问过的槽位（可为 null / 空）
     */
    default String nextSlot(Map<String, Object> arguments, List<String> askedSlots) {
        for (String slot : missing(arguments)) {
            if (askedSlots == null || !askedSlots.contains(slot)) {
                return slot;
            }
        }
        return null;
    }

    /**
     * 已经把某项「不问就办不成」的字段问过一遍了、它还是空的。
     * <p>
     * 命中它就该<b>立刻收手</b>，而不是接着把剩下几项问完再说办不成——
     * 老人答不出药名时，再问他四句「一次吃多少」「有效期到什么时候」，
     * 问完才告诉他「这药先不记了」，那四句是白问的，而且他会以为药已经记上了。
     * <p>
     * 判据是「blocking ∩ 问过的」非空：问过 = 他有机会答，仍空 = 他答不出。
     */
    default boolean blockedForever(Map<String, Object> arguments, List<String> askedSlots) {
        if (askedSlots == null || askedSlots.isEmpty()) {
            return false;
        }
        for (String slot : blocking(arguments)) {
            if (askedSlots.contains(slot)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 其中<b>缺了就办不成</b>的那几项。
     * <p>
     * 为什么要把「还差」和「缺了就办不成」分开：问满 {@link #maxRounds()} 轮之后，
     * 剩下的缺口若是「不问也行」的（比如「一共买了多少」），就该带着空字段把事办了——
     * 老人报不出数，不等于这盒药不该进药箱。只有当缺的是这一档时，才真的办不成、要说清没办。
     * <p>
     * 默认实现返回 {@link #missing(Map)}：多数工具没有「想要但不必须」这一档，保持原样。
     */
    default List<String> blocking(Map<String, Object> arguments) {
        return missing(arguments);
    }

    /**
     * 缺某个槽位时问老人什么。
     * <p>
     * 问法要用上已经知道的信息（「『阿司匹林』一共买了多少？」而不是「您买了多少？」）——
     * 老人听着就知道系统把上一句记住了，不必重复说。
     */
    String questionFor(String slot, Map<String, Object> arguments);

    /**
     * 最多问几轮。
     * <p>
     * 有上限是设计的一部分：问不动了就体面收场（见 {@link #giveUpMessage()}），
     * 一直问下去老人会烦，而硬凑一个值等于替他编数据。
     */
    default int maxRounds() {
        return 3;
    }

    /**
     * 问满 {@link #maxRounds()} 轮还没问全时，收场的那句话。
     * <p>
     * 要说清「这事没办成」，不能让老人以为已经在办了——他以为排上了却等不到响声，
     * 比明说没排上更糟。所以这句话里必须有明确否定，以及「想好了再说一遍」的出路。
     */
    default String giveUpMessage() {
        return "这事儿我一时没问全，咱们先不办了，您想好了再跟我说一遍";
    }
}
