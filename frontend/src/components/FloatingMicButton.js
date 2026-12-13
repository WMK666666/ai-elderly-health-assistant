import { useState, useRef, useCallback, useEffect } from 'react';
import { createPortal } from 'react-dom';
import { getToken } from '../utils/elderApi';
import { createBaiduAsrRecorder, isBaiduAsrEnabled, MAX_RECORD_SECONDS } from '../utils/asr';
import { describeSpeechError, describeRecorderError } from '../utils/speechError';
import { playChime } from '../utils/chime';

/**
 * 浮动麦克风按钮 - 老人的语音入口
 *
 * 识别链路（双通道）：
 *   1. 百度 ASR（后端 /api/ai/asr）：Web Audio 采集 PCM → WAV 16k → 上传识别，跨浏览器一致
 *   2. 浏览器 Web Speech API（降级）：百度未配 Key / 识别失败 / 浏览器无录音能力时自动使用
 * 识别结果统一通过 onTranscript(text) 回传（语音指令解析 / 语音问药共用）
 *
 * ── 四条对老人友好的设计决定 ──────────────────────────────────────────────
 *
 * **一、长按说话，松开即发**（不是"点一下开始、再点一下结束"）
 *   老人更熟悉对讲机/微信语音的手感；而且"忘了再点一下"会一直录音，
 *   既耗电又让他以为自己说的话没被听见。松开就发，符合直觉。
 *   按得太短（还没等麦克风热起来就松手）不当作指令，改为提示「按住不放，说完再松手」——
 *   否则会录到半秒静音、识别出空结果，老人只会觉得"这玩意儿不灵"。
 *
 * **二、四个状态都要看得见、听得见**（`phase`）
 *   idle「按住说话」/ listening「我在听…」/ thinking「有话您就说」/ speaking「您说话我就停」
 *   / confirming「请您确认」。状态只写在按钮颜色上是不够的——老人不一定盯着屏幕，
 *   所以每个状态配一个不同的提示音：开始录是上行音、结束是下行音、出错是低沉长音。
 *   <p>
 *   ⚠️ 后两个状态的字**不是"报状态"，是"告诉他可以怎么办"**（2026-10-06 改）：
 *   "正在想/正在说"只说了机器在忙，而这一刻他按下去是真能打断的（见第四条）——
 *   他要知道的不是"机器忙不忙"，是"我能不能开口"。
 *
 * **三、失败必须说人话，而且是「说出来」的**
 *   以前 `onerror` 只把 listening 置回 false，老人看到"按钮弹回去了、什么都没发生"，
 *   既不知道是没权限、没说话、还是网络断了。
 *   <p>
 *   <b>2026-09-21 补的一层</b>：光显示文字对这个用户群是不够的 —— 这个系统的前提就是
 *   "老人不识字、不看屏幕"。识别失败时按钮下面那行字他多半根本不会读，
 *   真正能传到他那儿的是声音。所以失败时除了原有的提示音和文字，还通过
 *   `onRecognitionFailed` 把这件事交给上层去念一句「不好意思，我没听清」。
 *   <p>
 *   <b>文字为什么留着不删</b>：声音也会失败（TTS 请求挂了、手机静音、他在嘈杂的菜市场）。
 *   两个通道都留着，任一个到达他就知道"刚才那下没成功、得再说一遍"；
 *   只留声音的话，TTS 一挂他就彻底没有任何反馈了。
 *
 * **四、按一下就能打断 AI（2026-10-06 少爷要的）**
 *   <p>
 *   <b>从前</b>：播报/思考时按下去什么都不做，只给一声提示「我先说，等我说完您再按」。
 *   理由是不想让老人"把系统的声音录进来"。可代价是——AI 可能正在念三百字的课文，
 *   他就得一直攥着拳头等，而他找 AI 说话这件事<b>本来就是想插话</b>
 *   （"等等，我那个药是不是明天就没了"）。
 *   <p>
 *   <b>现在</b>：一按就先叫停正在说的那句，再开麦。两件事的先后不能反——
 *   先开麦后叫停，那半句会被录进去，后端会把它当成老人说的话。
 *   掐掉之后还要多等一拍（{@link INTERRUPT_SETTLE_MS}）才开麦：音箱那半秒尾巴还在响。
 *   <p>
 *   唯一的例外仍是「等确认」——那会儿本来就没有声音在响，按下去只是答话。
 */
/**
 * 掐掉声音之后、开麦之前等多久。
 * <p>
 * 那半秒是音箱的尾巴：音频元素 {@code pause()} 了，功放里还压着一段没放完。
 * 不等就直接开麦，老人说的第一句话头上会粘着 AI 的尾音，识别出来的东西连不成句。
 * 250 毫秒是"够尾巴走完"和"他还觉得是按下去就响"之间的折中——再长他就会以为按钮坏了。
 */
const INTERRUPT_SETTLE_MS = 250;

/**
 * @param {Function} onInterrupt 老人按下按钮时先叫它 —— 由上层负责把正在说的那句掐掉、
 *                               并作废还在飞的上一轮。返回 true 表示刚真掐掉了声音
 *                               （这时才需要等音频尾巴，见 {@link INTERRUPT_SETTLE_MS}）。
 */
const FloatingMicButton = ({ onTranscript, onRecognitionFailed, onInterrupt, phase: externalPhase = 'idle' }) => {
  const [listening, setListening] = useState(false);
  const [useBaidu, setUseBaidu] = useState(false);
  // 按钮下方那行字：平时是状态说明，出错时就地变成错误原因
  const [notice, setNotice] = useState('');
  const [noticeKind, setNoticeKind] = useState('hint'); // hint | error

  const recorderRef = useRef(null);
  const recognitionRef = useRef(null);
  const autoStopTimerRef = useRef(null);
  const noticeTimerRef = useRef(null);
  /** 手指/按键是否仍按着；用来判断"还没开始录就松手了" */
  const pressingRef = useRef(false);
  /** 这一次识别是否已经给过提示，避免 onerror 和 onend 重复报错 */
  const notifiedRef = useRef(false);
  /** 这一次识别是否拿到了结果 */
  const gotResultRef = useRef(false);

  const onTranscriptRef = useRef(onTranscript);
  onTranscriptRef.current = onTranscript;
  // 用 ref 存回调而不是进 useCallback 依赖表：`fail` 被好几个 useCallback 引用着，
  // 上层每次渲染传下来的新函数会让它们全部重建，中途被换掉的识别回调就断在半路了
  const onRecognitionFailedRef = useRef(onRecognitionFailed);
  onRecognitionFailedRef.current = onRecognitionFailed;
  // 同上用 ref：打断是"按下那一刻"就要发生的事，不能让它因为上层重渲染而被换成旧闭包
  const onInterruptRef = useRef(onInterrupt);
  onInterruptRef.current = onInterrupt;
  const phaseRef = useRef(externalPhase);
  phaseRef.current = externalPhase;

  // 探测识别通道：百度优先，Web Speech 兜底
  const [webSpeechSupported] = useState(() => {
    if (typeof window === 'undefined') return false;
    return !!(window.SpeechRecognition || window.webkitSpeechRecognition);
  });

  useEffect(() => {
    isBaiduAsrEnabled().then((enabled) => setUseBaidu(enabled));
  }, []);

  // 有效状态：正在收音时就是 listening，否则听外部的（思考/播报/等确认）
  const phase = listening
    ? 'listening'
    : (externalPhase && externalPhase !== 'idle' ? externalPhase : 'idle');
  // "AI 正占着话筒"（在想 / 在说）。<b>它不再是一道挡板</b>，只用来决定按钮长什么样、
  // 悬停提示写什么 —— 这两种状态下按下去都是"打断"，见 pressStart。
  // 等确认（confirming）不在此列：那会儿没有声音在响，按下去就是答话。
  const busy = phase === 'thinking' || phase === 'speaking';

  const clearTimers = useCallback(() => {
    if (autoStopTimerRef.current) {
      clearTimeout(autoStopTimerRef.current);
      autoStopTimerRef.current = null;
    }
    if (noticeTimerRef.current) {
      clearTimeout(noticeTimerRef.current);
      noticeTimerRef.current = null;
    }
  }, []);

  /** 给一条提示（自动消失，避免一条旧提示一直挂在那儿） */
  const showNotice = useCallback((text, kind = 'hint') => {
    setNotice(text);
    setNoticeKind(kind);
    if (noticeTimerRef.current) clearTimeout(noticeTimerRef.current);
    noticeTimerRef.current = setTimeout(() => {
      setNotice('');
      noticeTimerRef.current = null;
    }, kind === 'error' ? 8000 : 3000);
  }, []);

  /**
   * 识别失败：给一声低沉提示音 + 屏幕上一行字 + 让上层念一句人话。
   * <p>
   * 三条同时给，是因为它们各自会在不同情况下失效：提示音适合他正低头看别处、
   * 文字适合他就在看屏幕、声音适合他既不识字也没在看屏幕（最常见的那种）。缺一条，
   * 就有一类老人这一次又变成"按了没反应"。
   */
  const fail = useCallback((message) => {
    setListening(false);
    notifiedRef.current = true;
    playChime('error');
    showNotice(message, 'error');
    onRecognitionFailedRef.current?.(message);
  }, [showNotice]);

  const cleanup = useCallback(() => {
    clearTimers();
    if (recorderRef.current) {
      try { recorderRef.current.cancel(); } catch (e) { /* noop */ }
      recorderRef.current = null;
    }
    if (recognitionRef.current) {
      try { recognitionRef.current.abort(); } catch (e) { /* noop */ }
      recognitionRef.current = null;
    }
  }, [clearTimers]);

  // ── 百度 ASR：录音 → 上传识别 ────────────────────────────────────────────

  const stopBaidu = useCallback(async () => {
    const recorder = recorderRef.current;
    if (!recorder) return;
    recorderRef.current = null;
    if (autoStopTimerRef.current) {
      clearTimeout(autoStopTimerRef.current);
      autoStopTimerRef.current = null;
    }
    playChime('stop');
    try {
      const text = await recorder.stop();
      setListening(false);
      if (text) {
        gotResultRef.current = true;
        onTranscriptRef.current(text);
      } else if (!notifiedRef.current) {
        // 传得上来但一个字都没识别出来 —— 在老人眼里这和"没听清"是同一件事
        fail('没听清，请靠近一点再说一次');
      }
    } catch (e) {
      // 「没有录到声音」这类是自己抛的中文原因，权限类是系统英文异常，都要翻译
      fail(describeRecorderError(e));
    }
  }, [fail]);

  const startBaidu = useCallback(async () => {
    const recorder = createBaiduAsrRecorder(getToken());
    recorderRef.current = recorder;
    await recorder.start();
    // 老人可能还没等麦克风热起来就松手了：这时不该继续录，按"按得太短"处理
    if (!pressingRef.current) {
      try { recorder.cancel(); } catch (e) { /* noop */ }
      recorderRef.current = null;
      setListening(false);
      playChime('hint');
      showNotice('按住不放，说完再松手');
      return false;
    }
    // 自动停止：防止老人一直按着不松手（录太久会把整段一次性丢给识别，又慢又费）
    autoStopTimerRef.current = setTimeout(() => { stopBaidu(); }, MAX_RECORD_SECONDS * 1000);
    return true;
  }, [showNotice, stopBaidu]);

  // ── Web Speech API：浏览器原生识别（降级）────────────────────────────────

  const startWebSpeech = useCallback(() => {
    const SpeechRecognition = window.SpeechRecognition || window.webkitSpeechRecognition;
    const recognition = new SpeechRecognition();
    recognition.lang = 'zh-CN';
    recognition.interimResults = true;
    recognition.continuous = false;
    recognition.onstart = () => setListening(true);
    recognition.onresult = (event) => {
      let transcript = '';
      for (let i = 0; i < event.results.length; i++) {
        transcript += event.results[i][0].transcript;
      }
      if (event.results[0].isFinal && transcript) {
        gotResultRef.current = true;
        onTranscriptRef.current(transcript);
      }
    };
    recognition.onerror = (event) => {
      setListening(false);
      const message = describeSpeechError(event);
      if (message) fail(message);
    };
    recognition.onend = () => {
      setListening(false);
      recognitionRef.current = null;
      // 没报错、也没拿到结果 → 多半是没听到声音，别让老人对着静音发呆
      if (!gotResultRef.current && !notifiedRef.current) {
        fail('没听清，请靠近一点再说一次');
      }
    };
    recognitionRef.current = recognition;
    try {
      recognition.start();
    } catch (e) {
      recognitionRef.current = null;
      fail(describeSpeechError(e));
    }
  }, [fail]);

  const stopWebSpeech = useCallback(() => {
    const recognition = recognitionRef.current;
    recognitionRef.current = null;
    if (recognition) {
      try { recognition.stop(); } catch (e) { /* noop */ }
    }
    playChime('stop');
    setListening(false);
  }, []);

  // ── 按下 / 松开 ─────────────────────────────────────────────────────────

  const pressStart = useCallback(async () => {
    if (listening || recorderRef.current || recognitionRef.current) return;

    pressingRef.current = true;
    notifiedRef.current = false;
    gotResultRef.current = false;
    setNotice('');
    // 立刻给出反馈，不等 getUserMedia 回来（那段等待对老人来说太长了）
    setListening(true);
    playChime('start');

    // ── 打断：老人一按就轮到他说（2026-10-06 少爷要的）──────────────────────
    // 从前的顺序是反的：先看 busy，忙于播报/思考就把他挡住，让他等 AI 说完。
    // 现在先叫停再开麦。这一步必须在开麦之前 —— 反过来的话，AI 还没说完的
    // 那半句会被录进来，后端把它当成老人说的话，凭空多出一句莫名其妙的指令。
    let interrupted = false;
    try {
      interrupted = onInterruptRef.current?.() === true;
    } catch (e) {
      // 打断这条路上出岔子不该让老人说不上话：声音没停就先录着，
      // 顶多录进一点尾音，也强过他按下去毫无反应
      console.warn('打断播报失败，继续开麦：', e?.message);
    }
    if (interrupted) {
      await new Promise((resolve) => { setTimeout(resolve, INTERRUPT_SETTLE_MS); });
      // 等这一拍的时候他可能已经松手了 —— 那就按"按得太短"处理，别硬开麦
      if (!pressingRef.current) {
        setListening(false);
        playChime('hint');
        showNotice('按住不放，说完再松手');
        return;
      }
    }

    if (useBaidu) {
      try {
        await startBaidu();
        return;
      } catch (e) {
        recorderRef.current = null;
        console.warn('百度 ASR 启动失败，降级 Web Speech:', e?.message);
        if (!webSpeechSupported) {
          fail(describeRecorderError(e));
          return;
        }
      }
    }
    if (!webSpeechSupported) {
      fail('当前环境不支持语音输入');
      return;
    }
    // 降级到 Web Speech 时同样要检查是不是已经松手了
    if (!pressingRef.current) {
      setListening(false);
      playChime('hint');
      showNotice('按住不放，说完再松手');
      return;
    }
    startWebSpeech();
  }, [fail, listening, showNotice, startBaidu, startWebSpeech, useBaidu, webSpeechSupported]);

  const pressEnd = useCallback(() => {
    pressingRef.current = false;
    if (recorderRef.current) {
      stopBaidu();
      return;
    }
    if (recognitionRef.current) {
      stopWebSpeech();
    }
    // 两者都为空说明还在启动中：交给 pressStart / startBaidu 里的"已松手"检查收尾
  }, [stopBaidu, stopWebSpeech]);

  // 组件卸载时把麦克风、定时器都放掉，否则会留下一直亮着的录音指示灯
  useEffect(() => () => cleanup(), [cleanup]);

  // 完全无语音能力 → 不显示按钮（点不了的东西比没有更让人困惑）
  if (!webSpeechSupported && !useBaidu) return null;

  const label = (() => {
    switch (phase) {
      case 'listening': return '我在听…';
      // 「正在想…」也改成"告诉他可以怎么办"（2026-10-06 少爷点头）：想的时候按下去
      // 同样能打断（把还在飞的那一轮作废），可他看「正在想…」不会知道自己能开口。
      case 'thinking': return '有话您就说';
      // 「正在说…」改成这句（2026-10-06 少爷定）：那不是一句"报状态"的话，
      // 而是一句"告诉他可以怎么办"的话 —— 他真正需要知道的不是"AI 在说"，
      // 是"我能不能开口"。
      case 'speaking': return '您说话我就停';
      case 'confirming': return '请您确认';
      default: return notice || '按住说话';
    }
  })();

  return createPortal(
    <div className={`floating-mic-wrapper ${phase}${notice && noticeKind === 'error' && phase === 'idle' ? ' has-error' : ''}`}>
      <div className="floating-mic-core">
        <span className="floating-mic-ripple" />
        <span className="floating-mic-ripple floating-mic-ripple--second" />
        <button
          type="button"
          className="floating-mic-btn"
          onPointerDown={(e) => {
            if (e.button !== undefined && e.button !== 0) return; // 只认左键/单指
            e.preventDefault();
            pressStart();
          }}
          onPointerUp={pressEnd}
          onPointerLeave={pressEnd}
          onPointerCancel={pressEnd}
          onKeyDown={(e) => {
            if ((e.key === ' ' || e.key === 'Enter') && !e.repeat) {
              e.preventDefault();
              pressStart();
            }
          }}
          onKeyUp={(e) => {
            if (e.key === ' ' || e.key === 'Enter') {
              e.preventDefault();
              pressEnd();
            }
          }}
          onContextMenu={(e) => e.preventDefault()}
          title={
            busy ? '按住说话，我就停下来'
              : phase === 'confirming' ? '按住说「好」或「不用了」'
                : '按住不放说话，说完松手'
          }
          aria-label={
            listening ? '正在录音，松开结束'
              : phase === 'confirming' ? '按住说话，回答好或者不用了'
                : '按住不放说话，说完松手'
          }
        >
          {phase === 'thinking' ? (
            <span className="floating-mic-spinner" aria-hidden="true" />
          ) : phase === 'speaking' ? (
            <span className="floating-mic-wave" aria-hidden="true">
              <span /><span /><span /><span />
            </span>
          ) : (
            <svg
              width="34"
              height="34"
              viewBox="0 0 24 24"
              fill="none"
              stroke="#fff"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3Z" />
              <path d="M19 10v2a7 7 0 0 1-14 0v-2" />
              <line x1="12" y1="19" x2="12" y2="22" />
            </svg>
          )}
        </button>
      </div>
      <span className={`floating-mic-label${notice && noticeKind === 'error' && phase === 'idle' ? ' is-error' : ''}`}>
        {label}
      </span>
    </div>,
    document.body
  );
};

export default FloatingMicButton;
