import {
  setLessonFallbackSpeaker,
  setLessonAsker,
  startLessonReading,
  continueLessonReading,
  interruptLessonReading,
  isLessonAwaitingContinue,
  subscribeLessonReading,
  stopLessonReading,
} from './lessonSpeech';

/**
 * 这几条断言守的是「老人按麦克风打断课文朗读」这一件事（2026-10-06 少爷要的）。
 *
 * 起因：老人让 AI 念今日养生，念到第二段中间想插句话（"等等，我那个药是不是明天就没了"），
 * 从前他得先听完整段。加了打断之后，有个**位置**上的账必须算准：
 * 被打断的那一段他只听了半截 —— 下一次接下去听，得**从本段重念**，
 * 不能当成"这段念完了"直接跳到下一段。跳过去，那半截他就永远没听到，
 * 而这整条功能的前提正是"他不看屏，漏了就是真漏了"。
 *
 * 探针方式：这个模块自己不认识音频，靠 App 注册的"后路喇叭"出声
 *（{@link setLessonFallbackSpeaker}）。测试里塞一个假喇叭，
 * 就能把"念到哪一段、哪一段念完了、什么时候被停"全部握在手里，
 * 不必真出声、也不必等真实的音频事件。
 */

const LESSON = {
  title: '今天的养生',
  // 三个【】小标题 ⇒ 切成三段（切法见 splitLessonSegments）
  content: '【小知识】第一段内容。【生活小贴士】第二段内容。【温馨提醒】第三段内容。',
};

let spoken = [];   // 假喇叭收到的每一段文本
let ends = [];     // 每一段对应的"念完了"扳机
let stopped = 0;   // 被叫停的次数
let asked = [];    // 「接着念下一段吗」被交给谁问

beforeEach(() => {
  spoken = [];
  ends = [];
  stopped = 0;
  asked = [];
  setLessonFallbackSpeaker(
    (text, rate, onEnd) => { spoken.push(text); ends.push(onEnd); },
    () => { stopped += 1; },
  );
  setLessonAsker((question) => { asked.push(question); });
  // 模块级的朗读会话是单例，上一条用例留下的那一轮得先清掉
  stopLessonReading();
  spoken = [];
  ends = [];
  stopped = 0;
  asked = [];
});

afterEach(() => {
  stopLessonReading();
  setLessonFallbackSpeaker(null);
  setLessonAsker(null);
});

describe('今日养生朗读 —— 被打断后从本段重念', () => {
  test('一段念完 ⇒ 等他说「接着」，说了才往下走一段', () => {
    startLessonReading(LESSON);
    expect(spoken).toHaveLength(1);
    expect(spoken[0]).toContain('小知识');

    ends[0](); // 第一段真的念完了
    expect(isLessonAwaitingContinue()).toBe(true);
    // 「接着念下一段吗」交给了麦克风那边去问（见 setLessonAsker 的说明）
    expect(asked).toHaveLength(1);

    expect(continueLessonReading()).toBe(true);
    expect(spoken).toHaveLength(2);
    expect(spoken[1]).toContain('生活小贴士');
  });

  test('第二段念到一半被打断 ⇒ 说「接着」时从第二段重念，不许跳到第三段', () => {
    startLessonReading(LESSON);
    ends[0]();
    continueLessonReading();       // 开始在念第二段
    expect(spoken[1]).toContain('生活小贴士');

    // 老人按麦克风打断
    expect(interruptLessonReading()).toBe(true);
    expect(stopped).toBe(1);       // 声音真被叫停了
    expect(isLessonAwaitingContinue()).toBe(true);

    // 他说「接着」——重念的必须是第二段（他只听了半截的那段）
    expect(continueLessonReading()).toBe(true);
    expect(spoken).toHaveLength(3);
    expect(spoken[2]).toContain('生活小贴士');
    expect(spoken[2]).not.toContain('温馨提醒');
  });

  test('打断之后卡片该显示「继续听」：快照里 reading 与 awaiting 同时为真', () => {
    let snap = null;
    const unsub = subscribeLessonReading((s) => { snap = s; });
    startLessonReading(LESSON);

    interruptLessonReading();

    // reading=true 却没有声音在响 —— 若 awaiting 报 false，卡片会显示成「暂停」，
    // 老人按下去指望往下听，结果是把这一轮掐了
    expect(snap.reading).toBe(true);
    expect(snap.awaiting).toBe(true);
    expect(snap.interrupted).toBe(true);
    expect(snap.index).toBe(0);
    unsub();
  });

  test('打断的是「接着念下一段吗」那句问话 ⇒ 不算打断课文（不许把段号弄乱）', () => {
    startLessonReading(LESSON);
    ends[0]();
    expect(isLessonAwaitingContinue()).toBe(true);

    // 这一刻课文没在响（声音是麦克风那条链路发的），这里该返回 false，
    // 让上层的"播报中"那条路去处理
    expect(interruptLessonReading()).toBe(false);
    expect(stopped).toBe(0);
  });

  test('没在念课文时打断 ⇒ false，不凭空开一轮朗读', () => {
    expect(interruptLessonReading()).toBe(false);
    expect(spoken).toHaveLength(0);
  });

  test('打断后重念到段末，仍然正常往下走（打断不能把进度卡死）', () => {
    startLessonReading(LESSON);
    ends[0]();
    continueLessonReading();      // 第二段
    interruptLessonReading();     // 打断
    continueLessonReading();      // 从第二段重念
    expect(spoken[2]).toContain('生活小贴士');

    ends[2]();                    // 这一遍真念完了
    expect(isLessonAwaitingContinue()).toBe(true);
    continueLessonReading();      // 接着 → 第三段
    expect(spoken[3]).toContain('温馨提醒');
  });
});
