/**
 * 语音识别失败的「人话」翻译。
 *
 * 为什么要有这个文件：Web Speech API 的 `onerror` 回调只给一个错误码
 * （`not-allowed` / `no-speech` / `network` …），以前四个用麦克风的地方
 * 都写成 `onerror = () => setListening(false)` —— 状态归零了，但老人眼里
 * 就是「按钮弹回去了，什么也没发生」。他既不知道是麦克风没权限，
 * 还是网络断了，还是自己没说话，只能反复按，最后放弃。
 *
 * 麦克风是老人唯一的输入方式，这条路失败时**必须说话**。
 */

/** 主动停止 / 切换识别通道时的正常中断，对老人来说不是错误，不要报错吓他 */
const SILENT_CODES = new Set(['aborted']);

/**
 * 把 SpeechRecognition 的错误码翻成一句老人能听懂、且知道下一步该做什么的话。
 *
 * @param {object|string} error SpeechRecognitionErrorEvent（或直接是错误码字符串）
 * @returns {string} 空串表示这次中断不需要提示
 */
export function describeSpeechError(error) {
  const code = typeof error === 'string' ? error : error?.error || '';
  if (!code || SILENT_CODES.has(code)) {
    return '';
  }
  switch (code) {
    case 'not-allowed':
    case 'service-not-allowed':
      return '麦克风没打开，请在浏览器的提示里选「允许」使用麦克风';
    case 'audio-capture':
      return '没找到麦克风，请检查设备是否插好';
    case 'no-speech':
      return '没听到您说话，请靠近一点再说一次';
    case 'network':
      return '网络不太好，语音识别没能连上，请稍后再试';
    case 'language-not-supported':
      return '当前浏览器不支持中文语音识别，请改用文字输入';
    default:
      return '语音识别没成功，请您再说一次';
  }
}

/** 是否属于不需要打扰老人的正常中断 */
export function isSilentSpeechError(error) {
  const code = typeof error === 'string' ? error : error?.error || '';
  return SILENT_CODES.has(code);
}

/**
 * 录音链路（getUserMedia → 后端 ASR）抛出的错误翻译。
 * <p>
 * 这条路才是主路（百度 ASR 优先），而 `getUserMedia` 失败抛的是浏览器原生的
 * `DOMException`，`message` 是英文的（"Permission denied" / "Requested device not found"），
 * 直接拿来给老人看等于没说。
 *
 * @param {Error} error 录音控制器抛出的错误
 * @returns {string} 一句老人能听懂的话
 */
export function describeRecorderError(error) {
  const name = error?.name || '';
  switch (name) {
    case 'NotAllowedError':
    case 'SecurityError':
      return '麦克风没打开，请在浏览器的提示里选「允许」使用麦克风';
    case 'NotFoundError':
    case 'DevicesNotFoundError':
      return '没找到麦克风，请检查设备是否插好';
    case 'NotReadableError':
    case 'TrackStartError':
      return '麦克风被别的程序占用了，请关掉其他正在录音的软件';
    case 'OverconstrainedError':
      return '麦克风不支持当前的录音格式，请换一个设备';
    case 'AbortError':
      return '录音被中断了，请再说一次';
    default:
      break;
  }
  // 自研录音器抛的是中文 Error（「没有录到声音」「当前浏览器不支持录音」），可以原样使用；
  // 但英文的系统级 message 不能给老人看
  const message = error?.message || '';
  if (message && !/^[a-zA-Z]/.test(message)) {
    return message;
  }
  return '语音识别没成功，请您再说一次';
}
