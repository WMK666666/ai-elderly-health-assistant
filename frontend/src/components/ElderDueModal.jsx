import React, { useEffect, useRef } from 'react';
import { repeatLabel, repeatNextHint, repeatSpeechTail } from '../utils/reminderRepeat';

/**
 * 老人端**唯一**的到点提醒窗：把「此刻该做的事」一次列全。
 * <p>
 * <b>为什么只有一个窗</b>：到点这件事本来有两个来源——药箱里的药（用药计划，按早/中/晚/睡前四个时段）
 * 和「配好的一包」这类定时提醒（老人说的「每天晚饭后一包」）。它们各自弹各自的窗，
 * 而两条链路的播报又共用同一个音频出口（{@code speak()} 一进来就 {@code stopSpeaking()}），
 * 于是同一时刻两段话会互相打断——后一句把前一句掐掉，谁留下看时序。
 * 老人多半没在看屏，被掐掉的那半句就是真没听到。
 * <p>
 * 更要紧的是：他分不清「有时一个窗、有时两个窗」。同一条「晚饭后一包」，
 * 会视今天药箱里有没有晚上的药而长成两个样子——这比少念一句更坏，
 * 因为他会以为自己看错了。
 * <p>
 * <b>为什么不做「同一时段」的时间比对</b>：这两个来源各自都已经是的「此刻该处理」——
 * 用药侧是正在到点的计划，提醒侧是 {@code /due} 查出来的、到点还没处理的。
 * 谁都不需要再跟谁对时间，直接并起来就是答案。
 * 靠「±N 分钟算同一时段」这类容差来归并，等于凭空造一个阈值出来：
 * 差一分钟就分成两个窗，而那正是最不该分的时候。
 * <p>
 * <b>销账各走各的</b>：用药行走 {@code planId}（{@code onDonePlan}），
 * 提醒行走 {@code /reminders/{id}/done}（{@code onDoneReminder}）——
 * 两条链路的账在数据库里本来就是分开的，这个窗没有权利把它们并成一笔。
 */

/**
 * 吃药的事<b>过了这顿</b>（T+15 及以后）时，对老人说的那一句（少爷 2026-09-24 定稿）。
 * <p>
 * <b>⚠️ 这是第二份照抄</b>：真源是后端 {@code DoseTimeline.PAST_DOSE_WINDOW_REPLY}，
 * 语音销账（{@code VoiceCommandService}）、老人端「我完成了」按钮
 * （{@code ElderReminderController}）、用药日历那一行（{@code PlanServiceImpl}）
 * 说的都是它。JS 引不到那个 Java 常量，<b>改一处必须改两处</b>——
 * 同一个处境说两句不同的话，老人会以为是两件不同的事。
 * <p>
 * 它替代的是原来那句「想起来了随时可以补上」：那句话许的是一个<b>按不动的承诺</b>——
 * 这一档已经不许老人自己记了（后端会拒），他照着话去找按钮却找不到，比不写还让他慌。
 */
export const PAST_DOSE_REPLY = '这顿药已经过了时候啦，请和家属确定';

/**
 * 阶段视觉配置。四档来自后端 {{@code reminderStage}}：
 * pre_remind(T-10min) → due_now(到时) → remind_again(T+10min) → notify_family(T+15min，已通知家属)。
 * 标题与副标题两处都要念出来，所以措辞按「老人听得懂」写，不是给管理员看的状态名。
 * <p>
 * <b>2026-09-23 改了两处</b>：提前量 15→10；新增 {@code remind_again} 一档
 * （T+10 再提醒一声）。这一档从前根本没有位置 —— 到点后 10 分钟就被
 * 判成超时、那一行在接口里已经变成"漏服"，于是「再次提醒」永远轮不到。
 * <p>
 * {@code overdue} 是<b>历史档</b>（当年"超时提醒"已并入通知家属），留在这里只为
 * 老数据不显示成空白；它与 {@code due_now} 同一级别。
 */
const STAGE = {
  pre_remind: {
    headerBg: 'linear-gradient(135deg, #42A5F5 0%, #1E88E5 100%)',
    icon: '🔔',
    title: '即将到服药时间',
    subtitle: '以下几项 10 分钟后到时间，请先准备一下',
    cardBg: '#E3F2FD',
    cardBorder: '#42A5F5',
    tagBg: '#E3F2FD',
    tagColor: '#1565C0',
    tagText: '提前提醒',
  },
  due_now: {
    headerBg: 'linear-gradient(135deg, #FF9800 0%, #F57C00 100%)',
    icon: '⏰',
    title: '该服药了',
    subtitle: '以下项目已到时间，请及时服用',
    cardBg: '#FFF3E0',
    cardBorder: '#FF9800',
    tagBg: '#FFF3E0',
    tagColor: '#E65100',
    tagText: '到时提醒',
  },
  overdue: {
    headerBg: 'linear-gradient(135deg, #EF5350 0%, #C62828 100%)',
    icon: '⚠️',
    title: '服药超时提醒',
    subtitle: '以下药物已超时未服用，请尽快服药！',
    cardBg: '#FFEBEE',
    cardBorder: '#EF5350',
    tagBg: '#FFEBEE',
    tagColor: '#C62828',
    tagText: '超时提醒',
  },
  remind_again: {
    headerBg: 'linear-gradient(135deg, #FB8C00 0%, #E65100 100%)',
    icon: '🔔',
    title: '再次提醒您服药',
    // 只陈述事实（"还没有记录"），不写"您还没吃""怎么还没吃"——
    // 这一声响起时他可能正在厨房倒水，被质问一句会觉得自己被盯着
    subtitle: '以下几项还没有记录，方便的话现在就完成吧',
    cardBg: '#FFF3E0',
    cardBorder: '#FB8C00',
    tagBg: '#FFE0B2',
    tagColor: '#E65100',
    tagText: '再次提醒',
  },
  notify_family: {
    headerBg: 'linear-gradient(135deg, #B71C1C 0%, #7F0000 100%)',
    icon: '🚨',
    title: '已通知家属',
    // 2026-09-24 少爷定了新口径：这一档<b>不再让老人自己补记</b> ——
    // 过了这顿（T+15）就归家属那条路：通知家属 → 家属跟老人核实 → 家属端确认补服。
    // 所以原来那句「想起来了随时可以补上」必须去掉：它许的是一个按不动的承诺，
    // 老人照着这句话去找按钮却找不到，比不写还让他慌。
    // 换上的 PAST_DOSE_REPLY 是少爷当天的定稿 ——
    // 语音那条路、老人端「我完成了」按钮、用药日历那一行说的是同一句话
    subtitle: PAST_DOSE_REPLY,
    cardBg: '#FFEBEE',
    cardBorder: '#B71C1C',
    tagBg: '#FFCDD2',
    tagColor: '#B71C1C',
    tagText: '已通知家属',
  },
};

/**
 * 档位高低，与后端 {@code ReminderStage.rank()} 一一对应：
 * overdue 与 due_now 同档（它只是老数据里的历史值），remind_again 在它俩之上。
 */
const STAGE_ORDER = ['pre_remind', 'due_now', 'overdue', 'remind_again', 'notify_family'];

/** 一组项里最要紧的那一档；都没有 stage 时返回 null */
const topStage = (items) => {
  let highest = null;
  let idx = -1;
  items.forEach((it) => {
    const i = STAGE_ORDER.indexOf(it.stage);
    if (i > idx) { idx = i; highest = it.stage; }
  });
  return highest;
};

/**
 * 过期 / 缺药行的视觉配置。
 * <p>
 * 刻意<b>不用</b> {@link STAGE} 里那套「提前/到时/超时」：那三档说的是"吃药这件事晚了多久"，
 * 而这两类说的是"药本身出了问题"，跟时点无关。混用会让老人以为"这盒药我还没吃"。
 * <p>
 * 过期用红、缺药用黄：过期是<b>现在就不能吃了</b>（要动手扔掉），
 * 缺药是<b>还够吃几天</b>（要出门买），急迫程度不一样。
 */
const ALERT_STYLE = {
  expired: {
    cardBg: '#FFEBEE',
    cardBorder: '#EF5350',
    tagBg: '#FFCDD2',
    tagColor: '#B71C1C',
    tagText: '已过期',
  },
  shortage: {
    cardBg: '#FFF8E1',
    cardBorder: '#FFB300',
    tagBg: '#FFECB3',
    tagColor: '#8D6E00',
    tagText: '快吃完了',
  },
};

/**
 * 整个窗的头部取「最要紧的那一档」。
 * <p>
 * 窗里可能同时有提前提醒和超时未服的药。头部若按第一条来定，
 * 老人可能把一条已经超时的药当成「还早」——取最高档只会更保守，不会更松。
 */
const headFor = (items) => {
  // 用药项：谁最要紧就用谁的档（同档时取先出现的）
  const planStage = topStage(items.filter(it => it.kind === 'plan'));
  if (planStage && STAGE[planStage]) {
    return Object.assign({}, STAGE[planStage], { follow: false });
  }

  // 没有用药项、但有过期/缺药：头部按"药箱里有事要办"来说。
  // 不能沿用「该服药了」——这里没有一样是要他现在吞下去的，
  // 说成服药他会去翻药吃。
  const alerts = items.filter(it => it.kind === 'alert');
  if (alerts.length > 0) {
    const hasExpired = alerts.some(it => it.alertType === 'expired');
    return {
      headerBg: hasExpired
        ? 'linear-gradient(135deg, #EF5350 0%, #C62828 100%)'
        : 'linear-gradient(135deg, #FFB300 0%, #F57C00 100%)',
      icon: hasExpired ? '⚠️' : '🛒',
      title: hasExpired ? '有药过期了' : '有药快吃完了',
      subtitle: hasExpired
        ? '下面这些药不能再吃了，请及时扔掉'
        : '下面这些药快不够了，请提前买新的',
      follow: false,
    };
  }

  // 窗里只有定时提醒（「每天晚饭后一包」「下午三点复诊」这类）。
  // 这里不能沿用「该服药了」——老人说的「喝水」「复诊」不是药，
  // 标题说成用药会让他以为自己漏吃了什么。
  //
  // 提醒这侧的四声与用药侧同源（后端 DoseTimeline），但<b>措辞必须各写一份</b>：
  // 档位说的是"晚了多久"，而「服药」两个字只对药准确。
  const reminders = items.filter(it => it.kind === 'reminder');
  if (reminders.length > 0) {
    const top = topStage(reminders);
    const hasDrug = reminders.some(it => it.drugName);

    // T+15 超时未完成（已经通知过家属）
    if (top === 'notify_family') {
      // 这一档底下其实是两种事，说法必须分开：
      //   · 吃药的事过了这顿 → 归家属那条路，<b>老人端已经不给记了</b>（后端也会拒），
      //     照旧说「想起来了随时可以补上」就是许一个按不动的承诺；
      //   · 「复诊」「喝水」只是晚了一点 → 照样能点完成，那句话仍然算数。
      // 拿前者那句话说后者，等于告诉他一件没发生的事（"这顿药已经过了时候"）。
      const hasOverdueDose = reminders.some(
        (it) => it.stage === 'notify_family' && it.medicationKind);
      return {
        headerBg: STAGE.notify_family.headerBg,
        icon: '🚨',
        title: '已通知家属',
        subtitle: hasOverdueDose
          ? PAST_DOSE_REPLY
          : '以下几项到点了还没完成，已经跟您的家属说了一声；想起来了随时可以补上',
        follow: false,
        // 播报要单独一句：把「已通知家属」当标题念出来（"已通知家属！您有以下项目需要完成…"）
        // 听着像公文，而且是他最不需要听的那半句 —— 该说的是"还没做、但随时还来得及"
        notifyOverdue: true,
      };
    }

    // T+10 再提醒一声（老数据里的 overdue 同档）。措辞按"尊重老人"写，
    // 不写「怎么还没完成」——他可能正忙着，被质问一句会觉得自己被盯着
    if (top === 'remind_again' || top === 'overdue') {
      return {
        headerBg: STAGE.remind_again.headerBg,
        icon: '🔔',
        title: hasDrug ? '再次提醒您服药' : '再提醒您一次',
        subtitle: '刚才提醒过，以下几项还没有记录',
        follow: true,
      };
    }

    // T-10 提前打个招呼
    if (top === 'pre_remind') {
      return {
        headerBg: STAGE.pre_remind.headerBg,
        icon: '🔔',
        title: hasDrug ? '快到服药时间了' : '快到时间了',
        subtitle: '以下几项 10 分钟后到时间，请先准备一下',
        follow: false,
      };
    }

    // T 到点（以及后端没给档位时）
    return {
      headerBg: STAGE.due_now.headerBg,
      icon: hasDrug ? '💊' : '⏰',
      title: hasDrug ? '用药提醒' : '定时提醒',
      subtitle: '下面这些事到时间了',
      follow: false,
    };
  }

  // 兜底：只剩些认不出类型的行，不要抛，按"到时提醒"画出来总比白屏强
  return Object.assign({}, STAGE.due_now, { follow: false });
};

/**
 * 点「我已完成」之后念的那一句。
 * <p>
 * 每天提醒不能和一次性共用「好，已经记下了」：这么说老人会以为这件事到此为止，
 * 第二天准点再响他会觉得系统在乱响。反过来，末次那天若说「明天这个时候还会提醒您」，
 * 那是明着说错。
 */
export const reminderDoneReply = (item) => {
  if (!item || item.kind !== 'reminder') return '好，已经记下了。';
  return repeatNextHint(item);
};

/**
 * 到点这一句怎么念。
 * <p>
 * 刻意**一句念完**，不是一项念一句：老人听到的是「现在要吃这些东西」这一件事，
 * 分成几句不仅长，还会因为音频出口是同一个而互相掐断。
 * <p>
 * 项与项之间用「；」而不是「，」：药名里带「、」的不少（复方制剂尤其多），
 * 用顿号会把「A、B」这种一个药名读成两个药。
 * <p>
 * <b>过期/缺药为什么要念清药名</b>：老人多半不认字，屏幕上的「已过期」三个字对他没用，
 * 他得听见是<b>哪一盒</b>过期了才拿得对。念完还要请他回一句——
 * 因为这两类不像吃药那样点一下就完了：他要是不吭声，明天还得再念。
 */
export const buildDueSpeech = (items) => {
  if (!items || items.length === 0) return '';
  const parts = items.map(it => {
    if (it.kind === 'alert') {
      if (it.alertType === 'expired') {
        return it.drugNames && it.drugNames.length > 0
          ? `${it.drugNames.join('、')}已经过期，不能再吃了，请及时扔掉`
          : '有药已经过期，不能再吃了，请及时扔掉';
      }
      const days = it.remainingDays;
      const tail = days == null
        ? '快吃完了，请提前买新的'
        : (days <= 0 ? '今天就不够吃了，请尽快买新的' : `大约还够吃${days}天，请提前买新的`);
      return `${(it.drugNames || [it.name]).join('、')}${tail}`;
    }
    if (it.kind === 'plan') {
      const dosage = it.dosage ? `，用量${it.dosage}` : '';
      return `${it.time}的${it.name}${dosage}`;
    }
    return `${it.time}的${it.name}${repeatSpeechTail(it)}`;
  });
  const joined = parts.join('；');

  const head = headFor(items);
  const hasAlert = items.some(it => it.kind === 'alert');
  const hasPlan = items.some(it => it.kind === 'plan');
  // 有药要处理时，末尾必须请他回一句话：老人不认字，屏幕上那个「我知道了」按钮
  // 他要是不敢点，这句提醒就白念了——收音这一句是他唯一的退路
  const ask = hasAlert ? '听清了跟我说一声「我知道了」。' : '';
  if (head.notifyOverdue) {
    // 过了这顿的吃药提醒：那句「想起来了随时点一下就行」已经收回了 ——
    // 后端不给记、按钮也不在了，照着说等于让他去找一个不存在的按钮
    const lockedDose = items.some(
      (it) => it.kind === 'reminder' && it.overdue && it.medicationKind);
    const tail = lockedDose ? `${PAST_DOSE_REPLY}。` : '想起来了随时点一下就行。';
    return `有件事到点了还没有记录，我们已经跟您的家属说了一声。${joined}。${tail}`;
  }
  if (head.follow) {
    return `还要提醒您一下，${joined}。${ask || '完成了吗？'}`;
  }
  const verb = hasPlan ? '服用' : '完成';
  return `${head.title}！您有以下项目需要${verb}：${joined}。请及时${verb}。${ask}`;
};

/**
 * 没人动它就自己收起窗的时限。
 * <p>
 * <b>为什么要有这条</b>：老人在这个岁数上，遇到一个整屏的窗、上面全是按钮，
 * 很可能既不点按钮也不关窗——他不是在犹豫，是不会操作。窗一直占着屏幕，
 * 他就什么都没法做了。所以到点后一分钟没人动，窗自己让开。
 * <p>
 * <b>自动收起 ≠ 他已经吃药了</b>：只关窗，不标记已服、不记「已知晓」，
 * 那几件事仍是待处理，后端过一会儿还会再催一次。
 * <p>
 * <b>也绝不碰语音</b>：老人的耳朵可能还在听播报，屏幕收起不能把他正在听的话掐掉。
 * 所以这里只做「让开屏幕」一件事，念不念由播报自己决定。
 */
const AUTO_CLOSE_MS = 60 * 1000;

const ElderDueModal = ({ items = [], busyKey = null, onDonePlan, onDoneReminder, onAckAlert, onAckAll, onClose }) => {
  const hasItems = Array.isArray(items) && items.length > 0;

  /**
   * 内容指纹：只认「窗里现在摆着哪几项」，刻意不含 {@code overdueMinutes}。
   * <p>
   * 超时分钟数每分钟都在涨，把它算进来等于每分钟重置一次计时，窗就永远关不上了。
   * 反过来，清单真的变了（老人点掉一项、或新到点一项）就该重新计时——
   * 他刚做了操作，这一分钟得重新给。
   * <p>
   * 键构成见 App.js 的 duePlanItems / dueReminderItems：
   * 用药项带阶段、提醒项带 remindAt 与阶段，所以指纹变化恰好就是「内容真变了」——
   * 同一档里超时分钟数在涨不会算变化，阶段一升（比如 到点 → 再次提醒 → 已通知家属）才算。
   */
  const fingerprint = hasItems ? items.map((it) => it.key).join('|') : '';

  /** 关窗回调放进 ref：写进依赖会让每次渲染都重新计时（父组件每渲染都新建这个函数），窗就关不上 */
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  // 弹窗期间禁止背后页面滚动，避免老人误滑把弹窗带走
  useEffect(() => {
    if (!hasItems) return undefined;
    document.body.style.overflow = 'hidden';
    // 让麦克风与语音面板浮到遮罩之上（见 App.css 里的 body.due-open）——
    // 不会点屏上按钮的老人，唯一会用的就是那颗麦克风，不能被窗盖住
    document.body.classList.add('due-open');
    return () => {
      document.body.style.overflow = 'auto';
      document.body.classList.remove('due-open');
    };
  }, [hasItems]);

  // 一分钟没人动就自己让开屏幕（只让开，不改任何状态、不停语音）
  useEffect(() => {
    if (!hasItems) return undefined;
    const timer = setTimeout(() => onCloseRef.current?.(), AUTO_CLOSE_MS);
    return () => clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fingerprint, hasItems]);

  if (!hasItems) {
    return null;
  }

  const head = headFor(items);
  const hasAlertRows = items.some((it) => it.kind === 'alert');
  // 这一窗里还剩不剩「能点的按钮」：过了这顿的吃药提醒是不给按钮的（见上面 lockedDose），
  // 所以窗里完全可能一条带按钮的行都没有。那时脚注还写「逐项点右边的按钮标记」，
  // 就是在许一个按不动的承诺——老人照着去找按钮却找不到，比不写还让他慌
  // （少爷 2026-09-25 点出：脚注与实际对不上）。
  const hasButtonRow = items.some(
    (it) => !(it.kind === 'reminder' && it.overdue && it.medicationKind));

  return (
    <div className="due-overlay" role="dialog" aria-modal="true" aria-label={head.title}>
      <div className="due-card">
        <div className={`due-head${head.follow ? ' due-head--follow' : ''}`} style={{ background: head.headerBg }}>
          <span className="due-head-icon" aria-hidden="true">{head.icon}</span>
          <div className="due-head-text">
            <p className="due-head-title">{head.title}</p>
            <p className="due-head-sub">{head.subtitle}</p>
          </div>
          <button type="button" className="due-head-close" onClick={() => onClose && onClose()} aria-label="关闭">×</button>
        </div>

        <div className="due-list">
          {items.map((it) => {
            const busy = busyKey === it.key;
            // 用药项一定有档位（App.js 的 duePlanItems 保证），提醒项的档位由后端给，
            // 老包/老数据可能没有——那种情况不给角标，好过贴一个猜出来的档
            const stageCfg = it.kind === 'plan'
              ? (STAGE[it.stage] || STAGE.due_now)
              : (it.kind === 'reminder' ? (STAGE[it.stage] || null) : null);
            const alertCfg = it.kind === 'alert' ? (ALERT_STYLE[it.alertType] || ALERT_STYLE.shortage) : null;
            const cfg = stageCfg || alertCfg;
            // 按钮上的字按"这一行要做什么"写：吃药是「已服用」，
            // 而过期/缺药不是"做完了"，是"我知道了"——写「已处理」会让老人以为
            // 系统已经把过期药扔了、或者已经替他买好了
            const btnText = it.kind === 'plan' ? '已服用'
              : (it.kind === 'alert' ? '我知道了' : '我已完成');
            const onBtn = it.kind === 'plan' ? onDonePlan
              : (it.kind === 'alert' ? onAckAlert : onDoneReminder);
            // 过了这顿的吃药提醒：这一行不再给按钮（后端 markDone 同样会拒）——
            // 留一个灰按钮的话，老人按了没反应会以为系统坏了、越按越急，
            // 不如换一句他能听懂的话（与 App.js 时间轴那一行的处理同一个意思）
            const lockedDose = it.kind === 'reminder' && it.overdue && it.medicationKind;
            return (
              <div className="due-row" key={it.key}
                style={cfg ? { background: cfg.cardBg, borderColor: cfg.cardBorder } : undefined}>
                <div className="due-row-main">
                  <div className="due-row-line">
                    <span className="due-row-name">{it.name}</span>
                    {/* 「每天」角标：窗里只有「18:00」一个时间，没有它老人分不出
                        这条跟昨天那条是两件事还是同一件事——一次性的漏了就算了，
                        每天的漏了就是漏一次药，这两种他得能一眼分开 */}
                    {it.kind === 'reminder' && it.daily && (
                      <span className="due-badge due-badge--daily">{repeatLabel(it)}</span>
                    )}
                    {/* 「未完成」角标：只认 {@code overdue}（= 后端 stage=notify_family，到点 15 分钟还没记）。
                        刻意<b>不</b>认那个已删除的老标记 followUp（notifyCount>=2）：它说的是"催办发过了"，
                        而 T+10 那一声现在有自己的档位与角标「再次提醒」。
                        两个判据混用会让日历上写着「待提醒」的那一行在窗里挂个「未完成」——
                        实测撞到过（少爷 2026-09-23），同一条事在两处说法不一样，老人只会以为系统乱了 */}
                    {it.kind === 'reminder' && it.overdue && (
                      <span className="due-badge due-badge--follow">未完成</span>
                    )}
                    {cfg && (
                      <span className="due-badge"
                        style={{ background: cfg.tagBg, color: cfg.tagColor, borderColor: cfg.cardBorder }}>
                        {cfg.tagText}
                      </span>
                    )}
                    {/* 时间紧挨着角标，连起来读是「每天 18:00」。
                        放到下一行去，角标就只是"这条是每天的"，读不出是哪一刻的 */}
                    {it.time && <span className="due-row-time">{it.time}</span>}
                  </div>
                  {/* 第二行只放"有信息量"的东西。刻意不再重复一遍时间：
                      时间已经在上面紧挨着角标了，再说一次只会把行撑高、把真正要扫的东西挤散。
                      过期/缺药这一行的第二句就是它唯一要交代的事（扔掉 / 买新的），必须留下 */}
                  {it.dosage && <p className="due-row-meta">用量 {it.dosage}</p>}
                  {it.meta && <p className="due-row-meta due-row-meta--alert">{it.meta}</p>}
                  {it.overdueMinutes > 0 && (
                    <p className="due-row-overdue" style={stageCfg ? { color: stageCfg.tagColor } : undefined}>
                      ⚠️ 已超时 {it.overdueMinutes >= 60
                        ? `${(it.overdueMinutes / 60).toFixed(1)} 小时`
                        : `${it.overdueMinutes} 分钟`}
                    </p>
                  )}
                </div>
                {lockedDose ? (
                  <p className="due-row-locked">{PAST_DOSE_REPLY}</p>
                ) : (
                  <button
                    type="button"
                    className={`due-row-btn${it.kind === 'alert' ? ' due-row-btn--alert' : ''}`}
                    style={alertCfg ? { background: alertCfg.tagColor } : undefined}
                    disabled={busyKey != null}
                    onClick={() => onBtn?.(it)}
                  >
                    {busy ? '正在记下…' : btnText}
                  </button>
                )}
              </div>
            );
          })}
        </div>

        {/* 「知道了」刻意做得低对比：它是"暂时不做"，不能让老人误以为这就是完成。
            点了只关窗、不改任何状态——那些事仍是待处理，后端过一会儿还会再催一次，
            不会因为点过这里就被丢掉。

            窗里有过期/缺药时它换一个意思：那两类不是"等一会儿再做"，而是"他得听见才算数"。
            所以这时点它要真的往后端记一笔「今天已知晓」——否则他点了、以为系统记住了，
            一刷新同一句又念一遍。吃药项不受影响：它只销过期与缺药这两类，
            绝不会顺手替你记成"吃过药了" */}
        <div className="due-foot">
          <p className="due-foot-hint">
            {/* 有按钮才说「点按钮」；一条都没有时不许这个承诺（见 hasButtonRow） */}
            {hasButtonRow && '逐项点右边的按钮标记；都标记完窗口会自己收起'}
            <span className="due-foot-hint-sub">一分钟没人操作，窗口也会自己让开（不算您吃过药了）</span>
          </p>
          <button
            type="button"
            className="due-btn-secondary"
            onClick={() => (hasAlertRows ? onAckAll : onClose)?.()}
          >
            知道了
          </button>
        </div>
      </div>
    </div>
  );
};

export default ElderDueModal;
