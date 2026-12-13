import { matchConfirmAnswer } from './confirmAnswer';

/**
 * 这几条断言守的是同一件事：**老人说「同意」时，系统必须认得出来**。
 *
 * 背景（2026-09-22 少爷实测）：老人对着「您是让我……吗？」亲口说了「没错」，
 * 词表里没有这两个字 ⇒ 判成"不是答复" ⇒ 这一句被当成新指令发给后端，
 * 后端按"他改口了"把挂起的待确认件作废 ⇒ 他再点「好」时被告知"没有等您确认的事了"。
 * 他什么都没做错，却只能把整句重说一遍。
 */

describe('matchConfirmAnswer —— 老人对二次确认的口语答复', () => {
  test('少爷实测的那句「没错」必须算同意', () => {
    expect(matchConfirmAnswer('没错')).toBe(true);
    expect(matchConfirmAnswer('没错。')).toBe(true);
    expect(matchConfirmAnswer('没错没错')).toBe(true);
  });

  test('肯定：老人口语里最常见的几种说法都要认', () => {
    ['好', '好的', '行', '可以', '对', '对呀', '是的', '是啊', '嗯', '确定',
      '正确', '没问题', '的确', '当然', '肯定', '要', '准', '行吧']
      .forEach((w) => expect(matchConfirmAnswer(w)).toBe(true));
  });

  test('否定：先判否定，避免「不是」「不对」被当成肯定', () => {
    ['不用', '不要', '不了', '算了', '取消', '不对', '不是', '别', '不准',
      '不行', '不可以', '错了']
      .forEach((w) => expect(matchConfirmAnswer(w)).toBe(false));
  });

  test('否定词里含肯定字的那几个，方向不能反', () => {
    expect(matchConfirmAnswer('不是')).toBe(false);      // 含「是」
    expect(matchConfirmAnswer('不对')).toBe(false);      // 含「对」
    expect(matchConfirmAnswer('不可以')).toBe(false);    // 含「可以」
    expect(matchConfirmAnswer('不要')).toBe(false);      // 含「要」
    expect(matchConfirmAnswer('不准')).toBe(false);      // 含「准」
  });

  test('长句不算答复：那多半是另一件要办的事', () => {
    // 「好，一个小时后提醒我吃药」如果被当成同意，上一件事就被办了，而这句要办的是另一件
    expect(matchConfirmAnswer('好，一个小时后提醒我吃药')).toBeNull();
    expect(matchConfirmAnswer('我今天心情不太好')).toBeNull();
  });

  test('跟确认无关的短句不算答复（交给后端当新指令处理）', () => {
    expect(matchConfirmAnswer('我吃过药了')).toBeNull();
    expect(matchConfirmAnswer('')).toBeNull();
    expect(matchConfirmAnswer(null)).toBeNull();
    expect(matchConfirmAnswer('   ')).toBeNull();
  });

  test('标点与空白不影响判定', () => {
    expect(matchConfirmAnswer('好，好的')).toBe(true);
    expect(matchConfirmAnswer('不 用 了')).toBe(false);
  });
});
