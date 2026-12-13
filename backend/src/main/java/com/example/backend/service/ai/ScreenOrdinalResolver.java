package com.example.backend.service.ai;

import com.example.backend.common.util.ChineseNumberParser;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 老人用<b>序号</b>指代屏幕上某一行的说法：「第一个」「第2项」「药3」「最后一个」。
 *
 * <p><b>为什么需要它</b>：到点窗里可能同时摆着四五件事，老人根本报不出药名
 * （他不认字，也记不住「阿司匹林肠溶片」这六个字），但屏幕上每一行都编了号，
 * 他照着念「第一个我扔了」是最自然的说法。而这句话转成文字以后<b>一个药名都没有</b>，
 * 后端只能靠前端告诉它「现在屏幕上第 1 行是哪一盒」。
 *
 * <p><b>为什么做成确定规则、不交给模型猜</b>：与 {@link ScreenContext} 里
 *「这个」的处理同一条理由 —— 序号到行是一一对应的，这件事没有任何需要"理解"的地方。
 * 交给模型猜，同一个「第一个」今天是这一行、明天可能被理解成别的意思；
 * 而它背后连着的是「把哪一盒药撤出药箱」，猜错一次老人就断药。
 *
 * <p><b>「最后」也要认</b>：老人说「最后那个不要了」很常见，
 * 而「最后」意味着"要几行才知道是第几个"，只有拿到清单位置才算得出来。
 */
public final class ScreenOrdinalResolver {

    /**
     * 「第一个」「第 2 项」「第三盒」「第4行」。
     * <p>
     * <b>量词必须有</b>：「第二天」「第二次」这种说的是日期和次数，
     * 不是"屏幕上第 2 行"。放开量词就会把「第二天早上提醒我吃药」听成指代，
     * 而它后面连着的是要动谁家药箱。
     */
    private static final Pattern ORDINAL =
            Pattern.compile("第\\s*([0-9]+|[零〇一二两三四五六七八九十]+)\\s*(?:个|项|种|盒|条|行|样)");

    /**
     * 窗里那种「药1」「药二」的叫法（老人口语里把编号挂在「药」后面）。
     * <p>
     * 后面挡一手「天/次/片/顿…」这类量词：「药三天就吃完了」说的是疗程，
     * 不是在指第 3 行 —— 把它们混起来会把一句"还剩几天"的话听成"第 3 行"。
     */
    private static final Pattern DRUG_NUMBERED =
            Pattern.compile("药\\s*([0-9]+|[一二两三四五六七八九十]+)(?![天次片顿粒包袋月年周点分])");

    /**
     * 「最后一个」「最后那个」「底下那个」。
     * <p>
     * <b>必须跟一个"行"的量词</b>（个/项/种/盒/条/行/样）才当指代，
     * 且量词前最多隔两个字（容下「最后<b>那个</b>」里的「那」）。
     * <p>
     * 为什么不写成"禁止后面跟天/片/顿"：那样「最后<b>一</b>片」会因为中间多了个「一」而漏掉
     * （正则回溯会让否定环视落空），而「最后一片吃完就买」正是最常见的说法之一。
     * 反过来按量词白名单判，两件事就分得很干净：
     * <b>屏幕上的行叫「第一个」「最后那项」；吃药本身叫「最后一片」「最后一顿」</b>。
     */
    private static final Pattern LAST = Pattern.compile(
            "(最后|最下面|底下|末尾)[^个项种盒条行样]{0,2}(?:个|项|种|盒|条|行|样)");

    private ScreenOrdinalResolver() {
    }

    /**
     * 从一句话里取序号（从 1 开始）。
     *
     * <p><b>两处指代同时出现时不猜</b>：「第一个我扔了，最后那个也扔了」——
     * 他指的是两盒药，而一次只能办一盒。挑一个就是替他决定扔哪盒，
     * 交回去问一句「您说的是哪一盒」，他自己会挑一个说。
     *
     * @param size 屏幕上总共有几行；{@code size <= 0}（没有窗）时「最后」算不出来，
     *             编号仍能解析出来，但调用方拿不到行也就用不上
     * @return 取不到、超出范围、或指代有歧义时返回空
     */
    public static Optional<Integer> resolve(String utterance, int size) {
        if (utterance == null || utterance.isBlank()) {
            return Optional.empty();
        }

        Optional<Integer> byLast = lastRow(utterance, size);
        Optional<Integer> byNumber = numberedRow(utterance, size);

        if (byLast.isPresent() && byNumber.isPresent()) {
            return Optional.empty();
        }
        return byLast.isPresent() ? byLast : byNumber;
    }

    /** 「最后一个」「最下面那项」—— 要有清单才知道是第几个 */
    private static Optional<Integer> lastRow(String utterance, int size) {
        if (size <= 0 || !LAST.matcher(utterance).find()) {
            return Optional.empty();
        }
        return Optional.of(size);
    }

    /** 「第一个」「药3」—— 他直接报出来的号 */
    private static Optional<Integer> numberedRow(String utterance, int size) {
        Matcher numbered = DRUG_NUMBERED.matcher(utterance);
        if (numbered.find()) {
            return inRange(ChineseNumberParser.parse(numbered.group(1)), size);
        }

        Matcher ordinal = ORDINAL.matcher(utterance);
        if (ordinal.find()) {
            return inRange(ChineseNumberParser.parse(ordinal.group(1)), size);
        }

        return Optional.empty();
    }

    /**
     * 越界一律当没说过。
     * <p>
     * 屏幕上只有 3 行时，「第四个」多半是他数错了 —— 这时候<b>不能</b>自作主张取最后一行：
     * 他嘴里的第 4 个和他心里的第 4 个不是同一件事，而这一句后面连着的是撤药箱。
     */
    private static Optional<Integer> inRange(Integer index, int size) {
        if (index == null || index < 1) {
            return Optional.empty();
        }
        if (size > 0 && index > size) {
            return Optional.empty();
        }
        return Optional.of(index);
    }
}
