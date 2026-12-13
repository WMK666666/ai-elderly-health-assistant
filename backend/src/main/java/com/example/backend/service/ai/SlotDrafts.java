package com.example.backend.service.ai;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按工具名找「这件写操作缺什么」的槽位草稿。
 *
 * <p><b>为什么要有这一层：</b>{@link VoiceCommandService} 的追问流程只有一套，而需要追问的
 * 工具不止一个（加药箱缺药名/总量，建提醒缺疗程天数）。让它按工具名取草稿，
 * 而不是在服务里写 {@code if (加药箱) ... else if (建提醒) ...}——
 * 后者每加一件要追问的事就多一个分支，而分支之间的行为会慢慢长歪
 * （「这个工具问三轮、那个问两轮」这种差异没人能解释为什么）。
 *
 * <p>用 Spring 收集 {@link SlotDraft} 的实现而不是手写注册表：
 * 新增一件要追问的写操作 = 加一个 {@code @Component}，不必回头改这里。
 */
@Component
public class SlotDrafts {

    private final Map<String, SlotDraft> byTool;

    public SlotDrafts(List<SlotDraft> drafts) {
        Map<String, SlotDraft> map = new LinkedHashMap<>();
        // 同一工具登记两个草稿是有 bug 的写法：保留先来的并让启动日志可见，
        // 而不是让「哪个生效」取决于 bean 扫描顺序
        for (SlotDraft draft : drafts) {
            SlotDraft previous = map.putIfAbsent(draft.toolName(), draft);
            if (previous != null) {
                throw new IllegalStateException("同一个工具配了两份槽位草稿: " + draft.toolName());
            }
        }
        this.byTool = Map.copyOf(map);
    }

    /**
     * 这件写操作要不要先补槽位。
     *
     * @return 需要的话返回它的草稿；该工具不需要追问（或没登记）时返回 {@code null}
     */
    public SlotDraft forTool(String toolName) {
        return toolName == null ? null : byTool.get(toolName);
    }

    /** 登记在册的工具名，仅用于排查「为什么这个工具没追问」 */
    public java.util.Set<String> toolNames() {
        return byTool.keySet();
    }
}
