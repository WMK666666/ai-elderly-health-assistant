import React, { useState, useEffect, useCallback, useRef } from 'react';
import html2canvas from 'html2canvas';
import { useToast } from './Toast';
import { getToken } from '../utils/elderApi';

/**
 * 健康记录 —— 老人端第 8 个页签（2026-09-27 新增，同日两轮按少爷给的参考重排）。
 *
 * 页面骨架：**两颗录入按钮 → 血压一组 → 血糖一组 → 今日小结 → 给医生看**。
 *
 * 四条设计约束（都是为这个页面的真实用户定的）：
 *   ① **整页包在 `.card` 里**（少爷 2026-09-27 指正"背景也要加一个卡片"）。
 *      其余 7 个页签全是 `<div className="card"><h2 className="card-title">` 开头，
 *      只有这页原来是个裸 div —— 别人是白卡片、它是灰底，一眼就是"外来的那一页"。
 *   ② **按钮与结论块一律用项目现成的类**：`.btn/.btn-primary/.btn-large`、
 *      `.modal-*`、`.safe-display`、`.warning-box`（少爷同日指正"不要有割裂感"）。
 *      自己内联一套颜色和圆角，改主题时这一页就漏掉，而且和隔壁页长得不一样。
 *   ③ **只给数字键盘、不给日期选择器** —— 日期、单位这类东西不让老人填，
 *      时间由系统记（记的是他按下保存那一刻）。数字键盘他认得。
 *   ④ **结论词与文案一律用后端返回的，前端一个字都不自己拼** ——
 *      后端（VitalAnalysisService）同时喂着 AI 口播，两边各拼一套的话，
 *      会出现"页面写偏高、语音念正常"，而老人不知道该信哪个。
 *
 * 后端：
 *   GET  /api/v1/vital/records?days=30   倒序列表（每行带 recordDate / levelLabel / reading）
 *   GET  /api/v1/vital/analysis          今日分析（summary / advice / level）
 *   GET  /api/v1/vital/doctor-summary    给医生看的整段小结（纯文本）
 *   POST /api/v1/vital/records           录入（与语音走同一个服务）
 */

/** 一页摆几天 —— 与用药日历同为 7 列 */
const DAYS_ON_SCREEN = 7;
const WEEKDAY_CHARS = ['日', '一', '二', '三', '四', '五', '六'];

/**
 * 最近 N 天（含今天），按时间正序 —— <b>今天在最右</b>，与用药日历的排法一致。
 *
 * ⚠️ 这里用的是老人设备上的"今天"。后端判定用的是北京时间（BUSINESS_ZONE），
 *    两个时钟只在"设备时区不是 +8"时才可能差一天 —— 老人端设备就是国内的，
 *    而且用药日历这一页本来就是这么算的（App.js 里 `new Date(day.date)`）。
 *    真出现偏差时的表现是"格子整体错一格"，一眼能看出来，不会静默算错数。
 */
function recentDays(count) {
  const out = [];
  const base = new Date();
  base.setHours(0, 0, 0, 0);
  for (let i = count - 1; i >= 0; i -= 1) {
    const d = new Date(base);
    d.setDate(base.getDate() - i);
    out.push(d);
  }
  return out;
}

/** 本地日期 → 'YYYY-MM-DD'，用来和后端下发的 recordDate 对上 */
function ymd(date) {
  const m = String(date.getMonth() + 1).padStart(2, '0');
  const d = String(date.getDate()).padStart(2, '0');
  return `${date.getFullYear()}-${m}-${d}`;
}

/** 体征类型 → 图标。⚠️ 只用来挑图标，判定与文案一个字都不在这里碰 */
const SIGN_ICONS = {
  blood_pressure: '🩺',
  blood_sugar: '🩸',
};

function HealthRecordTab() {
  const { showToast } = useToast();

  const [records, setRecords] = useState([]);
  const [analyses, setAnalyses] = useState([]);
  const [loading, setLoading] = useState(true);
  // 当前打开的是哪个录入弹窗：'bp'（血压）/ 'sugar'（血糖）/ null（没开）
  const [dialog, setDialog] = useState(null);
  const [summaryText, setSummaryText] = useState(null);
  const [submitting, setSubmitting] = useState(false);
  // 截图要截的那一块（两组格子 + 小结）；截的瞬间会被撑宽，见下面 captureReport
  const reportRef = useRef(null);
  const [capturing, setCapturing] = useState(false);

  // 表单字段。⚠️ 用字符串存而不是数字 —— 老人打字时中间态（空、只输了一位）
  // 用数字存会被 NaN 吃掉，输入框会自己跳回 0。
  const [systolic, setSystolic] = useState('');
  const [diastolic, setDiastolic] = useState('');
  const [pulse, setPulse] = useState('');
  const [glucose, setGlucose] = useState('');
  const [timing, setTiming] = useState('');

  const authHeaders = () => ({
    Authorization: `Bearer ${getToken()}`,
    'Content-Type': 'application/json',
  });

  const load = useCallback(async () => {
    try {
      const [recordRes, analysisRes] = await Promise.all([
        fetch('/api/v1/vital/records?days=30', { headers: authHeaders() }),
        fetch('/api/v1/vital/analysis', { headers: authHeaders() }),
      ]);
      const recordData = await recordRes.json();
      const analysisData = await analysisRes.json();
      if (recordData.code === 200 || recordData.success) {
        setRecords(recordData.data || []);
      }
      if (analysisData.code === 200 || analysisData.success) {
        setAnalyses(analysisData.data || []);
      }
    } catch (e) {
      showToast('记录没读出来，您稍后再看');
    } finally {
      setLoading(false);
    }
  }, [showToast]);

  useEffect(() => {
    load();
  }, [load]);

  /**
   * 窄屏时把两行格子**自动滚到今天那一格**。
   *
   * ⚠️ 为什么需要它：手机上放不下 7 格（每格约 76px），只能横滑 —— 而"今天"在最右边，
   *    老人一进这页看到的是**前几天的旧数**，想确认"我刚记的这一次上去没有"还得先往左滑，
   *    而他不认字、未必知道这排能滑。这里只把视口推到最右，**不改格子宽度、不改排法**
   *    （仍是一排一天、仍和用药日历一个看法）。
   *
   * ⚠️ 只在真的滑得动时才滚（`scrollWidth > clientWidth`）：宽屏 7 格铺得下，
   *    那时scrollLeft 本该是 0，乱滚一下反而把第一格推出去。
   * ⚠️ 依赖里带 `records`：得等格子按数据摆好再滚，否则量出来的是空的、滚了个寂寞。
   */
  useEffect(() => {
    const root = reportRef.current;
    if (!root) {
      return;
    }
    root.querySelectorAll('.vital-grid').forEach((grid) => {
      if (grid.scrollWidth > grid.clientWidth + 1) {
        grid.scrollLeft = grid.scrollWidth;
      }
    });
  }, [records, loading]);

  const resetForm = () => {
    setSystolic('');
    setDiastolic('');
    setPulse('');
    setGlucose('');
    setTiming('');
  };

  const openDialog = (kind) => {
    resetForm();
    setDialog(kind);
  };

  const submit = async () => {
    const isBp = dialog === 'bp';
    if (isBp && (!systolic || !diastolic)) {
      showToast('高压和低压都要填上');
      return;
    }
    if (!isBp && !glucose) {
      showToast('血糖值要填上');
      return;
    }

    setSubmitting(true);
    try {
      const body = isBp
        ? {
            signType: 'blood_pressure',
            systolic: Number(systolic),
            diastolic: Number(diastolic),
            pulse: pulse ? Number(pulse) : null,
            source: 'manual',
          }
        : {
            signType: 'blood_sugar',
            glucose: Number(glucose),
            timing: timing || null,
            source: 'manual',
          };

      const res = await fetch('/api/v1/vital/records', {
        method: 'POST',
        headers: authHeaders(),
        body: JSON.stringify(body),
      });
      const data = await res.json();
      const outcome = data.data;

      if (!outcome || !outcome.success) {
        // 后端拒绝只有一种原因：数字不全。它会把该问的话放在 message 里
        showToast((outcome && outcome.message) || '这次没记住，您再试一次');
        return;
      }

      // 后端已经把该说的话组织好了（复述 + 结论 + 建议），页面照说 —— 不自己拼
      showToast(outcome.message);
      setDialog(null);
      resetForm();
      await load();
    } catch (e) {
      showToast('这次没记住，您再试一次');
    } finally {
      setSubmitting(false);
    }
  };

  /** 取「给医生看」那段小结文本；取不到返回 null（怎么提示交给调用方） */
  const fetchDoctorSummaryText = async () => {
    try {
      const res = await fetch('/api/v1/vital/doctor-summary?days=7', { headers: authHeaders() });
      const data = await res.json();
      return data.data && data.data.text ? data.data.text : null;
    } catch (e) {
      return null;
    }
  };

  const openDoctorSummary = async () => {
    const text = await fetchDoctorSummaryText();
    if (text) {
      setSummaryText(text);
    } else {
      showToast('小结没生成出来，您稍后再试');
    }
  };

  /**
   * 把小结复制到剪贴板（与冲突检测页那颗「📋 复制文本」同一件事）。
   *
   * ⚠️ 文本要先取一次：小结不在页面上，得去后端拿；弹窗正开着就直接用弹窗里那份，
   *    免得同一段话取两遍。
   * ⚠️ `navigator.clipboard` **只在安全上下文（https 或 localhost）里存在** ——
   *    老人端要是用局域网 http 打开，这个对象直接是 undefined，点了既不复制也不报错，
   *    老人只会以为"这按钮坏了"。所以留一条老办法（execCommand）兜底，
   *    两条都失败了才开口说没成。
   */
  const copySummary = async () => {
    const text = summaryText || (await fetchDoctorSummaryText());
    if (!text) {
      showToast('小结没生成出来，您稍后再试');
      return;
    }
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(text);
      } else {
        const holder = document.createElement('textarea');
        holder.value = text;
        holder.style.position = 'fixed';
        holder.style.opacity = '0';
        document.body.appendChild(holder);
        holder.select();
        document.execCommand('copy');
        document.body.removeChild(holder);
      }
      showToast('复制好了，您粘到微信里发给医生就行', 'success');
    } catch (e) {
      showToast('没复制上，您再试一次');
    }
  };

  /**
   * 把这周的记录拍成一张图存下来（与冲突检测页的「📷 截图报告」同一个做法）。
   *
   * ⚠️ 拍之前先把这一块**撑到固定宽度**：手机上的 7 格是横滑的，照着屏幕宽度拍，
   *    图上只剩看得见的那三格 —— 而这张图恰恰是要拿给医生看**整周**的。
   *    撑宽只存在于 html2canvas 取景的那一瞬间，拍完立刻撤掉（见 CSS 的 `.is-capturing`）。
   *
   * ⚠️ 必须传 windowWidth：元素被撑到 880px 之后已经超出视口，不给这个值，
   *    html2canvas 会按视口宽度把那半截裁掉 —— 等于白撑。
   */
  const captureReport = async () => {
    const node = reportRef.current;
    if (!node) {
      return;
    }
    setCapturing(true);
    node.classList.add('is-capturing');
    try {
      // 等一帧，让撑宽之后的布局落定再拍
      await new Promise((resolve) => setTimeout(resolve, 120));
      const canvas = await html2canvas(node, {
        backgroundColor: '#ffffff',
        scale: 2,
        useCORS: true,
        windowWidth: 920,
        windowHeight: node.scrollHeight + 80,
      });
      const link = document.createElement('a');
      const dateStr = new Date().toLocaleDateString('zh-CN').replace(/\//g, '-');
      link.download = `健康记录_${dateStr}.png`;
      link.href = canvas.toDataURL('image/png');
      link.click();
      showToast('图已经存下来了', 'success');
    } catch (e) {
      showToast('图没生成出来，您再试一次');
    } finally {
      node.classList.remove('is-capturing');
      setCapturing(false);
    }
  };

  // ────────────────────────── 渲染 ──────────────────────────

  const days = recentDays(DAYS_ON_SCREEN);
  const todayKey = ymd(days[days.length - 1]);

  // recordDate → { blood_pressure: 行, blood_sugar: 行 }
  // 一天一格靠的就是后端下发的 recordDate（同一天同类型只有一行，正是那个唯一键）
  const byDay = {};
  records.forEach((r) => {
    if (!r.recordDate) {
      return;
    }
    if (!byDay[r.recordDate]) {
      byDay[r.recordDate] = {};
    }
    byDay[r.recordDate][r.signType] = r;
  });

  const hasAnyRecord = records.length > 0;

  /**
   * 一组（血压组或血糖组）—— 外层是分组块，里面是 7 个格子。
   *
   * ⚠️ 为什么外面套一层而不再各自铺在卡片上：卡片是白的，格子直接铺上去
   *    两行会糊成一片，老人分不清哪行是血压哪行是血糖。见 App.css 的 .vital-group。
   *
   * @param signType 后端用的类型码（blood_pressure / blood_sugar）
   * @param icon     组标题前的图标
   * @param label    组标题（用后端下发的 signTypeLabel，不另起一套说法）
   */
  const renderGroup = (signType, icon, label) => (
    <div className="vital-group" key={signType}>
      <div className="vital-section-label">
        <span aria-hidden="true">{icon}</span>
        {label}
      </div>
      <div className="vital-grid">
        {days.map((d) => {
          const key = ymd(d);
          const isToday = key === todayKey;
          const entry = (byDay[key] || {})[signType];
          // 档次一律用后端下发的字符串（normal / high / low / critical），
          // 前端只做"这个名字对应哪个 CSS 类"，不参与判定
          const level = entry && entry.level ? entry.level : 'normal';
          const classes = ['vital-day-cell'];
          if (isToday) classes.push('is-today');
          if (!entry) classes.push('is-empty');
          return (
            <div
              key={`${signType}_${key}`}
              className={classes.join(' ')}
              aria-label={
                entry
                  ? `${d.getMonth() + 1}月${d.getDate()}日 ${label} ${entry.reading} ${entry.levelLabel}`
                  : `${d.getMonth() + 1}月${d.getDate()}日 ${label} 没有记录`
              }
            >
              <div className="vital-day-cell__weekday">周{WEEKDAY_CHARS[d.getDay()]}</div>
              <div className="vital-day-cell__num">{d.getDate()}</div>
              <div className={`vital-day-cell__value${entry ? '' : ' is-empty'}`}>
                {entry ? entry.reading : '—'}
              </div>
              {entry && (
                <div className={`vital-day-cell__status is-${level}`}>
                  <span className={`vital-dot is-${level}`} aria-hidden="true" />
                  {entry.levelLabel}
                </div>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );

  const dialogTitle = dialog === 'bp' ? '🩺 记血压' : '🩸 记血糖';

  const numberInput = (value, setValue, placeholder) => (
    <input
      type="text"
      inputMode="numeric"
      pattern="[0-9]*"
      className="text-input vital-num-input"
      value={value}
      onChange={(e) => setValue(e.target.value.replace(/[^0-9.]/g, ''))}
      placeholder={placeholder}
    />
  );

  return (
    <div className="card">
      <h2 className="card-title">
        <span className="card-title-icon">🩺</span>
        健康记录
      </h2>

      {/* ── ① 录入：两颗大按钮（老人第一眼要看见的两个动作）──
          用项目统一的 .btn + .btn-group，不再自己调颜色和圆角 */}
      <div className="btn-group" style={{ marginTop: 0, marginBottom: 28 }}>
        <button
          type="button"
          className="btn btn-primary btn-large"
          style={{ flex: 1 }}
          onClick={() => openDialog('bp')}
          data-spot="health"
        >
          ＋ 记血压
        </button>
        <button
          type="button"
          className="btn btn-secondary btn-large"
          style={{ flex: 1 }}
          onClick={() => openDialog('sugar')}
        >
          ＋ 记血糖
        </button>
      </div>

      {loading && (
        <div style={{ textAlign: 'center', padding: '40px' }}>
          <div className="loading-spinner-container" style={{ margin: '0 auto 16px' }}>
            <div className="loading-spinner"></div>
          </div>
          <p style={{ fontSize: 18, color: 'var(--text-light)' }}>正在读…</p>
        </div>
      )}

      {/* ── ② 一格一天：血压一组、血糖一组（照用药日历的排法）── */}
      {!loading && !hasAnyRecord && (
        <div className="safe-display">
          <span className="shield-icon">📋</span>
          <h3 className="safe-title">还没有记录</h3>
          <p className="safe-subtitle">
            量完血压血糖，点上面那两颗按钮记一笔，
            下次看医生就能把这一周的情况拿出来了。
          </p>
        </div>
      )}

      {/* ── ②③ 记录区：两行格子 + 今日小结。
             这一整块就是「截图报告」拍下来的范围（ref 挂在这），
             录入按钮和下面那颗截图按钮本身**不进图** —— 图上只留医生要看的东西 ── */}
      {!loading && hasAnyRecord && (
        <div className="vital-report" ref={reportRef}>
          {renderGroup('blood_pressure', SIGN_ICONS.blood_pressure, '血压')}
          {renderGroup('blood_sugar', SIGN_ICONS.blood_sugar, '血糖')}

          {/* 今日小结：外框直接套冲突检测那套 .warning-box，按等级换色；
              文字全部来自后端，与 AI 口播是同一份 */}
          {analyses.length > 0 && (
            <div style={{ marginTop: 28 }}>
              {analyses.map((a) => {
                const level = a.level || 'normal';
                const icon = SIGN_ICONS[a.signType] || '🩺';
                return (
                  <div key={a.signType} className={`warning-box vital-summary is-${level}`}>
                    <h4 className="warning-title">
                      <span aria-hidden="true">{icon}</span>
                      {a.signTypeLabel}小结
                    </h4>
                    <p className="vital-summary__latest">
                      {a.latestText}　{a.summary}
                    </p>
                    <p className="warning-text">{a.advice}</p>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* ── ④ 带走：看整段小结 / 存一张图 / 复制一段
             （三颗与冲突检测那排同级同尺寸；「给医生看」用 📄，
               把 📋 让给「复制文本」—— 冲突检测那边的复制也是 📋，两个一样就分不清了）── */}
      {hasAnyRecord && (
        <div className="btn-group" style={{ marginTop: 28 }}>
          <button
            type="button"
            className="btn btn-primary btn-large"
            style={{ flex: 1 }}
            onClick={openDoctorSummary}
          >
            📄 给医生看
          </button>
          <button
            type="button"
            className="btn btn-primary btn-large"
            style={{ flex: 1 }}
            onClick={captureReport}
            disabled={capturing}
          >
            {capturing ? '📷 正在生成…' : '📷 截图报告'}
          </button>
          <button
            type="button"
            className="btn btn-primary btn-large"
            style={{ flex: 1 }}
            onClick={copySummary}
          >
            📋 复制文本
          </button>
        </div>
      )}

      {/* ── 录入弹窗：用项目统一的 .modal-* 结构 ── */}
      {dialog && (
        <div className="modal-overlay" onClick={() => setDialog(null)}>
          <div className="modal-content" onClick={(e) => e.stopPropagation()}>
            <div className="modal-header">
              <h3 className="modal-title">{dialogTitle}</h3>
              <button
                type="button"
                className="modal-close-btn"
                onClick={() => setDialog(null)}
                aria-label="关掉"
              >
                ×
              </button>
            </div>

            <div className="modal-body">
              {dialog === 'bp' ? (
                <>
                  <div className="input-section" style={{ marginBottom: 20 }}>
                    <label className="input-label">高压（收缩压）</label>
                    {numberInput(systolic, setSystolic, '比如 150')}
                  </div>
                  <div className="input-section" style={{ marginBottom: 20 }}>
                    <label className="input-label">低压（舒张压）</label>
                    {numberInput(diastolic, setDiastolic, '比如 95')}
                  </div>
                  <div className="input-section" style={{ marginBottom: 0 }}>
                    <label className="input-label">脉搏（可以不填）</label>
                    {numberInput(pulse, setPulse, '比如 76')}
                  </div>
                </>
              ) : (
                <>
                  <div className="input-section" style={{ marginBottom: 20 }}>
                    <label className="input-label">血糖值（mmol/L）</label>
                    {numberInput(glucose, setGlucose, '比如 7.2')}
                  </div>
                  <div className="input-section" style={{ marginBottom: 0 }}>
                    <label className="input-label">是饭前还是饭后？</label>
                    <div className="vital-choice-row">
                      {[
                        { value: 'fasting', label: '空腹' },
                        { value: 'after_meal', label: '饭后' },
                      ].map((opt) => (
                        <button
                          key={opt.value}
                          type="button"
                          className={`vital-choice${timing === opt.value ? ' is-active' : ''}`}
                          onClick={() => setTiming(opt.value)}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>
                  </div>
                </>
              )}
            </div>

            <div className="modal-footer">
              <button type="button" className="btn btn-secondary" onClick={() => setDialog(null)}>
                不记了
              </button>
              <button
                type="button"
                className="btn btn-success"
                onClick={submit}
                disabled={submitting}
              >
                {submitting ? '正在记…' : '记下来'}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* ── 给医生看：整段纯文本，原样显示（不做任何加工）── */}
      {summaryText && (
        <div className="modal-overlay" onClick={() => setSummaryText(null)}>
          <div
            className="modal-content"
            style={{ maxWidth: 720 }}
            onClick={(e) => e.stopPropagation()}
          >
            <div className="modal-header">
              <h3 className="modal-title">📄 给医生看</h3>
              <button
                type="button"
                className="modal-close-btn"
                onClick={() => setSummaryText(null)}
                aria-label="关掉"
              >
                ×
              </button>
            </div>

            <div className="modal-body">
              {/* 大字号等宽，方便医生一眼扫、也方便老人直接截图 */}
              <pre
                style={{
                  margin: 0,
                  padding: 20,
                  background: 'var(--cream-white)',
                  border: '1px solid #E5DFD5',
                  borderRadius: 'var(--radius-small)',
                  fontSize: 19,
                  lineHeight: 1.9,
                  whiteSpace: 'pre-wrap',
                  wordBreak: 'break-word',
                  fontFamily: 'inherit',
                  color: 'var(--text-dark)',
                }}
              >
                {summaryText}
              </pre>
            </div>

            <div className="modal-footer">
              <button
                type="button"
                className="btn btn-secondary"
                onClick={() => setSummaryText(null)}
              >
                关掉
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

export default HealthRecordTab;
