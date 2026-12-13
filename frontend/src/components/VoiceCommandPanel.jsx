import React from 'react';
import { createPortal } from 'react-dom';

/**
 * 语音指令结果面板（老人端）
 *
 * ── 为什么必须有这块面板 ──────────────────────────────────────────────────
 * 语音只播报不显示，老人一旦没听清（背景吵、耳朵背、正走神），就再也拿不到那句话了，
 * 只能从头再说一遍。所以「播报 + 大字显示」必须成对出现：
 * 声音负责即时送达，文字负责"我没听清还能回头看"。
 *
 * ── 六种结果对应六套按钮 ──────────────────────────────────────────────────
 * executed  已替您办好    → 只需要一个「知道了」
 * confirm   还没做，等您点头 → 「好，就这么办」+「不用了」（两个都是显眼的大按钮，
 *                              因为这里点错会真的落库改数据）
 * needInfo  还差一句话才做得了 → 只给一个「好，我来说」，因为这里要的是一句内容
 *                              （药叫什么、一次吃几片），不是「好/不用了」两个选项。
 *                              摆出确认按钮反而会误导他：按「好」也按不出一个药名来
 * knowledge 这是提问不是指令 → 「去问问」，转给用药问问（RAG）链路
 * navigate  已经把他带到那一页了 → 「知道了」。页面此刻已经切过去、目标按钮亮着光圈，
 *                              这里只负责把话说完（那句里带着"进去之后按哪儿"）。
 *                              注意它和 executed 不是一回事：executed 是数据变了，
 *                              navigate 一件数据都没变
 * rejected  已取消        → 「知道了」
 * degraded  系统兜底/异常   → 「知道了」，话术由后端给，前端不自己编
 *
 * ── 为什么把"您说的是"原话也显示出来 ──────────────────────────────────────
 * 语音识别一定会有错字。老人看到原话才能判断"是我说错了"还是"它听错了"，
 * 而不是笼统地觉得"这语音不准"。同时这也是 T4 药名纠错反问能被理解的前提。
 *
 * ── 右上角那个 × 与底部按钮同义（2026-09-21 加）────────────────────────────
 * 从前这块面板只有一个出口：底部那个按钮。等老人回话的两种（confirm / needInfo）
 * 又刻意不自动关（自动关等于把台阶撤了，见 App.js 的 AUTO_CLOSE_TYPES），
 * 于是"脱身"这件事只剩一条路：读懂底部那块按钮。不认字的老人读不懂，就只能一直挂在上面。
 * 补一个右上角的 × 给他当退路 —— 但它<b>不是第三种含义</b>：
 * 按下去做的事与底部那个按钮完全一样（confirm 时=「不用了」，其余=「知道了」），
 * 免得同一块面板上出现两个说不清的"关闭"。
 */

/** 每种结果类型的头部标识：图标 + 标题 + 配色语义 */
const HEAD = {
  executed: { icon: '✅', title: '已经帮您办好了', tone: 'ok' },
  confirm: { icon: '❓', title: '请您确认一下', tone: 'ask' },
  needInfo: { icon: '🙋', title: '还得问您一句', tone: 'ask' },
  knowledge: { icon: '💬', title: '回答您的问题', tone: 'info' },
  navigate: { icon: '🧭', title: '带您过去', tone: 'info' },
  rejected: { icon: '↩️', title: '已经取消了', tone: 'muted' },
  // 「再说一遍」：把上一条播报原样再念一次。单开一个标题而不是复用 executed，
  // 因为他没办成任何事——标题写「已经帮您办好了」会让他以为刚才那句话又生效了一次。
  replay: { icon: '🔁', title: '再给您念一遍', tone: 'info' },
  degraded: { icon: '⚠️', title: '刚才没处理成功', tone: 'warn' },
};

const VoiceCommandPanel = ({ result, heard, busy, onConfirm, onDismiss, onAskRag }) => {
  if (!result) return null;

  const head = HEAD[result.type] || HEAD.executed;
  const confirming = result.type === 'confirm';
  const needInfo = result.type === 'needInfo';
  // × 与底部那个按钮同义：等确认时它就是「不用了」（要真的把那件事撤掉，
  // 不只是把窗藏起来 —— 藏起来的话后端那份待确认还活着，老人过一会儿随口一声「好」
  // 就会把它执行掉），其余时候就是「知道了」。
  const onClose = () => (confirming ? onConfirm(false) : onDismiss());

  return createPortal(
    <div
      className={`voice-panel voice-panel--${head.tone}`}
      role="dialog"
      aria-modal="false"
      aria-label={head.title}
    >
      <button
        type="button"
        className="voice-panel-close"
        aria-label="关掉这块提示"
        disabled={busy}
        onClick={onClose}
      >
        ×
      </button>

      <div className="voice-panel-head">
        <span className="voice-panel-icon" aria-hidden="true">{head.icon}</span>
        <span className="voice-panel-title">{head.title}</span>
      </div>

      {/* 语音识别原话：让老人分清"听错了"还是"理解错了" */}
      {heard && (
        <div className="voice-panel-heard">
          您说的是：<b>{heard}</b>
        </div>
      )}

      {/* 后端给的那句话，和 TTS 播报的内容完全一致，不另写一套文案。
          knowledge 时它本身就是答案，所以这里就是回答正文。 */}
      <div className="voice-panel-reply" aria-live="polite">{result.reply}</div>

      <div className="voice-panel-actions">
        {confirming ? (
          <>
            <button
              type="button"
              className="voice-panel-btn voice-panel-btn--yes"
              disabled={busy}
              onClick={() => onConfirm(true)}
            >
              好，就这么办
            </button>
            <button
              type="button"
              className="voice-panel-btn voice-panel-btn--no"
              disabled={busy}
              onClick={() => onConfirm(false)}
            >
              不用了
            </button>
          </>
        ) : (
          <>
            {/* knowledge 时给一个通往「用药问问」的入口：那边的回答查过药品知识库、
                带参考资料出处，比语音里这一句更可靠。不去也不影响 —— 答案已经念过一遍了 */}
            {result.type === 'knowledge' && (
              <button
                type="button"
                className="voice-panel-btn voice-panel-btn--yes"
                onClick={() => onAskRag()}
              >
                看详细回答
              </button>
            )}
            <button type="button" className="voice-panel-btn voice-panel-btn--ok" onClick={onDismiss}>
              {/* 追问场景下按钮要告诉他「接下来该你说了」，写「知道了」他不知道要答什么 */}
              {needInfo ? '好，我来说' : '知道了'}
            </button>
          </>
        )}
      </div>
    </div>,
    document.body
  );
};

export default VoiceCommandPanel;
