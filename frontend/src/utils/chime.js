/**
 * 麦克风交互的提示音（现场合成，不引音频文件）。
 *
 * 为什么要有声音反馈：老人对"没反应"最焦虑。他按下按钮之后如果屏幕上没有变化、
 * 也没有声音，就会以为坏了，于是反复按。而「我在听」和「我在想」这两种状态
 * 屏幕上都是个小圆点，光靠 76px 的按钮区分不够——用不同的音高各给一声，
 * 他不用盯着屏幕也知道现在轮到他说话了、还是该等着。
 *
 * 用 Web Audio 现场合成而不是放 mp3：不需要额外资源请求（老人网络可能很差），
 * 也不受音量文件缺失影响。
 */

let ctx = null;

/** 浏览器要求音频必须由用户手势触发才能播放；按下按钮时正好是手势，这里惰性创建 */
function audioContext() {
  if (typeof window === 'undefined') return null;
  const Ctx = window.AudioContext || window.webkitAudioContext;
  if (!Ctx) return null;
  if (!ctx) {
    try {
      ctx = new Ctx();
    } catch (e) {
      return null;
    }
  }
  if (ctx.state === 'suspended') {
    ctx.resume().catch(() => {});
  }
  return ctx;
}

/** 单声短音（频率、时长），带淡入淡出避免"咔"的爆音 */
function tone(context, { frequency, duration, delay = 0, gain = 0.16 }) {
  const startAt = context.currentTime + delay;
  const oscillator = context.createOscillator();
  const volume = context.createGain();
  oscillator.type = 'sine';
  oscillator.frequency.setValueAtTime(frequency, startAt);
  // 直接用 setValueAtTime 从 0 跳到目标音量会有爆音，必须用斜坡
  volume.gain.setValueAtTime(0.0001, startAt);
  volume.gain.exponentialRampToValueAtTime(gain, startAt + 0.02);
  volume.gain.exponentialRampToValueAtTime(0.0001, startAt + duration);
  oscillator.connect(volume);
  volume.connect(context.destination);
  oscillator.start(startAt);
  oscillator.stop(startAt + duration + 0.02);
}

/**
 * 播放一次提示音。
 *
 * @param {'start'|'stop'|'done'|'error'|'hint'} kind
 *   start 轮到您说了 / stop 录制结束（正在处理）/ done 办好了 / error 出错了 / hint 需要长按
 */
export function playChime(kind) {
  const context = audioContext();
  if (!context) return;
  try {
    switch (kind) {
      case 'start':
        // 上行单音：可以开始说了
        tone(context, { frequency: 880, duration: 0.12 });
        break;
      case 'stop':
        // 下行单音：已经录完了，松手是正常的
        tone(context, { frequency: 620, duration: 0.12 });
        break;
      case 'done':
        // 两音上行：办好了
        tone(context, { frequency: 784, duration: 0.1 });
        tone(context, { frequency: 1175, duration: 0.16, delay: 0.11 });
        break;
      case 'error':
        // 低沉长音：出问题了
        tone(context, { frequency: 240, duration: 0.3, gain: 0.13 });
        break;
      case 'hint':
        tone(context, { frequency: 400, duration: 0.08, gain: 0.1 });
        tone(context, { frequency: 400, duration: 0.08, delay: 0.12, gain: 0.1 });
        break;
      default:
        break;
    }
  } catch (e) {
    // 提示音只是锦上添花，播不出来绝不能影响主流程（比如老人静音了整个站点）
  }
}
