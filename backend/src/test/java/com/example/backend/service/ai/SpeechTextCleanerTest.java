package com.example.backend.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 念出去之前的表情清洗（2026-09-26 加）。
 * <p>
 * 起因是少爷实测的那句：标题「💊血压平稳了」被朗读念成了「药丸血压平稳了」。
 * 课文是要<b>念</b>给不认字的老人听的，一个表情就是一句怪词。
 */
class SpeechTextCleanerTest {

    @Test
    void 标题里的药丸表情被剥掉() {
        assertEquals("血压平稳了，这几件事要坚持", SpeechTextCleaner.stripEmoji("💊血压平稳了，这几件事要坚持"));
    }

    @Test
    void 正文里的多个表情一并剥掉() {
        assertEquals("【小知识】每天喝够水。\n【温馨提醒】别等口渴了再喝。",
                SpeechTextCleaner.stripEmoji("🥤【小知识】每天喝够水。\n⚠️【温馨提醒】别等口渴了再喝。"));
    }

    @Test
    void 心形这类双码点表情也不留尾巴() {
        // ❤️ = U+2764 + U+FE0F，只剥前半截会剩下一个看不见的变体选择符
        String cleaned = SpeechTextCleaner.stripEmoji("❤️ 护心养心，从日常做起");
        assertEquals("护心养心，从日常做起", cleaned);
        assertEquals(-1, cleaned.indexOf('️'), "变体选择符必须一起剥掉，不能剩");
    }

    @Test
    void 剥完留下的多余空格收干净() {
        assertEquals("今天的课", SpeechTextCleaner.stripEmoji("  💊  今天的课  "));
    }

    @Test
    void 没有表情时原样返回() {
        String plain = "【小知识】睡前少喝水，起夜少、睡得踏实。";
        assertEquals(plain, SpeechTextCleaner.stripEmoji(plain));
    }

    @Test
    void 空值返回空串而不是null() {
        assertEquals("", SpeechTextCleaner.stripEmoji(null));
        assertEquals("", SpeechTextCleaner.stripEmoji(""));
    }
}
