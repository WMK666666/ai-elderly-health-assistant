package com.example.backend.service.ai;

import java.util.regex.Pattern;

/**
 * 念出去之前，把<b>念不得的东西</b>剥掉（2026-09-26 加）。
 * <p>
 * 专指表情符号：朗读引擎碰到 💊 会老老实实念一句「药丸」，⚠️ 念成「警告」，
 * 老人听到的是一句莫名其妙的怪词，还以为课文说错了话。
 * 少爷实测的就是「💊血压平稳了」被念成「药丸血压平稳了」。
 * <p>
 * 前后端各有一份同样的规则（前端 {@code utils/lessonSpeech.js}），
 * 因为课文从生成（后端）到念出来（前端）中间隔着一次落库 ——
 * 只在一头剥，另一头照样会念出怪词。
 */
public final class SpeechTextCleaner {

    /**
     * 表情符号的码点范围。
     * <p>
     * 含 {@code U+FE0F}（变体选择符）：❤️ 就是 U+2764 + U+FE0F 两个码点拼出来的，
     * 只剥前半截会剩下一个看不见的尾巴。
     */
    private static final Pattern EMOJI = Pattern.compile(
            "[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{2705}\\x{274C}"
                    + "\\x{2190}-\\x{21FF}\\x{FE0F}]+");

    private SpeechTextCleaner() {
    }

    /**
     * 剥掉表情符号，顺手把剥完留下的连续空格和行首空格收一下。
     *
     * @param text 原文本，null 时返回空串（不返回 null：null 会被念成「null」）
     */
    public static String stripEmoji(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String stripped = EMOJI.matcher(text).replaceAll("");
        return stripped.replaceAll("[ \\t]{2,}", " ")
                .replaceAll("(?m)^[ \\t]+", "")
                .trim();
    }
}
