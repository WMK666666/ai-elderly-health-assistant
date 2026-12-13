package com.example.backend.service.monitor;

/**
 * 当前请求的「这次是谁、从哪个入口发起」上下文，供用量采集使用。
 * <p>
 * 为什么要它：HTTP 拦截器只看得见「某次模型调用花了 1204 token」，
 * 看不见「这是老人按麦克风说的，还是家属在网页上打字问的」。
 * 没有入口，监控页只能告诉你总量，答不了"语音贵还是文字贵"。
 * <p>
 * <b>为什么用 ThreadLocal 而不是方法参数一路传：</b> 模型调用分布在五六个类里
 * （语音指令、药名纠错、冲突检测、药盒 OCR、RAG 问答…），
 * 给每个方法加一个参数会污染所有签名；而这是纯旁路信息，传丢了也不该影响主流程。
 * <p>
 * ⚠️ <b>ThreadLocal 过不了线程池。</b> 异步链路（如 SSE 问答丢给 executor 执行）必须
 * 在新线程里重新 {@link #begin}，否则会串到上一个任务的身份上 ——
 * 这是这类采集最常见的错账来源。
 */
public final class AiUsageContext {

    private static final ThreadLocal<State> HOLDER = new ThreadLocal<>();

    private AiUsageContext() {
    }

    public static void begin(String entry, Long userId) {
        HOLDER.set(new State(entry, userId));
    }

    public static void clear() {
        HOLDER.remove();
    }

    public static String entry() {
        State state = HOLDER.get();
        return state == null ? "other" : state.entry;
    }

    public static Long userId() {
        State state = HOLDER.get();
        return state == null ? null : state.userId;
    }

    /** 本请求内已经发生过几次真实的模型调用（规则层直接答的保持 0）。 */
    public static int modelCalls() {
        State state = HOLDER.get();
        return state == null ? 0 : state.modelCalls;
    }

    /** 每真正发出一次模型调用就 +1，用于判断「这次请求到底有没有花钱」。 */
    public static void countModelCall() {
        State state = HOLDER.get();
        if (state != null) {
            state.modelCalls++;
        }
    }

    private static final class State {
        private final String entry;
        private final Long userId;
        private int modelCalls;

        private State(String entry, Long userId) {
            this.entry = entry == null || entry.isEmpty() ? "other" : entry;
            this.userId = userId;
        }
    }
}
