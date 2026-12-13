/**
 * 「今日养生」课文的朗读。
 * <p>
 * 卡片上那颗「播报」按钮、和老人对着麦克风说「念一下今日养生」，
 * <b>都走这里</b> —— 同一段文本、同一处剥表情，不会出现"按钮念得干净、语音把 💊 念成『药丸』"。
 * <p>
 * <b>为什么要分段（2026-09-26 少爷定）</b>：课文有小知识 / 生活小贴士 /（有慢病才有的）您的情况 /
 * 温馨提醒三四段，合起来三四百字。一口气念完，老人听着听着就走神了——他没在看屏，
 * 走神之后剩下的部分等于白念。改成一次念一段，念完问他一句「接着念下一段吗」，
 * 他答一声才往下。一段六十到一百字，正好是一句话能记住的长度。
 */

/**
 * 表情符号范围。念课文前必须剥掉：朗读碰到 💊 会老老实实念一句「药丸」，
 * 老人听着莫名其妙。后端生成时也剥了一层（SpeechTextCleaner），那层管的是"存进库的课文"，
 * 这一层管的是"念出来的声音"，中间隔着一次落库，所以两边都要有。
 */
const EMOJI_PATTERN =
  /[\u{1F000}-\u{1FAFF}\u{2600}-\u{27BF}\u{2B00}-\u{2BFF}\u{2705}\u{274C}\u{2190}-\u{21FF}\u{FE0F}]/gu;

/** 剥掉表情，顺手把剥完留下的连续空格收一下 */
export function stripEmoji(text) {
  if (!text) return '';
  return text.replace(EMOJI_PATTERN, '').replace(/[ \t]{2,}/g, ' ').trim();
}

/** 课文要念的完整文本：标题 + 正文（只在整篇当作一段念时用，见 {@link splitLessonSegments}） */
export function lessonSpeechText(lesson) {
  if (!lesson) return '';
  return [stripEmoji(lesson.title), stripEmoji(lesson.content)].filter(Boolean).join('。');
}

/** 段落小标题，如【小知识】【生活小贴士】—— 切段就按它们切 */
const SECTION_MARK = /【[^】]{1,10}】/g;

/**
 * 把一篇课文切成要念的几段。
 * <p>
 * 切法是<b>按【…】小标题</b>切，第一段把标题带上（不然老人不知道这篇讲什么就开始了）。
 * 老课文里没有【小知识】这类标记的、或只有一段的，就整篇当成一段念 ——
 * 宁可这一段长一点，也不能因为切不出来就一个字都不念。
 *
 * @returns {string[]} 要依次念出去的文本；没有内容时是空数组
 */
export function splitLessonSegments(lesson) {
  if (!lesson) return [];
  const title = stripEmoji(lesson.title);
  const body = stripEmoji(lesson.content);
  if (!body) return title ? [title] : [];

  const marks = [...body.matchAll(new RegExp(SECTION_MARK.source, 'g'))];
  if (marks.length <= 1) {
    const whole = title ? `${title}。${body}` : body;
    return [whole.trim()].filter(Boolean);
  }

  const segments = [];
  for (let i = 0; i < marks.length; i += 1) {
    const from = marks[i].index;
    const to = i + 1 < marks.length ? marks[i + 1].index : body.length;
    const piece = body.slice(from, to).trim();
    if (!piece) continue;
    if (i === 0) {
      // 小标题之前若还有零散文字（罕见），连同标题一起并进第一段
      const lead = body.slice(0, from).trim();
      const head = [lead, title].filter(Boolean).join('。');
      segments.push(head ? `${head}。${piece}` : piece);
    } else {
      segments.push(piece);
    }
  }
  return segments;
}

/**
 * 浏览器念不出来时改用它念 —— 由 App 在启动时注册成 useTTS 的 speak（后端语音）。
 * <p>
 * <b>为什么必须有这条后路（2026-09-26 少爷实测「播报失败」）</b>：
 * 浏览器自带的朗读依赖<b>这台机器装了中文语音包</b>。装了才出声；没装的时候
 * `speechSynthesis.speak()` 既不报错也不出声 —— 代码这边看起来一切正常
 * （实测：调用记录里 speak 明明发出去了、文本也完整），老人那边却一个字都没听到。
 * 换台电脑、换个浏览器就复现不了，最难受的就是这种"在我这儿好好的"。
 * 所以这里加一条后路：浏览器 1.2 秒内没真的开始念，就换后端语音念<b>同一段课文</b>。
 */
let fallbackSpeaker = null;
/** 与之配套的"停下"——后端语音是另一条出口，光 cancel 浏览器那条停不掉它 */
let fallbackStopper = null;

export function setLessonFallbackSpeaker(fn, stopFn) {
  fallbackSpeaker = fn;
  fallbackStopper = stopFn || null;
}

/**
 * 「这一段念完了，接着念下一段吗？」这句<b>交给谁问</b>——由 App 注册成右下角麦克风的 AI。
 * <p>
 * <b>为什么不是念课文这条链路自己念（2026-09-27 少爷定）</b>：老人让 AI 念这段养生内容，
 * 找的是<b>右下角那颗麦克风</b>——在他看来"念课文"和"问我一句"是同一个 AI 在说话。
 * 如果这句追问由朗读那条链路自己念出来（另一个声音出口、屏幕上还没有那块面板），
 * 他会觉得是"课文自己念了一句"，不知道该对谁答、也不知道该怎么答。
 * 交给麦克风就意味着：同一块面板弹出来、同一句按麦克风语速念、答话也仍按麦克风那条路走
 * （说「接着」→ 后端认出来 → 接着念下一段）。
 * <p>
 * 没注册时<b>退回自己念</b>：宁可声音来源不对，也不能一个字都不问就被晾在那儿。
 */
let asker = null;

export function setLessonAsker(fn) {
  asker = fn || null;
}

/** 浏览器在 cancel() 之后紧跟 speak() 时偶尔会把它吞掉 —— 错开一拍再念（实测出来的老毛病） */
const AFTER_CANCEL_DELAY = 120;
/** 发出去多久还没"开口"，就认定这台机器念不出来 */
const START_TIMEOUT = 1200;
/** 课文朗读语速（比正常稍慢一点，老人听得清） */
const LESSON_RATE = 0.9;

/**
 * 念一段文本：先试浏览器自带朗读，念不出来就换后端语音。
 *
 * @param {string}   text  要念的这段文字
 * @param {number}   rate  语速
 * @param {Function} onEnd 这一段<b>真的念完了</b>才回调（被取消、念不出且无后路时不回调）
 * @returns {boolean} 真的去念了才返回 true（课文没准备好、浏览器不支持时为 false）
 */
export function speakLessonText(text, rate = LESSON_RATE, onEnd) {
  if (!text) return false;
  if (typeof window === 'undefined') return false;

  const synth = 'speechSynthesis' in window ? window.speechSynthesis : null;
  if (!synth) {
    // 这个浏览器压根没有朗读能力，直接走后端语音
    return runFallback(text, rate, onEnd);
  }

  let started = false;
  let settled = false;
  const finish = () => {
    if (settled) return;
    settled = true;
    if (onEnd) onEnd();
  };
  const switchToFallback = () => {
    if (started || settled) return;
    settled = true;
    try {
      synth.cancel();
    } catch (e) {
      /* 取消失败无所谓，下面照样走后端语音 */
    }
    if (!runFallback(text, rate, onEnd)) {
      if (onEnd) onEnd();
    }
  };

  try {
    synth.cancel();
  } catch (e) {
    /* 同上 */
  }

  setTimeout(() => {
    if (typeof SpeechSynthesisUtterance === 'undefined') {
      switchToFallback();
      return;
    }
    const utterance = new SpeechSynthesisUtterance(text);
    utterance.lang = 'zh-CN';
    utterance.rate = rate;
    utterance.onstart = () => {
      started = true;
    };
    utterance.onend = () => finish();
    utterance.onerror = () => switchToFallback();
    try {
      synth.speak(utterance);
    } catch (e) {
      switchToFallback();
    }
    // 兜底：发出去了但一直没开口（没装中文语音包时的典型表现）
    setTimeout(() => {
      if (!started && !settled) switchToFallback();
    }, START_TIMEOUT);
  }, AFTER_CANCEL_DELAY);

  return true;
}

/**
 * 换后端语音念同一段课文。
 * <p>
 * {@code onEnd} 原样交给后端语音那条链路 —— 它播完会回调（useTTS 的 audio ended）。
 * <b>不能在这里立刻回调</b>：以前是立刻回调的，那时只用来把按钮的"正在播报"字样收掉，
 * 早一点晚一点看不出来；现在这一声回调是"该问下一段了吗"的扳机，
 * 提前回调就会在课文还没念完时插进来一句「接着念下一段吗」，把正在念的那段掐断。
 *
 * @returns {boolean} 后路可用时 true
 */
function runFallback(text, rate, onEnd) {
  if (!fallbackSpeaker) return false;
  try {
    fallbackSpeaker(text, rate, onEnd);
  } catch (e) {
    return false;
  }
  return true;
}

/** 念一篇课文（整篇，不分段）。分段念是下面那套会话，卡片按钮与语音都走它 */
export function speakLesson(lesson, rate = LESSON_RATE, onEnd) {
  return speakLessonText(lessonSpeechText(lesson), rate, onEnd);
}

/** 停止念课文：两个出口都要停 —— 浏览器那条和后端语音那条 */
export function stopLessonSpeech() {
  if (typeof window !== 'undefined' && 'speechSynthesis' in window) {
    window.speechSynthesis.cancel();
  }
  if (fallbackStopper) {
    try {
      fallbackStopper();
    } catch (e) {
      /* 停不下来也不该把调用方炸掉 */
    }
  }
}

/* ============================ 分段朗读会话 ============================ */

/**
 * 一段念完、问他还要不要接着听的那句话。
 * 用的是他自己会说的那个词（「接着」），他答「接着」就行，不必学说新词。
 */
export const LESSON_CONTINUE_PROMPT = '这一段念完了，接着念下一段吗？';

/** 当前这一轮朗读：念到第几段、是不是正等着他答"接着" */
let session = null;
const listeners = new Set();

function snapshot() {
  if (!session) return { reading: false, awaiting: false, interrupted: false, index: -1, total: 0 };
  return {
    reading: true,
    // 被打断的那一段也算「等你答接着」报给卡片：那一刻没有声音在响，
    // 按钮该显示「继续听」而不是「暂停」—— 显示成暂停，他按一下指望往下听，
    // 结果按下去什么都没发生（那一段早就停了）。两种情况按钮上的字相同，但
    // 接着念的位置不同，差别在 {@link continueLessonReading} 里。
    awaiting: session.awaiting || session.interrupted,
    interrupted: Boolean(session.interrupted),
    index: session.idx,
    total: session.segments.length,
  };
}

function emit() {
  const state = snapshot();
  listeners.forEach((fn) => {
    try {
      fn(state);
    } catch (e) {
      /* 某个订阅者出错不该影响朗读本身 */
    }
  });
}

/** 给卡片按钮用：订阅朗读状态（订阅时立刻收到一次当前状态） */
export function subscribeLessonReading(fn) {
  listeners.add(fn);
  fn(snapshot());
  return () => listeners.delete(fn);
}

/**
 * 此刻是不是在等他一句「接着」。
 * <p>
 * 两种情形都算，因为对老人来说它们是同一件事——"接着往下听"：
 * ① 这一段念完了（{@code awaiting}）；
 * ② 这一段被他自己按麦克风打断了（{@code interrupted}），从本段重新念起。
 * 后者若不算，他说「接着」时会被当成"从头开始念"，听着像是把刚才听的那段又念一遍。
 */
export function isLessonAwaitingContinue() {
  return Boolean(session && (session.awaiting || session.interrupted));
}

/** 从头念一篇课文（把之前念到一半的那轮作废） */
export function startLessonReading(lesson) {
  const segments = splitLessonSegments(lesson);
  if (!segments.length) return false;
  session = { segments, idx: 0, awaiting: false, interrupted: false };
  emit();
  speakSegment(session);
  return true;
}

/**
 * 接着往下念。只有"正等着他答接着"时才作数 —— 否则返回 false，
 * 让调用方知道这一声不是接续（免得他把别的一句话听成"接着念"）。
 * <p>
 * <b>被打断过的那一段从本段重念，不是往下跳一段</b>（2026-10-06）：老人按麦克风
 * 打断时，那一段他只听了半截。要是"接着"直接跳到下一段，他就永远差着那半截，
 * 而整件事的起点正是"他没在看屏，漏了就真漏了"。这一条与"念完了"那条的差别，
 * 只在这一处（{@code idx} 加不加 1）。
 */
export function continueLessonReading() {
  if (!session) return false;
  if (session.interrupted) {
    session.interrupted = false;
    emit();
    speakSegment(session);
    return true;
  }
  if (!session.awaiting) return false;
  session.awaiting = false;
  session.idx += 1;
  if (session.idx >= session.segments.length) {
    endSession();
    return false;
  }
  emit();
  speakSegment(session);
  return true;
}

/**
 * 老人按麦克风打断了正在念的课文：把声音停掉，但<b>这一段不算念完</b>。
 * <p>
 * 为什么不能直接 {@link stopLessonReading}（那才是"不念了"）：它会把整轮朗读作废，
 * 于是老人打断半句、再问一句别的事之后想接着听，只能从第一篇第一段重来。
 * 这里只停声、留着 {@code idx}，并把这一段记成"被打断"——下次说「接着」时
 * {@link continueLessonReading} 会从本段从头念起。
 * <p>
 * 打断的是「这一段念完了，接着念下一段吗？」那句问话时返回 false：那一刻课文本身
 * 没有在响（声音是麦克风那条链路发的），该由调用方按"播报中"去处理，不该动 {@code idx}。
 *
 * @returns {boolean} 真的掐掉了一段正在念的课文
 */
export function interruptLessonReading() {
  if (!session) return false;
  if (session.awaiting) return false;
  session.interrupted = true;
  emit();
  stopLessonSpeech();
  return true;
}

/**
 * 「念一下今日养生」和卡片那颗按钮共用的入口：
 * 正在等着他说"接着"就往下念一段，否则从头开始念。
 */
export function speakLessonFromStartOrContinue(lesson) {
  if (isLessonAwaitingContinue()) return continueLessonReading();
  return startLessonReading(lesson);
}

/** 不念了（换一篇、他自己喊停、页面切走都走这里） */
export function stopLessonReading() {
  if (!session) {
    stopLessonSpeech();
    return;
  }
  session = null;
  emit();
  stopLessonSpeech();
}

function endSession() {
  session = null;
  emit();
}

/**
 * 把「接着念下一段吗」这句话交给麦克风的 AI 去问（注册方见 {@link setLessonAsker}）。
 * 注册方没接上（异常、或压根没注册）就自己念——**绝不能一句不问**：
 * 不问就等于老人听了一段之后被晾在那儿，既不知道还有下一段，也不知道该说什么。
 */
function askContinuePrompt() {
  if (asker) {
    try {
      asker(LESSON_CONTINUE_PROMPT);
      return;
    } catch (e) {
      /* 交给麦克风这条出口出了问题，落到下面自己念 */
    }
  }
  speakLessonText(LESSON_CONTINUE_PROMPT, LESSON_RATE);
}

/** 念当前这一段；念完按情况"接着问"或者收尾 */
function speakSegment(current) {
  const text = current.segments[current.idx];
  const accepted = speakLessonText(text, LESSON_RATE, () => {
    // 期间被停掉、换过一篇、或已经接着往下念了 —— 这一声已经过期，丢掉
    if (session !== current) return;
    if (current.idx + 1 < current.segments.length) {
      current.awaiting = true;
      emit();
      // 问一句。这句话由**麦克风的 AI** 问（见 setLessonAsker 的说明），
      // 不是朗读这条链路自己念 —— 老人答话也走麦克风那条路
      //（说「接着」→ 后端 LESSON_CONTINUE → uiAction(speak) → continueLessonReading）。
      // 问不出来（既没语音包、后端语音也没配上）也不影响状态机：
      // 屏幕上那行字还在，且那颗「继续听」按钮按下去也能接着念。
      askContinuePrompt();
    } else {
      endSession();
    }
  });
  if (!accepted) {
    // 这一段压根没念出去（课文为空之类），别把会话挂在这儿
    endSession();
  }
}
