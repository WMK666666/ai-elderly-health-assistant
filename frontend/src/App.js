import React, { useState, useRef, useEffect, useMemo } from 'react';
import html2canvas from 'html2canvas';
import DOMPurify from 'dompurify';
import './App.css';
import AuthGate from './components/AuthGate';
import ProfileModal from './components/ProfileModal';
import ProfileEdit from './components/ProfileEdit';
import EmergencyContacts from './components/EmergencyContacts';
import MyGuardiansModal from './components/MyGuardiansModal';
import AddDrugModal from './components/AddDrugModal';
import EditDrugModal from './components/EditDrugModal';
import ConfirmDeleteModal from './components/ConfirmDeleteModal';
import ManualDrugSearch from './components/ManualDrugSearch';
import AddToPlanModal from './components/AddToPlanModal';
import ConfirmDrugModal from './components/ConfirmDrugModal';
import ElderDueModal, { buildDueSpeech, reminderDoneReply, PAST_DOSE_REPLY } from './components/ElderDueModal';
import DrugManagementTab from './components/DrugManagementTab';
import HealthRecordTab from './components/HealthRecordTab';
import DailyLessonCard from './components/DailyLessonCard';
import {
  setLessonFallbackSpeaker,
  setLessonAsker,
  speakLessonFromStartOrContinue,
  continueLessonReading,
  isLessonAwaitingContinue,
  stopLessonReading,
  interruptLessonReading,
} from './utils/lessonSpeech';
import RagAskCard from './components/RagAskCard';
import GuardianApp from './components/guardian/GuardianApp';
import ElderNotificationPanel from './components/ElderNotificationPanel';
import WeeklyReport from './components/WeeklyReport';
import EmergencyTab from './components/EmergencyTab';
import { useToast } from './components/Toast';
import FloatingMicButton from './components/FloatingMicButton';
import { clearAuth, getToken } from './utils/elderApi';
import { formatDateTime } from './utils/timeUtils';
import { matchConfirmAnswer } from './utils/confirmAnswer';
import { repeatLabel } from './utils/reminderRepeat';
import { useTTS } from './hooks/useTTS';
import RecognitionHistoryModal from './components/RecognitionHistoryModal';
import VoiceCommandPanel from './components/VoiceCommandPanel';
import SystemMonitor from './components/SystemMonitor';

/**
 * 开发者监控页的路径。只认 /system 与 /system/，别的一律走正常应用流程。
 * 用正则而不是 startsWith('/system')：不然以后加个 /system-settings 也会被误吞。
 */
const SYS_MONITOR_PATH = /^\/system\/?$/;

/**
 * 本地"纯跳页"关键词。
 * 这几句不涉及任何数据变更、也没有歧义，本地直接跳比走一趟后端快得多（省一次网络往返 + 不占限流额度）。
 * 但必须收紧：以前裸「药箱」「管理」就跳页，导致老人说「药箱里有什么药」被当场吞掉、
 * 永远得不到答案，还以为是语音坏了。现在只认"整句就是在说导航"（见 matchNavCommand）。
 */
const NAV_COMMANDS = [
  { keywords: ['首页', '主页', '回到首页', '回家'], tab: 'home', label: '首页' },
  { keywords: ['识别药品', '拍照识别', '拍药盒'], tab: 'upload', label: '识别药品' },
  { keywords: ['用药说明书', '说明书'], tab: 'explanation', label: '用药说明' },
  { keywords: ['冲突检测', '药物冲突'], tab: 'conflict', label: '冲突检测' },
  { keywords: ['用药日历', '用药计划'], tab: 'calendar', label: '用药日历' },
  // 只加「健康记录」和带「记录」二字的说法。⚠️ 裸「血压」「血糖」不能加：
  // 「血压高」三个字里没有疑问词（疑问词表拦不住），老人说的可能是"身体不舒服"，
  // 却被当场翻页、一个问题都听不到 —— 和下面 drugs 那条是同一个坑。
  // 真要放开，得先想清楚怎么跟「血压高怎么办」「我血压多少」这些真问题分开。
  { keywords: ['健康记录', '血压记录', '血糖记录'], tab: 'health', label: '健康记录' },
  // 只加「药箱管理」这个全名。裸「药箱」不能加：「药箱里的药」五个字、
  // 又不含疑问词，会被当场当成跳页指令吞掉——正是上面那段注释踩过的坑
  { keywords: ['药箱管理'], tab: 'drugs', label: '药箱管理' },
  { keywords: ['紧急求助', '紧急助手', '救命'], tab: 'emergency', label: '紧急助手' },
];

/**
 * 跳页之后要亮出来的那个元素 —— 由<b>后端下发</b>（{@code data.spot}，真源是后端的
 * {@code AppModule}），前端这一侧只管照着它亮。
 * <p>
 * 从前前端自己存了一张「页面 → 元素」的表，等于同一个事实有两份真源：加一个新页面时
 * 漏改一处，表现就是"跳过去了但光圈不亮"，而且<b>不报错</b>（2026-09-26 查出）。
 * 现在只认后端给的那一个值。
 * <p>
 * 挑的是「进去之后他该按的那一个」，不是整页：不认字的老人被带到页面以后，
 * 光看着一屏东西还是不知道手往哪儿落，光圈才是真正告诉他按哪。
 * <p>
 * spot 为空（多数页面本来就没有唯一入口）、或元素还没渲染出来时<b>安静跳过</b>——
 * 只跳页、不指路也是正常的，不该因此报错打断播报。
 */
const SPOT_LIGHT_MS = 3200;

/** 给目标元素亮一圈光圈，几秒后自己灭 */
function flashSpot(spot) {
  if (!spot) return;
  const selector = '[data-spot="' + spot + '"]';
  // 页面刚切过去，新页面还没渲染出来——等一帧再找
  requestAnimationFrame(() => {
    const el = document.querySelector(selector);
    if (!el) return;
    el.classList.remove('spot-light');
    // 强制重排：连着两次跳同一个页面时，类名没变过动画就不会重播
    void el.offsetWidth;
    el.classList.add('spot-light');
    window.setTimeout(() => el.classList.remove('spot-light'), SPOT_LIGHT_MS);
  });
}

/**
 * 没听清时 AI 开口说的那一句。
 * <p>
 * <b>为什么不能只在屏幕上写「识别失败」</b>：这个系统的前提就是老人不识字、不看屏幕，
 * 屏幕上那行字对他等于不存在；他要的是<b>一声</b>"没听清"，
 * 才知道"刚才那下没成、得再说一遍"，而不是对着一个弹回去的按钮反复按到放弃。
 * <p>
 * 措辞刻意带上「您再说一遍好吗」这个下一步：只报"没听清"他会愣在那儿等系统接着说，
 * 得把该他做的事一并说掉。
 */
const ASR_FAIL_SPEECH = '不好意思，我没听清，您再说一遍好吗';

/** 疑问词：带了就是在问问题，绝不能当成跳页指令吞掉 */
const QUESTION_MARKERS = ['吗', '呢', '什么', '怎么', '为什么', '能不能', '可以吗', '多少', '哪', '几', '是不是', '有没有'];

/**
 * 声纹上的跳页匹配：短句 + 命中关键词 + 不含疑问词，三个条件都满足才算导航。
 */
function matchNavCommand(text) {
  const t = text.replace(/[。，,.！!？?、\s]/g, '');
  if (!t || t.length > 12) return null;
  if (QUESTION_MARKERS.some((m) => t.includes(m))) return null;
  return NAV_COMMANDS.find((c) => c.keywords.some((k) => t.includes(k))) || null;
}

/**
 * 一次服药 / 一件事的四声时间线 —— <b>后端 {@code com.example.backend.common.util.DoseTimeline}
 * 的同一份数字</b>（2026-09-23 少爷定案）。
 * <p>
 * T = 该服药/该做事的时刻（用药日历按四个固定钟点，定时提醒就是它自己的 remindAt）：
 * <pre>
 *   T-10  「即将到服药时间」   此刻起「我吃了」按钮才可点，再往前一概不许记（语音那头也拦）
 *   T     「该服药了」
 *   T+10  「再次提醒您服药」
 *   T+15  仍未记录 → 落漏服/未完成、通知家属，之后不再反复弹；这一顿改由家属确认补服（老人端不再自己补记）
 * </pre>
 * ⚠️ 浏览器 import 不到那个 Java 类，所以这里是<b>照抄的第二份</b>：改这四个数必须两处一起改，
 * 否则就会出现"日历显示漏服、弹窗还在催他吃药"这种自相矛盾（这一批改的正是这件事）。
 */
const PRE_REMIND_MINUTES = 10;
const RECORDABLE_BEFORE_MINUTES = 10;
const REMIND_AGAIN_AFTER_MINUTES = 10;
const OVERDUE_AFTER_MINUTES = 15;

/**
 * 把「HH:mm」变成当天的分钟数；格式不对时返回 null（不是 0：0 点是合法时刻）
 */
function minutesOfClock(time) {
  const m = String(time || '').match(/^(\d{1,2}):(\d{2})$/);
  if (!m) return null;
  return Number(m[1]) * 60 + Number(m[2]);
}

/** 现在几点（当天分钟数）。全页共用一处，免得每个判断各取一次 Date 而差出一分钟 */
function nowInMinutes() {
  const now = new Date();
  return now.getHours() * 60 + now.getMinutes();
}

/**
 * 还让老人自己记「我吃了」的那几档（少爷 2026-09-24 口径）。
 * <p>
 * 能记的只有"还在这顿里"的三档：提前提醒（T-10）、到点（T）、再次提醒（T+10）。
 * {@code overdue} 是历史档，前端一直把它与 due_now 同档处理（见 ElderDueModal 的 STAGE_ORDER），
 * 一并留着免得老数据上按钮变灰。
 * <p>
 * 到了「已通知家属」那一档就不给了：那一刻这顿已经走了补服那条路 —— 通知家属、
 * 家属跟老人核实、由家属端确认补服。老人自己再记，等于把"晚了几小时"写成"按时吃了"，
 * 而家属看到的服药率就成了假的（服药时间是医嘱的一部分）。
 */
const RECORDABLE_STAGES = ['pre_remind', 'due_now', 'overdue', 'remind_again'];

/**
 * 这一顿药此刻能不能记「我吃了」（按钮禁不禁用）。
 * <p>
 * 后端给了档位就按档位判（时间线的唯一真源在后端），没给才退回按时刻算 ——
 * 不能让"后端没给"变成"永远记不上"，那比放宽更坏：老人明明到了点却记不了。
 * 兜底那一份与后端 {@code DoseTimeline.recordableDoseNow} 是同一组数字：[T-10, T+15)。
 * <p>
 * ⚠️ 只管<b>服药</b>。提醒的「我完成了」走 {@link completableNowFor} ——
 * 那一条没有上界（老人过了点才想起来点完成，是常事，后端 markDone 也放行）。
 */
function recordableNowFor(stage, atMinutes) {
  if (stage && stage !== 'none') {
    return RECORDABLE_STAGES.includes(stage);
  }
  if (atMinutes == null) {
    return false;
  }
  const now = nowInMinutes();
  return now >= atMinutes - RECORDABLE_BEFORE_MINUTES
    && now < atMinutes + OVERDUE_AFTER_MINUTES;
}

/**
 * 这一条<b>提醒</b>此刻能不能点「我完成了」。
 * <p>
 * <b>两类提醒的规矩不同（2026-09-24 少爷要求「堵死所有入口」时统一）</b>：
 * <ul>
 *   <li><b>吃药的事</b>（{@code medicationKind}，后端算好下发）→ 只卡下界，
 *       但<b>过了这顿（stage=notify_family）就不给记了</b>：那一刻这顿已经走了补服那条路，
 *       老人自己再记等于把"晚了几小时"写成"按时吃了"，家属看到的服药率就是假的
 *       （服药时间是医嘱的一部分）；</li>
 *   <li><b>复诊 / 喝水</b> → 只卡下界，<b>没有上界</b>：老人 15:20 才想起来点
 *       「下午三点复诊」的完成按钮，这件事该让他办成。</li>
 * </ul>
 * 判据与后端 {@code MedicationReminderJudge.completableNow} 是同一份 ——
 * 前端不给按钮、后端拒收，两头都拦才叫"堵死"。只拦一头的话，
 * 语音那条路照样能把过了这顿的药记成已服（后端 markDone 也会拒，回同一句话）。
 */
function completableNowFor(stage, atMinutes, medicationKind) {
  if (stage && stage !== 'none') {
    // 后端给的档位是唯一真源：吃药的事到了「已通知家属」那一档就收按钮
    return !(medicationKind && stage === 'notify_family');
  }
  if (atMinutes == null) {
    return false;
  }
  const now = nowInMinutes();
  if (now < atMinutes - RECORDABLE_BEFORE_MINUTES) {
    return false;
  }
  // 后端没给档位时自己按时刻兜底，与后端 DoseTimeline 同一组数字（[T-10, T+15)）
  return !(medicationKind && now >= atMinutes + OVERDUE_AFTER_MINUTES);
}

/**
 * 从今日用药计划里挑出「此刻该提醒的」，顺手算好每条的阶段。
 * <p>
 * 后端阶段优先；后端还没推进（或今天还没生成计划）时前端自己按时间兜底，
 * 免得后端那一轮没跑到就整段时间没有任何提醒。
 * 阶段简化：pre_remind(T-10) → due_now(T) → remind_again(T+10) → notify_family(T+15)。
 * 原 overdue 阶段已合并，到时提醒后不再反复打扰。
 * <p>
 * 去重键里带 {@code stage} 是刻意的：阶段一升说明事情变紧急了，必须再当面说一次；
 * 同一阶段则不重复打扰。这正好等价于原来那句「只在阶段升级时弹窗，
 * 避免关闭后 1 分钟又弹同一阶段」——现在两种到点来源共用同一套去重。
 */
function duePlanItems(calendarPlans) {
  if (!Array.isArray(calendarPlans) || calendarPlans.length === 0) return [];

  const nowMinutes = nowInMinutes();

  const items = [];
  calendarPlans.forEach((plan) => {
    if (plan.taken || plan.missed || !plan.time) return;

    const planInMinutes = minutesOfClock(plan.time);
    if (planInMinutes == null) return;
    const timeDiff = nowMinutes - planInMinutes;

    let stage = plan.reminderStage;
    if (!stage || stage === 'none') {
      if (timeDiff >= OVERDUE_AFTER_MINUTES) stage = 'notify_family';
      else if (timeDiff >= REMIND_AGAIN_AFTER_MINUTES) stage = 'remind_again';
      else if (timeDiff >= 0) stage = 'due_now';
      else if (timeDiff >= -PRE_REMIND_MINUTES) stage = 'pre_remind';
      else return; // 还没到提前提醒的时间，今天这一条先不出现
    }

    items.push(Object.assign({}, plan, {
      kind: 'plan',
      key: `plan:${plan.id}@${stage}`,
      name: plan.drug || plan.drugName || '未知药品',
      stage,
      overdueMinutes: Math.max(timeDiff, 0),
    }));
  });
  return items;
}

/**
 * 把「还没处理的定时提醒」（配好的一包、下午三点复诊这类）整成同一份清单的行。
 * <p>
 * 去重键里带 {@code remindAt}：「每天」的提醒是一个疗程只占一行，
 * 每次完成或跨日之后 {@code remindAt} 滚到下一次而 {@code reminderId} 始终不变。
 * 只按 id 记「说过了」的话，老人端开着不关的那一整天里，
 * 第二天的同一条会被当成"早说过了"而既不弹也不念。
 * <p>
 * <b>键里带 {@code stage} 而不是原来的 {@code followUp} 标记（2026-09-23）</b>：
 * 这条线现在也有四声（T-10 提前 / T 到点 / T+10 再次 / T+15 未完成），
 * 每一升一档都是一次新的表态，都得能再弹一次。原来只区分"首次/催办"两种，
 * 提前那一声进来时会被当成"首次"而弹不出来（它的 stage 不同、说法也完全不同）。
 * <p>
 * {@code stage} 由后端算（唯一真源 DoseTimeline）：前端只负责渲染，不再自己拿
 * {@code Date.now()} 减一遍 remindAt。
 * <p>
 * <b>只留「今天」的（2026-09-24 少爷定）</b>：{@code /due} 的回看窗口是 24 小时
 * （与调度扫描同一界限），所以它会连<b>昨晚那一顿</b>一起返回。窗口里摆着昨天的事，
 * 老人一眼扫过去只会读成"今晚 21:00 该复诊"——少爷实测当场就问
 * "时间还没到，为什么就已经通知家属了？"（系统通知的确实是昨晚那一顿，判定没错，
 * 错在把它摆到了今晚的清单里）。他这一刻要看的是<b>今天</b>该做什么；
 * 昨晚那些已经走完"通知家属"那条路（{@code overdue_notified} 已置位、家属端有记录），
 * 留在窗里也点不动（过了这顿不给记），只会挤掉今天的东西。
 */
function dueReminderItems(dueReminders) {
  if (!Array.isArray(dueReminders)) return [];
  return dueReminders.filter((r) => isTodayRemind(r.remindAt)).map((r) => Object.assign({}, r, {
    kind: 'reminder',
    key: `reminder:${r.reminderId}@${r.remindAt}:${r.stage || ''}`,
    name: r.content || r.drugName || '提醒',
    time: clockOf(r.remindAt),
    daily: Boolean(r.daily),
    // 「每 N 天」的 N：到点窗的角标与点完之后那句「N 天后再提醒您」都要它（V18）
    intervalDays: Number(r.intervalDays) || 1,
    // 后端算好的时间线档位与「未完成」：驱动窗标题与日历那一行（见 ElderReminderController#toDTO）
    stage: r.stage || '',
    overdue: Boolean(r.overdue),
    // 「是不是吃药的事」也由后端算好（同上）：窗里靠它决定
    // ①过了这顿那一档的标题怎么说（吃药=归家属、「复诊」=只是晚了点）
    // ②那一行还给不给「我完成了」按钮 —— 吃药的事过了这顿不给记
    medicationKind: Boolean(r.medicationKind),
    lastOccurrence: Boolean(r.lastOccurrence),
    overdueMinutes: 0,
  }));
}

/** 取「HH:mm」里的分钟数；取不到就给一个很大的值，让它排到最后而不是排到最前 */
function minutesOfDay(time) {
  const m = String(time || '').match(/(\d{1,2}):(\d{2})/);
  if (!m) return Number.MAX_SAFE_INTEGER;
  return Number(m[1]) * 60 + Number(m[2]);
}

/** 从「yyyy-MM-dd HH:mm」里抠出「HH:mm」 */
function clockOf(remindAt) {
  const m = String(remindAt || '').match(/(\d{1,2}):(\d{2})\s*$/);
  return m ? m[0].trim() : '';
}

/**
 * 这条提醒是不是「今天」的事。
 * <p>
 * <b>为什么要有这一条（2026-09-24 少爷实测当场问出来）</b>：{@code /due} 的回看窗口是 24 小时
 * （与调度扫描同一界限），所以它会连<b>昨晚那一顿</b>一起返回。窗口里摆着昨天的事，
 * 老人一眼扫过去只会读成"今晚 21:00 该复诊"——少爷当场就问"时间还没到，为什么就已经通知家属了？"。
 * <b>系统通知的确实是昨晚那一顿，判定没错，错在把昨晚的东西摆进了今晚的清单。</b>
 * 唯一的时刻显示源 {@link clockOf} 只给 {@code HH:mm}，本来也分不出是哪一天。
 * <p>
 * 中间试过"给非今天的加『昨天』前缀"（{@code clockWithDay}，同日废）——
 * 那只是把误读写清楚，东西还在窗里占着位置。少爷的定论是<b>只显示今天的</b>，故改成这里直接挡掉。
 * <p>
 * 拿不到日期的<b>保留</b>而不是丢掉：宁可多显示一条，也不能因为解析不出日子
 * 就把老人今天该做的事藏起来（少告知比多告知严重）。
 * <p>
 * 「今天」按<b>北京时间</b>算，不看设备时区（{@code remindAt} 是后端用
 * {@code BUSINESS_ZONE} 写出来的东八区字面值）：这块屏一旦判错，
 * 错的方向是<b>把今天的提醒藏起来</b>，比多显示一条严重得多 ——
 * 平板时区若停在 UTC，北京时间清早 6 点时它那边还是"昨天"，
 * 今天 08:00 那顿就会被这条判据挡掉。东八区换算用「UTC 时刻 + 8 小时」，
 * 再由 UTC 取值器读出年月日，与设备本地时区无关。
 */
function isTodayRemind(remindAt) {
  const m = String(remindAt || '').match(/(\d{4})-(\d{2})-(\d{2})/);
  if (!m) return true;

  const pad = (n) => String(n).padStart(2, '0');
  const beijing = new Date(Date.now() + 8 * 60 * 60 * 1000);
  return `${m[1]}-${m[2]}-${m[3]}`
    === `${beijing.getUTCFullYear()}-${pad(beijing.getUTCMonth() + 1)}-${pad(beijing.getUTCDate())}`;
}

/** 北京时间下的「今天」是哪一天（YYYY-MM-DD），与 {@link isTodayRemind} 同一套换算 */
function beijingDateKey() {
  const pad = (n) => String(n).padStart(2, '0');
  const beijing = new Date(Date.now() + 8 * 60 * 60 * 1000);
  return `${beijing.getUTCFullYear()}-${pad(beijing.getUTCMonth() + 1)}-${pad(beijing.getUTCDate())}`;
}

/**
 * 到点窗「已经当面跟他说过了」那份记录的落盘位置。
 * <p>
 * 键里带<b>用户 id</b>：同一台平板上换个人登录，不能拿上一位的账本。
 */
function dueAnnouncedStorageKey(userId) {
  return `elder.dueAnnounced.v1.${userId || 'anon'}`;
}

/**
 * 把「说过了」的键读回来。
 * <p>
 * <b>为什么必须落盘（2026-09-26 少爷实测"弹窗有点频繁"查出）</b>：这份记录原先只活在内存里，
 * 页面一刷新、平板自己重载一次，就全清空 ⇒ 所有还挂着的顿数被当成"没说过"，
 * 一个不落地<b>再弹一遍、再念一遍</b>。老人端是整天开着的平板，这一下就够他听懵。
 * <p>
 * 不是今天的、读不出来的，一律当空 —— 宁可从零开始记，也不能拿昨天的账本把今天的提醒挡掉。
 */
function loadAnnouncedKeys(userId) {
  if (!userId || typeof window === 'undefined') return new Set();
  try {
    const raw = window.localStorage.getItem(dueAnnouncedStorageKey(userId));
    if (!raw) return new Set();
    const saved = JSON.parse(raw);
    if (!saved || saved.date !== beijingDateKey() || !Array.isArray(saved.keys)) return new Set();
    return new Set(saved.keys);
  } catch (e) {
    return new Set();
  }
}

/** 存回去；一条都没有时把这份账本删掉，不留垃圾 */
function saveAnnouncedKeys(userId, keys) {
  if (!userId || typeof window === 'undefined') return;
  try {
    if (!keys || keys.size === 0) {
      window.localStorage.removeItem(dueAnnouncedStorageKey(userId));
      return;
    }
    window.localStorage.setItem(dueAnnouncedStorageKey(userId),
        JSON.stringify({ date: beijingDateKey(), keys: [...keys] }));
  } catch (e) {
    // 存不进去就退回内存那一份：少省一次重复弹窗，不该把整个页面炸掉
  }
}

/**
 * 把「今天的用药计划」和「今天的定时提醒」并成<b>一条</b>按时刻排序的时间轴。
 * <p>
 * <b>为什么要合并</b>：这两件事在老人脑子里是同一件事——「今天什么时候该做什么」。
 * 分两处显示的话，他看了上面的服药行就以为看完了，
 * 而下午三点复诊、晚饭后一包这类提醒全在下面另一块，等于没进他的视线。
 * <p>
 * 提醒行刻意复用服药行的字段名（{@code time/period/drug/taken}），而不是另起一套结构：
 * 时间轴的样式是按这些字段写的，换名字就得在 JSX 里到处判 {@code kind}——
 * 分支越多越容易漏改一处，而漏改的表现是某一行排版塌掉。
 * 只有<b>动作</b>真的不同（服药行是「我吃了」走服药记录，提醒行是「我完成了」走提醒收尾），
 * 那两处按 {@code kind} 分开。
 * <p>
 * 排序用稳定排序 + 相同时刻保持原顺序：同是 08:00 时服药行在提醒行前面，
 * 因为老人本来就是在说"先吃药、再去做别的事"。
 */
function todayTimeline(calendarPlans, todayReminders) {
  const rows = [];

  (Array.isArray(calendarPlans) ? calendarPlans : []).forEach((plan) => {
    // 「此刻能不能记」在这一处算好，喂给下面那个按钮。
    // 窗口是一段、不是半条射线（少爷 2026-09-24 加了上界）：[T-10, T+15)。
    // 下界防的是"早上把晚上的药记掉"，上界防的是"过了这顿还自己补记"——
    // 后者归家属确认。判据与后端 DoseTimeline.recordableNow 同一组数字，改一处必须改两处。
    // 时段钟点取 plan.time（由 timeSlot 映射来，本来就是 8:00 / 12:00 / 18:00 / 21:00），
    // 取不到就按"不能记"处理。
    const at = minutesOfClock(plan.time);
    rows.push(Object.assign({}, plan, {
      kind: 'plan',
      recordable: recordableNowFor(plan.reminderStage, at),
      recordableFrom: at == null ? '' : clockFromMinutes(at - RECORDABLE_BEFORE_MINUTES),
    }));
  });

  (Array.isArray(todayReminders) ? todayReminders : []).forEach((r) => {
    const done = r.status === 'done';
    const at = minutesOfClock(clockOf(r.remindAt));
    rows.push({
      kind: 'reminder',
      id: `reminder_${r.reminderId}`,
      // 供「正在处理哪一条」的高亮与防重复点击用，与到点窗的键同源（都是这条提醒的 id）
      key: `reminder:${r.reminderId}`,
      reminderId: r.reminderId,
      time: clockOf(r.remindAt),
      period: '提醒',
      drug: r.content || r.drugName || '提醒',
      drugName: r.drugName || '',
      taken: done,
      missed: false,
      // 提醒没有「用药计划」这回事，置空是为了让服药那个按钮的禁用条件天然成立
      planId: null,
      dosage: '',
      daily: Boolean(r.daily),
      intervalDays: Number(r.intervalDays) || 1,
      lastOccurrence: Boolean(r.lastOccurrence),
      // 档位与「未完成」由后端算（DoseTimeline 唯一真源）：前端只负责渲染。
      // 提醒行的按钮是「我完成了」（后端 markDone）。判据取 completableNowFor：
      // 复诊/喝水只卡下界（过了点也能点完成），<b>吃药的事过了这顿就没按钮了</b> ——
      // 「是不是吃药的事」由后端算好（medicationKind），前端不自己认药名：
      // 「吃降压药」和「每早一片」都算吃药，前端认不全，认漏了就会给一个不该给的按钮
      stage: r.stage || '',
      overdue: Boolean(r.overdue),
      medicationKind: Boolean(r.medicationKind),
      recordable: completableNowFor(r.stage, at, Boolean(r.medicationKind)),
      recordableFrom: at == null ? '' : clockFromMinutes(at - RECORDABLE_BEFORE_MINUTES),
    });
  });

  return rows.sort((a, b) => minutesOfDay(a.time) - minutesOfDay(b.time));
}

/**
 * 分钟数 → 「HH:mm」。给按钮上那句「17:50 后可记录」用：
 * 老人不认字看不太懂，但"按钮上的时间在变"这件事他看得出来，
 * 比一个点了完全没反应的灰按钮强 —— 后者会让他以为系统坏了，反复按。
 */
function clockFromMinutes(minutes) {
  if (minutes == null || Number.isNaN(minutes)) return '';
  const m = ((minutes % 1440) + 1440) % 1440;
  return `${String(Math.floor(m / 60)).padStart(2, '0')}:${String(m % 60).padStart(2, '0')}`;
}

/**
 * 过期 / 缺药在「今天已知晓」里的键。
 * <p>
 * 必须与后端 {@code AlertAckService} 的键完全一致（前后端各拼一次，改一处就得改两处）：
 * 过期药在窗里合并成一行，所以只有一个键；缺药一种一个，用 {@code drugId}——
 * 缺药侧本来就是「同名多盒合计成一条」，用 boxItemId 会把同一件事拆成两条。
 */
const ALERT_KEY_ALL = '*';
const ALERT_KEY_EXPIRED = 'expired';
const alertShortageKey = (drugId) => `shortage:${drugId}`;

/**
 * 把「过期药」和「快吃完的药」整成同一份清单里的行。
 * <p>
 * <b>为什么它们也要进这个窗</b>：以前这两类只在药箱页面上闪一块横幅，
 * 而老人根本不打开那个页面——他每天看的就是这个到点窗。
 * 提醒要出现在他本来就会看的地方，否则等于没提醒。
 * <p>
 * <b>过期合并一行、缺药逐种一行</b>：过期药的处理动作是同一个（扔掉），
 * 分成五行他就得点五次；而缺药每种要吃多少天各不相同，合起来念不清是哪一种快没了。
 * <p>
 * <b>为什么不能像吃药项那样「弹过就算说过」</b>：吃药是"这一刻的事"，
 * 说过了就该过去；而过期/缺药是"今天一直摆在那的事"，
 * 只有他真的回应了（点按钮或对 AI 说「我知道了」）才算数——
 * 所以它们的去重走 {@code alertAcks}（后端记的今日已知晓），不走 {@code announcedKeysRef}。
 *
 * @param expiredDrugs     已过期的药（本地按有效期算出来的）
 * @param shortageWarnings 后端算的缺药预警
 * @param alertAcks        今天已知晓的键（含 {@code *} 表示整组已知晓）
 */
function dueAlertItems(expiredDrugs, shortageWarnings, alertAcks) {
  const acked = alertAcks instanceof Set ? alertAcks : new Set();
  if (acked.has(ALERT_KEY_ALL)) return [];

  const items = [];

  const expired = Array.isArray(expiredDrugs) ? expiredDrugs : [];
  if (expired.length > 0 && !acked.has(ALERT_KEY_EXPIRED)) {
    // 念得出名字才提醒：一盒药要是连名字都没有，老人听完也不知道该扔哪一盒
    const names = expired.map((d) => d.name || d.drugName).filter(Boolean);
    items.push({
      kind: 'alert',
      alertType: 'expired',
      alertKey: ALERT_KEY_EXPIRED,
      key: `alert:${ALERT_KEY_EXPIRED}`,
      drugNames: names,
      name: names.length > 0 ? `${names.join('、')} 已经过期` : '有药已经过期',
      meta: '过期的药不能再吃，请及时扔掉',
    });
  }

  const warnings = Array.isArray(shortageWarnings) ? shortageWarnings : [];
  warnings.forEach((w) => {
    const drugId = w.drugId;
    const alertKey = alertShortageKey(drugId);
    if (acked.has(alertKey)) return;
    const name = w.drugName || '一种药';
    const days = Number(w.remainingDays);
    items.push({
      kind: 'alert',
      alertType: 'shortage',
      alertKey,
      key: `alert:${alertKey}`,
      drugNames: [name],
      name: `${name}快吃完了`,
      remainingDays: Number.isFinite(days) ? days : null,
      meta: Number.isFinite(days)
        ? (days <= 0 ? '按现在的吃法，今天就不够了，请尽快买新的' : `按现在的吃法，大约还够吃 ${days} 天，请提前买新的`)
        : '按现在的吃法快不够了，请提前买新的',
    });
  });

  return items;
}

/**
 * 这一行涉及哪几盒药（后端拿它把「第一个」翻成一个药名）。
 * <p>
 * 定时提醒行只在**它本来就带着药名**时给药名（场景1那种「吃阿莫西林」的疗程提醒带着），
 * 像「喝水」「复诊」这种不是药的事就给空数组：凭空给一个名字会被后端当成
 * "这一行有一盒药"，老人说「第二个」时就错配到一盒别处去了。
 */
function dueItemDrugNames(item) {
  if (item.kind === 'alert') {
    return Array.isArray(item.drugNames) ? item.drugNames.filter(Boolean) : [];
  }
  if (item.kind === 'reminder') {
    return item.drugName ? [item.drugName] : [];
  }
  return item.name ? [item.name] : [];
}

/**
 * 这一行在数据库里是哪一条记录 —— 后端销账时靠它锁定「老人看的到底是不是这一行」。
 * <p>
 * 用药行是 {@code medication_plan.id}，提醒行是 {@code elder_reminder.id}；
 * 过期/缺药那种告警行没有唯一对应的那一行（一行可能并了好几盒药），给 null。
 * <p>
 * <b>为什么非要有它（少爷 2026-09-24 定的销账口径）</b>：老人说一句「我吃了」，
 * 系统要销的必须是他屏幕上看见的那一条。从前只能拿"药名 + 时段"去今天全天里猜，
 * 一天两顿的同一种药就会猜错一顿 —— 而销错的那顿从此在他眼里"已经吃了"。
 */
function dueItemRefId(item) {
  if (item.kind === 'plan') return item.id == null ? null : item.id;
  if (item.kind === 'reminder') return item.reminderId == null ? null : item.reminderId;
  return null;
}

function App() {
  const { showToast } = useToast();

  // 语音播报 Hook（百度TTS + 浏览器原生语音）
  const {
    isSpeaking, speechRate, setSpeechRate,
    isFollowUpSpeaking, speakingFollowUpIdx,
    audioRef, followUpAudioRef, followUpMessagesRef,
    setAuthFetch,
    speak, stopSpeaking, stopFollowUpSpeaking, toggleFollowUpSpeech,
  } = useTTS({ showToast });
  const loadWeeklyMedicationRef = useRef(null);
  const recognitionHistoryModalRef = useRef(null);
  const [isLoggedIn, setIsLoggedIn] = useState(false);
  const [showRegister, setShowRegister] = useState(false);
  const [registerSuccess, setRegisterSuccess] = useState(''); // 注册成功提示，返回登录页时展示
  const [loginMode, setLoginMode] = useState('elder'); // 'elder' | 'guardian'
  const [showProfileModal, setShowProfileModal] = useState(false);
  const [user, setUser] = useState(null);
  const [activeTab, setActiveTab] = useState('home');
  const [drugList, setDrugList] = useState([]); // 从数据库动态加载
  const [imagePreview, setImagePreview] = useState(null);
  const [isLoading, setIsLoading] = useState(false);
  const [showComplete, setShowComplete] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [filteredDrugList, setFilteredDrugList] = useState([]);
  const [isSearching, setIsSearching] = useState(false);
  const [reminders, setReminders] = useState([
    { id: 1, time: '08:00', period: '早上', drug: '硝苯地平缓释片', taken: true, missed: false },
    { id: 2, time: '12:00', period: '中午', drug: '二甲双胍片', taken: true, missed: false },
    { id: 3, time: '20:00', period: '晚上', drug: '硝苯地平缓释片', taken: false, missed: false }
  ]);
  const [calendarPlans, setCalendarPlans] = useState([]); // 从后端获取的用药计划
  const [isLoadingCalendar, setIsLoadingCalendar] = useState(false); // 用药日历加载状态
  const [calendarViewMode, setCalendarViewMode] = useState('today'); // 用药日历视图模式：today/week
  const [weeklyMedicationData, setWeeklyMedicationData] = useState(null); // 一周用药数据
  const [selectedWeekDay, setSelectedWeekDay] = useState(null); // 周视图中就地展开的某天（YYYY-MM-DD）
  const [showWeeklyReport, setShowWeeklyReport] = useState(false); // AI周报显示状态
  const [showAddToPlanModal, setShowAddToPlanModal] = useState(false); // 添加到用药日历弹窗
  const [selectedDrugForPlan, setSelectedDrugForPlan] = useState(null); // 选中的要添加到计划的药品
  const [showCelebration, setShowCelebration] = useState(false);
  const [particles, setParticles] = useState([]);
  const [takenButtons, setTakenButtons] = useState({});
  const [recognizedDrugs, setRecognizedDrugs] = useState([]);
  const [isDragging, setIsDragging] = useState(false);
  const [showProfileEdit, setShowProfileEdit] = useState(false);
  const [emergencyContacts, setEmergencyContacts] = useState([]);
  const [showAddContact, setShowAddContact] = useState(false);
  const [showMyGuardians, setShowMyGuardians] = useState(false);
  const [showAddDrugModal, setShowAddDrugModal] = useState(false);
  const [showEditDrugModal, setShowEditDrugModal] = useState(false); // 编辑药品弹窗
  const [showConfirmDelete, setShowConfirmDelete] = useState(false); // 确认删除弹窗
  const [pendingDeleteDrug, setPendingDeleteDrug] = useState(null); // 待删除的药品
  const [showConfirmDrugModal, setShowConfirmDrugModal] = useState(false); // 确认药品弹窗
  const [pendingDrugInfo, setPendingDrugInfo] = useState(null); // 待确认的药品信息
  const [showDrugDetailModal, setShowDrugDetailModal] = useState(false); // 药品详情弹窗
  const [selectedDrug, setSelectedDrug] = useState(null); // 选中的药品
  const [, setDrugsWithPlan] = useState(new Set()); // 已设置用药计划的药品ID集合
  const [showExpiringDrugsModal, setShowExpiringDrugsModal] = useState(false); // 过期药品弹窗
  const [showExpiredDrugModal, setShowExpiredDrugModal] = useState(false); // 添加药品时发现过期的弹窗
  const [expiredDrugInfo, setExpiredDrugInfo] = useState(null); // 过期药品信息
  const [showTodayExpiredModal, setShowTodayExpiredModal] = useState(false); // 已过期且未丢弃药品弹窗
  const [todayExpiredDrugs, setTodayExpiredDrugs] = useState([]); // 已过期且未丢弃药品列表
  const [showUndoConfirmModal, setShowUndoConfirmModal] = useState(false); // 撤销确认弹窗
  const [pendingUndoId, setPendingUndoId] = useState(null); // 待撤销的计划ID
  // 到点提醒窗唯一的开关。窗里显示什么不另存一份状态——由下面 allDueItems 现算，
  // 这样老人点掉一项，那一行自己就没了，不必再写一遍"从列表里删掉它"的逻辑
  const [showDuePanel, setShowDuePanel] = useState(false);
  const [dueBusyKey, setDueBusyKey] = useState(null); // 正在提交的那一行
  // 用药计划的阶段（提前/到时/超时）是随时间走的：数据没变、时间变了也得重算，
  // 所以要一个每分钟自己动一下的 tick 把它推着走（原来那条 60 秒轮询的替代）
  const [nowTick, setNowTick] = useState(0);
  // 获取本地日期 key（YYYY-MM-DD），避免 toISOString() 返回 UTC 日期导致凌晨跨日判断错误
  const getLocalDateKey = () => {
    const d = new Date();
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
  };
  const lastDateRef = useRef(getLocalDateKey()); // 跨日检测：记录当前日期(YYYY-MM-DD)
  const loadCalendarPlansRef = useRef(null); // 跨日检测：持有最新的 loadCalendarPlans 引用，避免闭包陈旧
  
  // 药品冲突检测相关状态
  const [conflictReport, setConflictReport] = useState(null); // 冲突检测报告
  const [isCheckingConflicts, setIsCheckingConflicts] = useState(false); // 是否正在检测冲突
  const [conflictError, setConflictError] = useState(null); // 冲突检测错误
  const [showConflictReport, setShowConflictReport] = useState(false); // 是否显示冲突报告卡片

  // 综合冲突场景化选项状态
  const [selectedScenarios, setSelectedScenarios] = useState([]); // 已选场景标签
  const [customFoodInput, setCustomFoodInput] = useState(''); // 自定义食物输入
  const [scenarioConflictReport, setScenarioConflictReport] = useState(null); // 综合冲突报告
  const [isCheckingScenario, setIsCheckingScenario] = useState(false); // 综合冲突检测中
  const [showScenarioPanel, setShowScenarioPanel] = useState(false); // 综合冲突面板折叠状态
  const [showOriginalText, setShowOriginalText] = useState(false); // 医学原文折叠状态
  
  // 新药入箱冲突检测弹窗相关状态
  const [showConflictAlert, setShowConflictAlert] = useState(false); // 新药入箱冲突检测结果弹窗
  const [conflictAlertResult, setConflictAlertResult] = useState(null); // 新药入箱冲突检测结果
  const [conflictNeedsRecheck, setConflictNeedsRecheck] = useState(false); // 冲突检测页面是否需要重新检测

  // 自动快速检测相关状态（进入页面时自动本地规则检测）
  const [autoCheckResult, setAutoCheckResult] = useState(null); // 自动快速检测结果
  const [isAutoChecking, setIsAutoChecking] = useState(false); // 是否正在自动检测
  
  // 批量识别相关状态
  const [batchRecognizeItems, setBatchRecognizeItems] = useState([]); // 批量识别的图片列表
  const [batchSelectedForAdd, setBatchSelectedForAdd] = useState(new Set()); // 选中的要添加的药品
  const [isBatchAdding, setIsBatchAdding] = useState(false); // 是否正在添加到药箱
  const batchFileInputRef = useRef(null); // 批量文件输入引用
  
  // 批量确认弹窗相关状态
  const [showBatchConfirmModal, setShowBatchConfirmModal] = useState(false); // 批量确认弹窗
  const [batchDrugIndex, setBatchDrugIndex] = useState(0); // 当前正在确认的药品索引
  const [batchConfirmedDrugs, setBatchConfirmedDrugs] = useState([]); // 已确认的药品信息列表
  const [, setIsBatchAddingAll] = useState(false); // 是否正在批量添加所有药品
  const batchConfirmModalRef = useRef(null); // 批量确认弹窗容器引用
  
  const fileInputRef = useRef(null);
  const conflictReportRef = useRef(null); // 冲突报告卡片引用（用于弹窗显示）
  const screenshotContainerRef = useRef(null); // 隐藏的截图容器引用
  const [showScreenshotContainer, setShowScreenshotContainer] = useState(false); // 控制隐藏截图容器显示

  // 今日一课相关状态
  const [dailyLesson, setDailyLesson] = useState(null);
  const [dailyLessonLoading, setDailyLessonLoading] = useState(false);
  // 语音说「念今日一课」时要念的就是这一篇。用 ref 而不是闭包里的 dailyLesson：
  // 处理语音结果那个回调是在老人开口那一刻才跑的，闭包里拿到的可能是上一次的旧课文。
  const dailyLessonRef = useRef(null);
  useEffect(() => {
    dailyLessonRef.current = dailyLesson;
  }, [dailyLesson]);

  // 课文朗读的后路：这台机器没装中文语音包时，浏览器自带朗读会"不报错也不出声"，
  // 改用后端语音念同一段课文（2026-09-26 少爷实测「播报失败」后加的）。
  // 这不是把两个声音出口合并 —— 正常情况下仍旧是浏览器在念，只有念不响时才走后端。
  useEffect(() => {
    // 除了"念"还要交出"停"：后端语音是另一条出口，光 cancel 浏览器那条停不掉它。
    // 整篇一次念完时这不算问题（念完就完了）；改成分段念之后"接着 / 不听了"随时要停，
    // 停不住就会出现"他说不听了，后端语音还在念"。
    // onEnd 也要透传下去：那一声"念完了"是"该问下一段了吗"的扳机。
    setLessonFallbackSpeaker(
      (text, rate, onEnd) => speak(text, rate === 0.9 ? 0.6 : rate || 0.6, onEnd),
      () => stopSpeaking(),
    );
    return () => setLessonFallbackSpeaker(null);
  }, [speak, stopSpeaking]);

  // 「这一段念完了，接着念下一段吗？」这句要由**右下角麦克风的 AI** 问
  //（2026-09-27 少爷定：老人让 AI 念，找的是那颗麦克风，那句话也该从麦克风这边出来）。
  // 交给麦克风的意思是：同一块面板弹出来、同一个语速念，他答的那声「接着」也仍按
  // 麦克风那条路走 —— 后端认出来是接着念 → uiAction(speak) → continueLessonReading 接下一段。
  //
  // 注册只做一次；"到底怎么问"由 ref 转手，每次真问的时候现取最新那份 applyVoiceResult
  //（它是每轮渲染新建的，直接闭包进来会一直用第一次那一份，读不到最新的 voiceHeard 等状态）。
  const lessonAskRef = useRef(null);
  useEffect(() => {
    setLessonAsker((question) => {
      const ask = lessonAskRef.current;
      if (ask) ask(question);
    });
    return () => setLessonAsker(null);
  }, []);

  // 缺药预警相关状态
  const [shortageWarnings, setShortageWarnings] = useState([]); // 缺药预警列表
  const [showShortageDetail, setShowShortageDetail] = useState(false); // 缺药预警详情弹窗

  // 老人端通知相关状态
  const [showNotificationPanel, setShowNotificationPanel] = useState(false);
  const [notificationUnreadCount, setNotificationUnreadCount] = useState(0);
  const [wsConnected, setWsConnected] = useState(false); // WebSocket连接状态
  const wsRef = useRef(null); // WebSocket引用

  const expiringDrugsResult = useMemo(() => {
    const today = new Date();
    today.setHours(0, 0, 0, 0);
    const expiringDrugs = [];
    const expiredDrugs = [];

    drugList.forEach(drug => {
      if (drug.expiryDate) {
        const expiryDate = new Date(drug.expiryDate);
        expiryDate.setHours(0, 0, 0, 0);

        const daysUntilExpiry = Math.ceil((expiryDate - today) / (1000 * 60 * 60 * 24));

        if (daysUntilExpiry < 0) {
          expiredDrugs.push({
            ...drug,
            daysUntilExpiry,
            isExpired: true
          });
        } else if (daysUntilExpiry <= 7) {
          // 临期药：当前时间距离有效期7天以内
          expiringDrugs.push({
            ...drug,
            daysUntilExpiry,
            isExpired: false
          });
        }
      }
    });

    expiringDrugs.sort((a, b) => a.daysUntilExpiry - b.daysUntilExpiry);
    expiredDrugs.sort((a, b) => b.daysUntilExpiry - a.daysUntilExpiry);

    return { expiredDrugs, expiringDrugs };
  }, [drugList]);

  const handleRegister = (registerData, successMsg) => {
    setShowRegister(false);
    // 注册成功后返回登录页，不自动登录；successMsg 用于在登录页展示成功提示
    if (successMsg) {
      setRegisterSuccess(successMsg);
    }
  };

  /**
   * 当前是不是「老人端会话」。
   *
   * 为什么必须有这个判据（而不是只看 isLoggedIn）：老人端与家属端**共用同一个 App 组件**，
   * isLoggedIn 是两端共享的开关。家属账号一登录也会把它置成 true，于是那些
   * 「登录后先拉一次」的老人端加载全被触发 —— 拿着家属的身份去问老人的数据，
   * 服务端回 401；老人端的 authFetch 又把 401 当成「登录过期」派发 elder-auth-expired，
   * 最终家属端的登录态被清掉、登录页被切成老人端（表现就是「家属端登不进去」）。
   * ⇒ 凡**老人端专属**的自动加载，一律用这个判据，不许只看 isLoggedIn。
   */
  const isElderSession = isLoggedIn && !!user && user.role !== 'family';

  // 带认证的fetch helper - 自动添加JWT token到请求头
  const authFetch = async (url, options = {}) => {
    const token = getToken();
    const headers = {
      ...options.headers,
      'Content-Type': 'application/json;charset=UTF-8',
      'Accept': 'application/json',
    };
    if (token) {
      headers['Authorization'] = `Bearer ${token}`;
    }
    const controller = options.signal ? null : new AbortController();
    const timeoutId = controller ? window.setTimeout(() => controller.abort(), 15000) : null;
    let response;
    try {
      response = await fetch(url, {
        ...options,
        headers,
        ...(controller ? { signal: controller.signal } : {})
      });
    } finally {
      if (timeoutId) window.clearTimeout(timeoutId);
    }
    const data = await response.json();
    // 处理401认证失败
    if (response.status === 401 || data.code === 401 || data.message?.includes('Access Denied')) {
      // ⚠️ 只有「老人端会话」才清登录态、才派发过期事件（见 isElderSession 的说明）。
      // 老人端与家属端共用这个 App 组件：家属登录后若有老人端请求漏网，这里再兜一层——
      // 否则一次 401 就会把家属端踢回登录页，还弹一句「认证已过期」（已踩过）。
      if (isElderSession) {
        clearAuth();
        window.dispatchEvent(new CustomEvent('elder-auth-expired'));
      }
      throw new Error('认证已过期');
    }
    return { response, data };
  };

  // 将 authFetch 注入 useTTS（hook 在组件顶部声明，此处动态绑定避免顺序耦合）
  setAuthFetch(authFetch);

  // ══════════════════════════════════════════════════════════════════════════
  // 语音指令链路（浮动麦克风 → /api/ai/voice/command）
  //
  // 用非流式的 /command 而不是流式的 /api/rag/ask/stream：工具调用必须先拿到完整的
  // tool_calls 才能执行，两者在传输层互斥（详见后端 VoiceCommandService 类注释）。
  //
  // 前端只负责三件事：把话送过去、按 type 分五种处理、把 reply 念出来。
  // "这是办事还是提问""要不要二次确认""药名听错了没有"全部由后端判定 —— 这些规则
  // 若在前后端各写一遍，早晚会不一致，而老人会同时被两边的话术搞糊涂。
  // ══════════════════════════════════════════════════════════════════════════
  const [voiceResult, setVoiceResult] = useState(null);   // 后端返回的五态结果
  const [voiceHeard, setVoiceHeard] = useState('');       // 识别原话，供老人核对
  const [voicePhase, setVoicePhase] = useState('idle');   // idle | thinking | speaking | confirming
  const [ragInjectedQuestion, setRagInjectedQuestion] = useState(null); // 语音提问转给"用药问问"
  const voiceBusyRef = useRef(false);        // 一次只处理一句，防止松手又按导致并发请求
  const voiceHeardRef = useRef('');          // 收尾回调里读当前原话，避免闭包拿到旧值
  const voiceAfterSpeakRef = useRef(null);   // "念完之后要做什么"
  const voiceWatchdogRef = useRef(null);     // 播报收尾的兜底定时器
  /**
   * 当前这一轮的编号，被打断时 +1。
   * <p>
   * <b>它管的是"上一轮还在飞的请求"</b>：老人按麦克风打断时，后端那次请求可能正走在路上。
   * 不加这道闸的话，他刚喊停、刚开口说下一句，上一个问题的答案就回来了 ——
   * 屏幕上"咔嚓"跳出一块面板，还把那句话念了出来，正好盖住他正在说的话。
   * 带上编号，回来的结果一对不上号就丢掉（见 {@link #applyVoiceResult}）。
   */
  const voiceGenRef = useRef(0);

  const clearVoiceWatchdog = () => {
    if (voiceWatchdogRef.current) {
      clearTimeout(voiceWatchdogRef.current);
      voiceWatchdogRef.current = null;
    }
  };

  // ── 结果面板自己什么时候消失（2026-09-21 加）──────────────────────────────
  //
  // 从前这块面板只有一个出口：**人点它**。话念完了、事办完了，它还是杵在右下角，
  // 甚至跟着飘到登录页上（少爷实测就是这么发现的）。
  //
  // 但"念完就收"不能一刀切，七种结果分两档（见 VoiceCommandPanel 头部那张表）：
  //   · 等老人回话的两种（confirm / needInfo）**永远不自动收** —— 他刚要答「好」、
  //     或刚要报一个药名，窗没了，等于把台阶撤了，只能从头把整句再说一遍；
  //   · 其余五种都收得：话说完了，他看一眼就够。
  // replay 也自动收：老人要的是"再听一遍"，听完就没有下一步动作了——
  // 和 confirm/needInfo 不同，它不需要他再答一句，留着这块面板只是挡路。
  const AUTO_CLOSE_TYPES = new Set(['executed', 'navigate', 'rejected', 'degraded', 'knowledge', 'replay']);
  const voiceAutoCloseRef = useRef(null);       // 自动关闭倒计时
  const voiceAutoCloseDelayRef = useRef(0);     // 这一档给多久（重置时复用同一个数）
  const voiceAutoCloseTickRef = useRef(0);      // 活动重置的节流时间戳
  const voiceNavigateTabRef = useRef(null);     // navigate 自己切过去的那一页

  const clearVoiceAutoClose = () => {
    if (voiceAutoCloseRef.current) {
      clearTimeout(voiceAutoCloseRef.current);
      voiceAutoCloseRef.current = null;
    }
  };

  /**
   * 停多久再收：按 reply 字数算，再加保底与封顶。
   * <p>
   * 12 字/秒是"扫一眼"的速度，不是朗读速度 —— 语音已经用 0.6 的慢语速念过一遍了，
   * 这段余量留给他**回头再对一眼**。老人看得慢、还会往回琢磨，宁可给长一点：
   * 收早了，他就只能重新问一遍，而这正是这块面板存在的理由。
   * <p>
   * knowledge（回答您的问题）单独给最长的一档：那是整条链路上唯一"没听清还能回头看"
   * 的地方（见 VoiceCommandPanel 的文件注释），答案又往往最长。
   * 它是这次唯一让步的一档 —— 收是收，但不跟别的挤在同一个上限里。
   */
  const autoCloseDelayOf = (type, reply) => {
    const reading = Math.round(((reply || '').length / 12) * 1000);
    return type === 'knowledge'
      ? Math.min(20000, Math.max(10000, reading))
      : Math.min(15000, Math.max(6000, reading));
  };

  const armPanelAutoClose = (ms) => {
    clearVoiceAutoClose();
    voiceAutoCloseDelayRef.current = ms;
    voiceAutoCloseRef.current = setTimeout(() => {
      voiceAutoCloseRef.current = null;
      dismissVoicePanel();
    }, ms);
  };

  /**
   * 念完这一句之后才开始倒计时。
   * <p>
   * <b>刻意不在这里（applyVoiceResult 那一刻）就排</b>：那时还在播报，
   * 长答案的播报本身就要几十秒，从那一刻起算等于让他一句话都还没听完就先被收掉。
   */
  const schedulePanelAutoClose = (type, reply) => {
    clearVoiceAutoClose();
    if (!AUTO_CLOSE_TYPES.has(type)) return;
    armPanelAutoClose(autoCloseDelayOf(type, reply));
  };

  /** 播报收尾：把"念完之后要做的事"取出来执行。可能由播报结束触发，也可能由兜底定时器触发 */
  const finishVoiceSpeak = () => {
    clearVoiceWatchdog();
    const after = voiceAfterSpeakRef.current;
    voiceAfterSpeakRef.current = null;
    if (after) after();
  };

  // useTTS 的 speak 是"发出去就返回"，不告诉你什么时候念完，只能监听 isSpeaking 由 true 变 false
  useEffect(() => {
    if (isSpeaking) return;
    if (!voiceAfterSpeakRef.current) return;
    finishVoiceSpeak();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isSpeaking]);

  /**
   * 他还在看，就别收。
   * <p>
   * 倒计时一走动，指针进到面板上、在面板上动、或点一下屏幕任何地方，都重新计时 ——
   * 抬头看的这一眼不算"看完了"。没人碰它，它才按预定的时间自己收掉
   * （「没人碰」正是这一整条功能的起点：从前它永不自己消失）。
   * <p>
   * 重置只钉在**面板上**，不钉整页的 pointermove：鼠标在桌上蹭一下也算"他在看"，
   * 那就永远收不掉了。点屏幕任何地方算，是因为那一定是有人的动作。
   * <p>
   * 节流到 1 秒一次：pointermove 一秒能来几十条，每条都重建一个定时器纯属白烧。
   */
  useEffect(() => {
    if (!voiceResult) return;
    const panel = document.querySelector('.voice-panel');
    const reset = () => {
      // 没在倒计时（confirm / needInfo，或倒计时已走完）就什么都不做
      if (voiceAutoCloseRef.current === null) return;
      const now = Date.now();
      if (now - voiceAutoCloseTickRef.current < 1000) return;
      voiceAutoCloseTickRef.current = now;
      armPanelAutoClose(voiceAutoCloseDelayRef.current);
    };
    window.addEventListener('pointerdown', reset);
    if (panel) {
      panel.addEventListener('pointerenter', reset);
      panel.addEventListener('pointermove', reset);
    }
    return () => {
      window.removeEventListener('pointerdown', reset);
      if (panel) {
        panel.removeEventListener('pointerenter', reset);
        panel.removeEventListener('pointermove', reset);
      }
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [voiceResult]);

  /**
   * 他走开了，提示就不该跟着。
   * <p>
   * 面板属于"刚说完话"那一刻的语境：他切到药箱、切到日历，说明他已经在办下一件事，
   * 一块讲着上一件事的浮层留在屏幕上只会挡路（它 {@code position: fixed}，
   * 会盖住下一页的内容）。
   * <p>
   * <b>但 navigate 那一种是自己切过去的</b>（「好，到『识别药品』页面了」）——
   * 那句话讲的就是"我把你带过来了"，页面翻过去时提示得跟着出现。
   * 所以先记下它切到哪一页，紧接着的那次 activeTab 变化不算他走的。
   */
  useEffect(() => {
    if (voiceNavigateTabRef.current === activeTab) {
      voiceNavigateTabRef.current = null;
      return;
    }
    if (voiceResult) dismissVoicePanel();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeTab]);

  /**
   * 念一句话，念完执行 after。
   * 语速固定 0.6（百度 TTS 的 3 档慢速）：这条链路上老人没机会去调全局语速，
   * 而默认语速对听力衰退的老人来说基本是白念。
   */
  const speakThen = (text, after) => {
    clearVoiceWatchdog();
    if (!text) {
      voiceAfterSpeakRef.current = null;
      if (after) after();
      return;
    }
    voiceAfterSpeakRef.current = after || null;
    setVoicePhase('speaking');
    speak(text, 0.6);
    // 兜底死线：万一把 isSpeaking 卡在 true（TTS 请求挂住、浏览器不触发 onend），
    // 麦克风会永远停在"正在说…"，老人从此一句话也说不上来 —— 必须有个死线把它拉回来
    voiceWatchdogRef.current = setTimeout(finishVoiceSpeak,
      Math.min(30000, 6000 + text.length * 400));
  };

  /**
   * 麦克风那边没识别出来：替他念一句「不好意思，我没听清」。
   * <p>
   * <b>为什么走这条出口而不是让麦克风自己响一声</b>：全应用只有一个音频出口
   * （{@code speak()} 一进来就 stopSpeaking），两处各放各的声音就会互相掐断——
   * 到点窗正念着「该吃阿司匹林了」时他又按了一下麦克风失败，两句都只剩半句。
   * <p>
   * <b>为什么念完要还原成「请您确认」而不是一律回 idle</b>：他可能正是在回答
   * 「一小时后提醒您吃降压药，好吗？」，那一声没被听清而已——这时屏幕上的确认按钮还亮着，
   * 相位却掉回 idle，麦克风按钮就不再提示他"说好或不用了"，他会不知道该说什么。
   */
  const handleRecognitionFailed = () => {
    const resume = voicePhase === 'confirming' ? 'confirming' : 'idle';
    speakThen(ASR_FAIL_SPEECH, () => setVoicePhase(resume));
  };

  /** 关闭结果面板，一切回到起点 */
  const dismissVoicePanel = () => {
    clearVoiceWatchdog();
    clearVoiceAutoClose();
    voiceAfterSpeakRef.current = null;
    setVoiceResult(null);
    setVoiceHeard('');
    setVoicePhase('idle');
  };

  /**
   * 老人按下了麦克风 —— 先把 AI 的话停掉，再让他说（2026-10-06 少爷要的「打断」）。
   * <p>
   * <b>为什么要收在一个函数里</b>：全应用只有一个音频出口，而"正在出声"这件事有三个
   * 来源 —— 麦克风那条回话、今日养生课文、AI 结果面板的念白。它们各自记着各自的账
   * （{@code voiceAfterSpeakRef} / 朗读会话 / 兜底定时器）。散在按下事件里逐个去清，
   * 早晚漏一个；漏掉的那个会在他正开口时突然出声，或者留下一个"念完之后要做的事"
   * 在别的时候被误触发。
   * <p>
   * <b>为什么绝不碰 {@code confirming}</b>：等确认那会儿屏幕上摆着「好 / 不用了」，
   * 他按麦克风是要亲口答一句，不是要打断谁。这时若把相位打回 idle，
   * 那句「好」回来时就认不出自己是在回答追问（见 {@link #handleVoiceUtterance}），
   * 会被当成一条全新指令发出去 —— 他明明答了，系统却记成他改了口。
   *
   * @returns {boolean} 真掐掉了正在响的声音（调用方据此决定要不要等音频尾巴）
   */
  const interruptVoice = () => {
    // ① 今日养生正在念课文：停声，但这一段留着（下次说「接着」从本段重念）。
    //    它不走 voicePhase —— 课文是朗读链路自己发的声，相位一直是 idle。
    const wasLesson = interruptLessonReading();

    // ② 播报中 / 思考中：这才是"打断"的正题
    const wasBusy = voicePhase === 'thinking' || voicePhase === 'speaking';
    let wasSpeaking = false;
    if (wasBusy) {
      // 丢掉"念完之后要做的事"。那件事是替**上一轮**排的（典型的是"念完亮出好/不用了"），
      // 老人已经不要那一轮了，再替他亮一次按钮，等于把一件他刚放弃的事摆回他面前。
      voiceAfterSpeakRef.current = null;
      clearVoiceWatchdog();
      wasSpeaking = isSpeaking;
      if (isSpeaking) stopSpeaking();
      // 作废还在飞的请求，并允许他马上说下一句 —— voiceBusyRef 不清的话，
      // 他打断之后说的第一句会被 runVoiceCommand 开头的并发闸直接丢掉。
      voiceGenRef.current += 1;
      voiceBusyRef.current = false;
      // 打断的若是那声「……好吗？」（这一轮的回话类型是 confirm），相位要停在
      // 「请您确认」，不能回 idle：老人掐掉长问句之后最自然的动作就是直接补一声「好」，
      // 而「好」只有在 confirming 相位下才会被当成答复（见 #handleVoiceUtterance）——
      // 掉回 idle 它就被当成一条新指令发出去，他明明答了、系统却记成他改了口。
      // 面板上那两个按钮本来也还在（confirm 这一档永不自动收）。
      setVoicePhase(voiceResult && voiceResult.type === 'confirm' ? 'confirming' : 'idle');
    }

    return wasLesson || wasSpeaking;
  };

  /**
   * 语音办完事之后的统一刷新：把四份清单一起换掉。
   * <p>
   * <b>少刷一份，老人看到的就还是旧状态。</b>最典型的是他对 AI 说
   * 「过期的阿司匹林我扔了」——药箱里那一盒已经没了，可到点窗里那行还赖着不走，
   * 他会以为系统没办；同样是说「我知道了」，不把「今日已知晓」拉回来，
   * 同一句提醒下次还会再念一遍。
   * <p>
   * <b>刻意不动 wakeTick</b>：语音这条链路是他主动办的，不是「切出去又切回来」
   * 那种叫醒点。动了它，刚办完的过期/缺药会立刻重弹一次——他刚说完「我知道了」，
   * 窗又跳出来，等于没听见。
   */
  const refreshAfterAction = () => {
    // 老人端专属刷新（家属端没有药箱/用药日历/到点提醒这些东西，别发这些请求）
    if (!isElderSession) return;
    loadCalendarPlans(user.userId).catch(() => {});
    loadMedicineBoxList(user.userId).catch(() => {});
    loadShortageWarnings(user.userId);
    loadAlertAcksRef.current?.();
    loadDueRemindersRef.current?.();
  };

  /**
   * 按后端给的七种 type 分别处理。
   *
   * @param {object} result 后端结果
   * @param {number} gen    这一轮发出去时的编号。**对不上号就整块丢掉** ——
   *                        说明老人已经按麦克风把它打断了，他不要这个答案了。
   *                        不丢的话，他正说着话，屏幕上会"咔嚓"跳出一块他早就不问了的
   *                        面板、还要念出声，正好盖住他正在说的那句（见 {@link #interruptVoice}）。
   */
  const applyVoiceResult = (result, gen = voiceGenRef.current) => {
    if (gen !== voiceGenRef.current) return;
    if (!result || !result.type) {
      applyVoiceResult({ type: 'degraded', reply: '我没听明白，您再说一次' }, gen);
      return;
    }
    // <b>换面板的这一刻就把旧面板的倒计时掐掉。</b>
    // 计时器只有一个（voiceAutoCloseRef），而新面板要"念完"才轮到它排
    // （见 schedulePanelAutoClose）—— 这中间隔着几十秒的播报。老人一句接一句地问，
    // 上一块面板的 6 秒倒计时就会在这段播报里到点，把<b>这一块</b>收掉：
    // 他正听着的答案突然没了，还会以为是自己说错了话。所以不等到念完，先斩断。
    // <b>换面板的这一刻就把旧面板的倒计时掐掉。</b>
    // 计时器只有一个（voiceAutoCloseRef），而新面板要"念完"才轮到它排
    // （见 schedulePanelAutoClose）—— 这中间隔着几十秒的播报。老人一句接一句地问，
    // 上一块面板的 6 秒倒计时就会在这段播报里到点，把<b>这一块</b>收掉：
    // 他正听着的答案突然没了，还会以为是自己说错了话。所以不等到念完，先斩断。
    clearVoiceAutoClose();
    setVoiceResult(result);
    // 念完之后要做的事：先办正事，再决定这块面板要不要开始倒计时。
    // 倒计时不在这一刻排（此刻还在播报，见 schedulePanelAutoClose 的说明）。
    const afterSpeak = (fn) => () => {
      fn();
      schedulePanelAutoClose(result.type, result.reply);
    };
    switch (result.type) {
      case 'knowledge':
        // 后端没命中工具时已经把这个问题答出来了（reply 就是答案本身），
        // 直接念给他听 —— 他刚问完，要的是答案，不是让他再点一次按钮做导航选择
        speakThen(result.reply, afterSpeak(() => setVoicePhase('idle')));
        break;
      case 'confirm':
        // 先把"您是让我……吗"问完，念完才亮出「好 / 不用了」
        speakThen(result.reply, afterSpeak(() => setVoicePhase('confirming')));
        break;
      case 'needInfo':
        // 后端还差字段（比如他不知道怎么描述用量），问一句让他补。
        // 这里必须回到 idle 而不是 confirming：这一刻要的是一句内容，不是「好/不用了」，
        // 亮出那两个按钮毫无用处 —— 按「好」也按不出一个药名来。
        // 回到 idle 之后他按着麦克风再说一句，就接回同一件事上了。
        speakThen(result.reply, afterSpeak(() => setVoicePhase('idle')));
        break;
      case 'executed':
        // 数据已经真的变了：日历、药箱、缺药预警、今日已知晓四份一起刷，
        // 否则老人回到首页/回到窗里看到的还是旧状态
        refreshAfterAction();
        speakThen(result.reply, afterSpeak(() => {
          setVoicePhase('idle');
          // 回话念完才轮到冲突：两条共用同一个音频出口，抢在前面的那句会被掐掉，
          // 而回话里「已经给您记到药箱里了」才是他最先要知道的——事办没办成。
          // 语音加药这条路原来完全没有冲突检测，见 checkConflictsAfterVoiceAdd
          if (result.toolName === 'add_medicine_box') {
            checkConflictsAfterVoiceAdd(result.data);
          }
        }));
        break;
      case 'navigate': {
        // 先切页、再播报：回话里那句是「好，到『识别药品』页面了」，
        // 页面得先翻过去，他边听边看到的才是同一件事。
        // 这里刻意<b>不刷那四份清单</b>（不像 executed）——一件数据都没变，
        // 刷了只是白跑四个请求。
        const tab = result.data && result.data.tab;
        if (tab) {
          // 自己切的这一页不算"他走开了"，否则刚带过去提示就被收掉
          voiceNavigateTabRef.current = tab;
          setActiveTab(tab);
          // 该按哪儿由后端说了算（data.spot），前端不再自己存一份映射
          flashSpot(result.data && result.data.spot);
        }
        speakThen(result.reply, afterSpeak(() => setVoicePhase('idle')));
        break;
      }
      case 'uiAction': {
        // 替他按卡片上那颗按钮（念今日养生 / 接着念 / 换一篇 / 不听了）。
        // 课文<b>不在回话里</b>：回话只说「这就念给您听」，念课文交给卡片那条链路，
        // 这样既不会把几百字塞进一句语音，也不会出现两处声音不一样。
        // 刻意<b>不跳页</b>：老人可能在药箱页开口，他只是要听，翻页反而把他带走。
        const lessonAction = result.data && result.data.action;

        // 「接着」这一声不回开场白：他刚听完一段、正等着往下，
        // 「好，这就把今天的养生内容念给您听」插在中间只是白拖一句，
        // 他等着的事是"下一段赶紧来"。
        if (lessonAction === 'speak' && isLessonAwaitingContinue()) {
          setVoicePhase('idle');
          continueLessonReading();
          schedulePanelAutoClose(result.type, result.reply);
          break;
        }

        speakThen(result.reply, () => {
          setVoicePhase('idle');
          if (lessonAction === 'speak') {
            // 卡片不一定在屏幕上（他可能正停在别的页签），念的是 App 手里这份课文，
            // 文本和嗓音都跟点那颗「播报」按钮时一模一样
            speakLessonFromStartOrContinue(dailyLessonRef.current);
          } else if (lessonAction === 'refresh') {
            handleDailyLessonRefresh();
          } else if (lessonAction === 'stop') {
            stopLessonReading();
          }
          schedulePanelAutoClose(result.type, result.reply);
        });
        break;
      }
      case 'rejected':
      case 'degraded':
      default:
        speakThen(result.reply, afterSpeak(() => setVoicePhase('idle')));
        break;
    }
  };

  // 把"麦克风怎么问那句追问"接到最新一份 applyVoiceResult 上（每轮渲染都刷新）。
  // 无依赖数组是故意的：applyVoiceResult 每轮都是新的，钉住某个版本就等于钉住旧状态。
  useEffect(() => {
    lessonAskRef.current = (question) =>
      applyVoiceResult({ type: 'needInfo', reply: question });
  });

  /**
   * 按下麦克风那一刻，屏幕上正摆着什么 —— 交给后端当「指代」的唯一依据。
   * <p>
   * 老人不认字、也报不出「阿司匹林肠溶片」这六个字，但屏幕上每一行都排着队，
   * 他会照着念「第一个我扔了」「药3以后不吃了」。这句话转成文字以后<b>一个药名都没有</b>，
   * 后端只能靠这里告诉它"第 1 行是哪一盒"。
   * <p>
   * 两条分支互斥：详情弹窗与到点窗不会同时开着（到点窗是整屏遮罩）。
   * 只有**真的开着**时才带：关掉之后 selectedDrug 还留着最后看过那一盒，
   * 隔一阵他想加别的药时搭话，就会被错配成上次那一盒。
   * <p>
   * <b>但 {@code tab} 是每次都带的</b>：那两条讲究的是"屏幕上摆着的那盒药/那几行"，
   * 而"老人在哪一页"跟他有没有开着弹窗无关——他问「这个模块有什么用」时，
   * 屏幕上往往一个弹窗都没有，而"这个"指的恰恰是当前这一页。
   */
  const buildVoiceContext = () => {
    // tab 永远带上：老人问「这个模块是干什么的」时，「这个」指的就是当前这一页，
    // 后端没有它就不知道他在哪，只能瞎猜是哪个模块。
    // 原来没有弹窗、也没有到点窗时这里返回 null，等于后端连"他在哪一页"都收不到
    const context = { tab: activeTab };
    if (showDrugDetailModal && selectedDrug && selectedDrug.name) {
      return { ...context, drugName: selectedDrug.name };
    }
    if (showDuePanel && allDueItems.length > 0) {
      return {
        ...context,
        items: allDueItems.map((it) => ({
          kind: it.kind,
          label: [it.time, it.name].filter(Boolean).join(' '),
          drugNames: dueItemDrugNames(it),
          // 这一行此刻的档位（提前提醒/到点/再次提醒/已通知家属）。
          // 后端凭它分清"还在这顿里"和"已经过了这顿"——后者不给老人自己销账。
          stage: it.stage || '',
          // 这一行对应的数据库记录 id：老人说「我吃了」，销的必须是他看见的这一条
          refId: dueItemRefId(it),
        })),
      };
    }
    return context;
  };

  /** 把一句话交给后端判断是"办事"还是"提问" */
  const runVoiceCommand = async (utterance) => {
    const text = (utterance || '').trim();
    if (!text || voiceBusyRef.current) return;
    voiceBusyRef.current = true;
    voiceHeardRef.current = text;
    setVoiceHeard(text);
    // 面板先收掉，它的倒计时也必须一起收：留着那个定时器，
    // 它会在后端的思考/播报期间到点，对一个已经不在屏幕上的面板执行 dismissal，
    // 顺手把相位打回 idle（见 dismissVoicePanel）—— 那是同一个病根的另一半。
    clearVoiceAutoClose();
    setVoiceResult(null);
    setVoicePhase('thinking');
    // 记下这一轮的编号：回来的路上若他按了麦克风（打断），这个号就对不上了
    const gen = voiceGenRef.current;
    try {
      const { response, data } = await authFetch('/api/ai/voice/command', {
        method: 'POST',
        body: JSON.stringify({
          utterance: text,
          // 按下麦克风那一刻，老人正盯着哪一盒药 / 窗里摆着哪几行 —— 只有这边知道
          context: buildVoiceContext(),
        }),
      });
      // /api/ai/** 有每分钟 10 次限流。老人连着说几句很容易撞上，
      // 必须明说是"太快了"，否则他只会觉得语音坏了
      if (response.status === 429) {
        applyVoiceResult({ type: 'degraded', reply: '您说得有点快，缓一分钟再跟我说好吗' }, gen);
        return;
      }
      if (!response.ok || data.code !== 200) {
        applyVoiceResult({ type: 'degraded', reply: data.message || '这句话我没处理明白，您再说一次' }, gen);
        return;
      }
      applyVoiceResult(data.data, gen);
    } catch (e) {
      applyVoiceResult({ type: 'degraded', reply: '网络好像不太好，您等一会儿再说' }, gen);
    } finally {
      // 被作废的那一轮不许解锁：它解锁的其实是**新那一轮**的闸
      //（打断时已经 clear 过一次，新那句正跑着，这里再清一次就等于并发闸失效）
      if (gen === voiceGenRef.current) voiceBusyRef.current = false;
    }
  };

  /** 老人对二次确认的答复（点按钮 或 直接说"好/不用了"） */
  const handleVoiceConfirm = async (accepted) => {
    if (voiceBusyRef.current) return;
    voiceBusyRef.current = true;
    setVoicePhase('thinking');
    // 与 runVoiceCommand 同一套编号：这一轮办到一半被打断，结果同样要丢掉
    const gen = voiceGenRef.current;
    try {
      const { response, data } = await authFetch('/api/ai/voice/confirm', {
        method: 'POST',
        body: JSON.stringify({ accepted }),
      });
      if (response.status === 429) {
        applyVoiceResult({ type: 'degraded', reply: '您说得有点快，缓一分钟再跟我说好吗' }, gen);
        return;
      }
      if (!response.ok || data.code !== 200) {
        applyVoiceResult({ type: 'degraded', reply: data.message || '刚才没能办好，您再说一次' }, gen);
        return;
      }
      applyVoiceResult(data.data, gen);
    } catch (e) {
      applyVoiceResult({ type: 'degraded', reply: '网络好像不太好，您等一会儿再说' }, gen);
    } finally {
      if (gen === voiceGenRef.current) voiceBusyRef.current = false;
    }
  };

  /** 语音提问 → 转给"用药问问"看带出处的详细回答 */
  const askRagFromVoice = () => {
    const q = voiceHeardRef.current;
    dismissVoicePanel();
    if (!q) return;
    setActiveTab('home');
    setRagInjectedQuestion({ text: q, id: Date.now() });
  };

  /** 麦克风识别到一句话之后的统一入口 */
  const handleVoiceUtterance = (text) => {
    const raw = (text || '').trim();
    if (!raw) return;

    // 正在等确认时，先看这句话是不是在回答「好 / 不用了」
    if (voicePhase === 'confirming') {
      const answer = matchConfirmAnswer(raw);
      if (answer !== null) {
        handleVoiceConfirm(answer);
        return;
      }
    }

    const nav = matchNavCommand(raw);
    if (nav) {
      // 老人用语音跳到了别的页面 = 他不再关心刚才那件事了，把面板收掉。
      // 后端那份待确认会自己到期（5 分钟），而且确认按钮已经不在屏幕上，
      // 不可能被误触发。没为它专门加一个"作废"接口：一次性状态不值得产品化。
      if (voiceResult) dismissVoicePanel();
      setActiveTab(nav.tab);
      showToast(`已跳转到：${nav.label}`, 'success');
      return;
    }

    // 既不是确认答复、也不是跳页 → 一律当新指令发给后端。
    // 不必再担心"旧的那件待确认会不会被老人后面一句『好』触发掉"：
    // handle() 开头就会作废旧的 pending（见 VoiceCommandService.handle）。
    // 这里以前是"把问题再问一遍"，那只是为了绕开后端缺的那一步，
    // 代价是老人会卡在一个死循环里出不来（想说别的事，却必须先点「不用了」）。
    // 根因修了，就该让他自然地接着说 —— 这也正是真人的反应。
    runVoiceCommand(raw);
  };

  // ══════════════════════════════════════════════════════════════════════════
  // 到点定时提醒（elder_reminder）→ 弹窗 + 语音播报
  //
  // 为什么必须有这一段：老人说「1 小时后提醒我吃降压药」时，那时他一定不在看屏幕
  // （在看电视、在午睡、在楼下）。后端确实把提醒推到了浏览器，但前端原来只做了
  // 「铃铛未读数 +1」——对一个不看屏幕的老人，那只等于什么都没发生。
  //
  // 数据源刻意选「反查 /api/v1/elder/reminders/due」而不是解析 WebSocket 载荷：
  //   · 推送只覆盖「页面此刻开着」，老人中途刷新过就永远收不到，反查能补上；
  //   · 首次到点与 15 分钟催办是同一个提醒的两条通知，反查天然只有一条，不会弹两次；
  //   · 后端已经算好了时间线档位（stage），前端不必自己数这是第几次推送。
  // 于是 WebSocket 在这里只干一件事：把前端叫醒去反查。
  // ══════════════════════════════════════════════════════════════════════════
  const [dueReminders, setDueReminders] = useState([]);    // 到点还没处理的定时提醒
  const loadDueRemindersRef = useRef(null);
  /**
   * 今天一整天的定时提醒（含还没到点的），只给用药日历时间轴用。
   * <p>
   * <b>为什么不能和 {@code dueReminders} 合成一个</b>：那一个是"此刻该催他的"，
   * 只装已到点的；这一份要装整天，晚上 8 点那条早上就该躺在时间轴上让他看见今天有安排。
   * 合成一个的话，要么日历上少了未到点的行，要么他会从早上起就被晚上那件事弹窗催。
   */
  const [todayReminders, setTodayReminders] = useState([]);
  const loadTodayRemindersRef = useRef(null);
  /**
   * 已经「当面告诉过老人」的到点项键。
   * <p>
   * 一个 Set 同时管住两件事：不重复弹窗、不重复播报——这两件事总是同时发生。
   * <p>
   * 两种到点来源共用这一个 Set，因为它们要回答的是同一个问题：
   * 「这一项，当面跟他说过了吗」。键的构成见 {@link duePlanItems} / {@link dueReminderItems}：
   * 用药项带阶段（阶段一升说明事情变紧急了，必须再说一次），提醒项带 {@code remindAt}
   * 与 {@code stage}（「每天」的提醒一个疗程只占一行、id 从头到尾不变，
   * 只按 id 记会让第二天的同一条被当成"早说过了"而既不弹也不念；
   * 而档位升一格说明事情变紧急了，必须再响）。
   * <p>
   * <b>它是要落盘的</b>（2026-09-26 加）：刷新一次就清空会造成"同一批提醒再弹一遍、再念一遍"。
   * 存哪、怎么读、不是今天怎么办，都在 {@link loadAnnouncedKeys} / {@link saveAnnouncedKeys} 里。
   */
  const announcedKeysRef = useRef(new Set());

  /**
   * 这位老人的那份"说过了"账本读回来了没有。
   * <p>
   * <b>为什么要等它</b>：与 {@code alertAcksLoaded} 同一个道理，只是这次管的是吃药/定时提醒那条。
   * 账本是在登录后那个 effect 里异步读的，而弹窗那个 effect 在挂载时就会跑一遍 ——
   * 不等的话，读盘还没回来、集合还是空的，于是把今天已经说过的一整批<b>又弹一次</b>，
   * 恰好抵消掉落盘的意义。
   * <p>
   * 非老人会话（家属端）不读这份账本，也就不能拿它当闸 —— 所以判据是
   * 「老人会话 + 还没读完」两条同时成立才先不弹。
   */
  const [announcedKeysLoaded, setAnnouncedKeysLoaded] = useState(false);

  /**
   * 今天已回应过的过期/缺药提醒（键见 {@link dueAlertItems} 那一带）。
   * <p>
   * 这份状态存在后端（Redis，键里带当天的日期），前端每次拉回来只是照着它过滤。
   * <b>为什么不能只放前端内存</b>：老人回应完一刷新，同一句提醒又念一遍，
   * 他会以为系统没听见、再点一次；而且他是对 AI 说的那句「我知道了」也走这一份记录，
   * 前端不拉回来就永远不知道他已经回应过。
   */
  const [alertAcks, setAlertAcks] = useState(() => new Set());

  /**
   * 今天已知晓的那份记录是否已经拉到过。
   * <p>
   * <b>为什么必须等它</b>：开屏时它还没回来，{@code alertAcks} 是空的，
   * 于是「所有过期/缺药都还没回应过」——窗会先弹一次、还念一遍，
   * 等他明明早上就回应过了。拉回来之前先不弹，等的就是这一下。
   * <p>
   * 拉失败也置 true：失败时按「都没回应过」处理（宁可多念一次，
   * 也不要让老人以为系统把他的回应弄丢了），一直卡着不弹反而变成"再也没提醒"。
   */
  const [alertAcksLoaded, setAlertAcksLoaded] = useState(false);

  /**
   * 「叫醒点」计数：老人切出去又切回来、或后端推来一条新的到点提醒时 +1。
   * <p>
   * <b>为什么过期/缺药需要它</b>：这两类不进 {@code announcedKeysRef}（它们是
   * 「要人回应才记」，不是「弹过就算说过」）。可这样一来，窗一关、清单还在，
   * 宣布那个 effect 立刻又看到"有没说过的新项"→ 马上重弹，变成关不掉的死循环。
   * 用这个计数器当闸门：<b>只有叫醒点前进过，才允许再弹一次</b>。
   * 这正好是定下来的那套「自动收起后，下一次叫醒点再弹」，
   * 而且是确定性的——不靠定时器去猜"多久算下一次"。
   */
  const [wakeTick, setWakeTick] = useState(0);
  /** 上一次宣布过期/缺药时的叫醒点编号（null = 今天还没宣布过，开屏第一次要弹） */
  const lastAlertWakeRef = useRef(null);

  /** 拉今天的「已知晓」记录 */
  const loadAlertAcks = async () => {
    // 老人端专属接口：家属端会话不许发（原来这里连登录判断都没有，是漏得最狠的一处）
    if (!isElderSession) return;
    try {
      const { response, data } = await authFetch('/api/v1/box/alerts/acknowledged');
      if (response.ok && data?.code === 200) {
        setAlertAcks(new Set(Array.isArray(data.data) ? data.data : []));
      }
    } catch (e) {
      // 拉不到就当作"都没回应过"：宁可多念一次，也不要让老人以为系统把他的回应弄丢了
      console.warn('拉取今日已知晓失败', e);
    } finally {
      // 不论成败都要放行，否则一次网络抖动会让过期/缺药再也不弹（见 alertAcksLoaded 的说明）
      setAlertAcksLoaded(true);
    }
  };
  const loadAlertAcksRef = useRef(null);
  loadAlertAcksRef.current = loadAlertAcks;

  /**
   * 记下「今天这些提醒他知道了」。
   * <p>
   * 前端点按钮与他对 AI 说「我知道了」走的是同一个接口，
   * 所以两边的结果必然一致——不会出现"说了没点上"或"点了又念一遍"。
   */
  const ackAlerts = async (keys) => {
    try {
      const { response, data } = await authFetch('/api/v1/box/alerts/acknowledge', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ keys }),
      });
      if (response.ok && data?.code === 200) {
        setAlertAcks(new Set(Array.isArray(data.data) ? data.data : []));
        setAlertAcksLoaded(true);
        return true;
      }
      return false;
    } catch (e) {
      console.warn('记已知晓失败', e);
      return false;
    }
  };

  /** 反查到点提醒。@return 当前仍待处理的提醒列表 */
  const loadDueReminders = async () => {
    // 老人端专属接口：原来只判「登录了没有」，家属登录后会照发 ⇒ 401（见 isElderSession）
    if (!isElderSession) return [];
    try {
      const { data } = await authFetch('/api/v1/elder/reminders/due');
      if (data?.code !== 200) return [];
      const list = Array.isArray(data.data) ? data.data : [];
      setDueReminders(list);
      return list;
    } catch (e) {
      // 补拉失败不该影响页面其他部分：老人照样可以说「我今天还有什么提醒」走语音链路
      console.warn('补拉到点提醒失败', e);
      return [];
    }
  };
  loadDueRemindersRef.current = loadDueReminders;

  /**
   * 拉今天一整天的定时提醒，喂给用药日历的时间轴。
   * <p>
   * 与 {@code loadDueReminders} 一样吞掉异常：日历少几行提醒，不该让整个用药日历打不开——
   * 老人来这一页第一眼要看的是「今天什么时候吃什么药」。
   */
  const loadTodayReminders = async () => {
    if (!isLoggedIn) {
      setTodayReminders([]);
      return [];
    }
    try {
      const { data } = await authFetch('/api/v1/elder/reminders/today');
      if (data?.code !== 200) return [];
      const list = Array.isArray(data.data) ? data.data : [];
      setTodayReminders(list);
      return list;
    } catch (e) {
      console.warn('拉取今日定时提醒失败', e);
      return [];
    }
  };
  loadTodayRemindersRef.current = loadTodayReminders;

  /**
   * 「此刻该做的事」——两个来源并成同一份清单。
   * <p>
   * 为什么不做「同一时段」的时间比对：这两个来源各自都已经是的「此刻该处理」了——
   * 用药侧是正在到点的计划，提醒侧是查出来的、到点还没处理的。
   * 谁都不需要再跟谁对时间，直接并起来就是答案。
   * 反过来，若靠「±N 分钟算同一时段」这类容差来归并，就凭空造了一个阈值出来：
   * 差一分钟就分成两个窗，而那正是最不该分的时候。
   * <p>
   * 显示什么由这份清单**现算**，不再另存一份"弹窗里现在有什么"的状态：
   * 两份状态一定会走岔——老人点掉一项之后，被点掉的那项从数据里没了，
   * 却还留在窗口那份列表里，他就会以为白点了一下。
   */
  const allDueItems = useMemo(() => {
    // nowTick 不参与计算，但这份清单**依赖时间前进**：用药计划的阶段是随时间走的
    //（提前 15 分钟 → 到时 → 超时），数据没变、时间变了也得重算。
    // 显式引一下而不是用 lint 抑制注释：注释只能说"我知道"，这句能说出"为什么要这样"
    void nowTick;
    return [
      ...duePlanItems(calendarPlans),
      ...dueReminderItems(dueReminders),
      ...dueAlertItems(expiringDrugsResult.expiredDrugs, shortageWarnings, alertAcks),
    ];
  }, [calendarPlans, dueReminders, expiringDrugsResult, shortageWarnings, alertAcks, nowTick]);

  // 每分钟推一下 tick，让上面那份清单自己往前走（清单是老人端的，家属端不用转）
  useEffect(() => {
    if (!isElderSession) return undefined;
    const id = setInterval(() => setNowTick((t) => t + 1), 60 * 1000);
    return () => clearInterval(id);
  }, [isElderSession]);

  /**
   * 唯一的「宣布」出口：把此刻该做的事**一次列全**，弹一个窗、念一句话。
   * <p>
   * <b>为什么只有一个出口</b>：两个来源各弹各的窗时，同一时刻屏幕上会叠着两个弹窗，
   * 而两段播报又共用同一个音频出口（{@code speak()} 一进来就 {@code stopSpeaking()}），
   * 后一句把前一句掐掉。老人多半没在看屏，被掐掉的那半句就是真没听到。
   * <p>
   * <b>为什么卡在 {@code voicePhase === 'idle'} 上</b>：本弹窗是整屏遮罩，
   * 而老人正在答「好 / 不用了」时（{@code confirming}）屏幕上正摆着那两个大按钮——
   * 这时候弹窗盖上去，他就既看不见按钮也点不着，等于把一次对话卡死。
   * 所以语音链路上有事在办时既不抢屏也不抢话，等它回到 idle 再宣布。
   * <p>
   * <b>窗口还开着就什么都不做</b>：这个出口每次拿到新清单都会想开口，但清单刷新
   * 并不等于老人处理掉了眼前这些——到点推送会经 WebSocket 叫前端重拉，
   * 页面重新可见也会重拉。不加这道闸，窗口会在老人还没回应时被换成另一批内容，
   * 而上一批（他一次都没看见、也没听见）已被记成"宣布过"，再也不会出现。
   */
  useEffect(() => {
    if (!isLoggedIn || voicePhase !== 'idle') return;
    if (showDuePanel) return;
    // 账本还没读回来就先别弹：这一刻集合还是空的，弹出去等于把今天已经说过的一整批再说一遍
    if (isElderSession && !announcedKeysLoaded) return;

    // 吃药 / 定时提醒：「弹过就算说过」，键进 announcedKeysRef
    const pending = allDueItems.filter(
      (it) => it.kind !== 'alert' && !announcedKeysRef.current.has(it.key));

    // 过期 / 缺药：只有叫醒点前进过才再弹一次（见 wakeTick 的说明）。
    // 它们已经在 dueAlertItems 里被「今日已知晓」过滤过了，这里不用再判
    const alertPending = allDueItems.filter((it) => it.kind === 'alert');
    const alertsEligible = alertAcksLoaded
      && alertPending.length > 0
      && lastAlertWakeRef.current !== wakeTick;

    if (pending.length === 0 && !alertsEligible) return;

    // 整份清单一起记成"说过了"：念的就是整份清单。
    // 屏幕和耳朵必须是同一份——「耳朵里念了、屏幕上找不到」正是这个模块栽过两次的跟头。
    // 过期/缺药不进这个集合，它们靠 alertAcks 去重
    pending.forEach((it) => announcedKeysRef.current.add(it.key));
    // 记完立刻落盘。掉在这一步和"弹窗出现"之间，老人就得多听一遍同一批提醒，
    // 而这件麻烦恰恰是这次要修的，所以顺序放在弹窗之前。
    saveAnnouncedKeys(user?.id, announcedKeysRef.current);
    if (alertsEligible) lastAlertWakeRef.current = wakeTick;

    setShowDuePanel(true);
    speakThen(buildDueSpeech(allDueItems), () => setVoicePhase('idle'));
    // announcedKeysLoaded 必须在依赖里：账本读回来那一刻要能立刻重跑这个 effect，
    // 否则得等到下一次 nowTick（一分钟一次）才弹，老人开机后要干等一分钟才被提醒。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [allDueItems, voicePhase, isLoggedIn, showDuePanel, wakeTick, alertAcksLoaded, announcedKeysLoaded]);

  /**
   * 清单一空就自己收起窗。
   * <p>
   * 这个收尾不写进「已服用 / 我已完成」两个动作里：它们各自只知道"我这一项没了"，
   * 而"还有没有别的"是清单自己的事。写两遍就一定漏一遍——比如某一项是后端判成漏服
   * 而自己消失的，根本不是被点掉的。
   */
  useEffect(() => {
    if (showDuePanel && allDueItems.length === 0) setShowDuePanel(false);
  }, [showDuePanel, allDueItems]);

  // 登录后先拉一次：登录时可能已经有到点没处理的提醒（比如昨晚那条），
  // 也可能已经有过期的药、快吃完的药
  useEffect(() => {
    if (!isElderSession) return;
    // 换人登录要清干净：上一位的「已知晓」和叫醒点编号都不能留给下一位
    setAlertAcks(new Set());
    setAlertAcksLoaded(false);
    lastAlertWakeRef.current = null;
    // 「说过了」那份账本不能清成空的 —— 它要按人从落盘里捡回来（刷新、重开都得接着记）。
    // 换人时读的是新那位自己的桶，顺带就把上一位的账本换掉了（原先这里没管它，
    // 上一位的"说过了"会留到下一位身上）。
    announcedKeysRef.current = loadAnnouncedKeys(user?.id);
    setAnnouncedKeysLoaded(true);
    loadDueRemindersRef.current?.();
    loadAlertAcksRef.current?.();
  }, [isElderSession, user?.id]);

  // 页面重新可见时再拉一次：老人从别的 App 切回来、或平板息屏唤醒后，
  // WebSocket 可能已经断了却没触发 onclose，这条补拉是那种情况下唯一的兜底。
  // 它同时是一个「叫醒点」：切出去再切回来，过期/缺药该再念一次（见 wakeTick）
  useEffect(() => {
    if (!isElderSession) return;
    const onVisible = () => {
      if (document.visibilityState === 'visible') {
        setWakeTick((t) => t + 1);
        loadDueRemindersRef.current?.();
        loadAlertAcksRef.current?.();
      }
    };
    document.addEventListener('visibilitychange', onVisible);
    return () => document.removeEventListener('visibilitychange', onVisible);
  }, [isElderSession]);


  // 从数据库加载药箱列表
  const loadMedicineBoxList = async (userId) => {
    if (!userId) return;
    
    try {
      const { response, data } = await authFetch(`/api/v1/box/list`);
      
      
      if (response.ok && data.code === 200) {
        // 转换后端数据格式为前端需要的格式
        const drugs = data.data.map(item => ({
          boxItemId: item.boxItemId,
          drugId: item.drugId,
          name: item.drugName,
          genericName: item.genericName,
          tradeName: item.tradeName,
          commonName: item.commonName,
          spec: item.specification,
          dosage: item.dosage,
          frequency: item.frequency,
          startDate: item.startDate,
          endDate: item.endDate,
          expiryDate: item.expiryDate,
          totalQuantity: item.totalQuantity,
          remaining: item.remainingQuantity || item.totalQuantity, // 优先使用剩余数量
          note: item.note,
          status: item.status,
          createdAt: item.createdAt
        }));
        setDrugList(drugs);
      } else {
        console.error('获取药箱列表失败:', data.message);
      }
    } catch (err) {
      console.error('获取药箱列表异常:', err);
    }
  };

  // 加载缺药预警列表
  const loadShortageWarnings = async (userId) => {
    if (!userId) return;
    try {
      const { response, data } = await authFetch(`/api/v1/box/shortage-warnings`);
      if (response.ok && data.code === 200) {
        setShortageWarnings(data.data || []);
      } else {
        console.error('获取缺药预警失败:', data.message);
      }
    } catch (err) {
      console.error('获取缺药预警异常:', err);
    }
  };

  // 加载今日一课
  const fetchDailyLesson = async (overrideUserId) => {
    const userId = overrideUserId || user?.id;
    if (!userId) return;
    setDailyLessonLoading(true);
    try {
      const { response, data } = await authFetch(`/api/v1/daily-lesson/today?userId=${userId}`);
      if (response.ok && data.code === 200) {
        setDailyLesson(data.data);
      } else {
        console.error('获取今日一课失败:', data.message);
      }
    } catch (err) {
      console.error('获取今日一课异常:', err);
    } finally {
      setDailyLessonLoading(false);
    }
  };

  // 重新生成本日一课（换一篇）
  const handleDailyLessonRefresh = async () => {
    if (!user?.id) return;
    // 换一篇 = 这篇不念了：正在念的那一段就停在这儿，
    // 否则新课文回来了、旧课文还在念，两边对不上。
    stopLessonReading();
    try {
      const { response, data } = await authFetch(`/api/v1/daily-lesson/regenerate?userId=${user.id}`, { method: 'POST' });
      if (response.ok && data.code === 200) {
        setDailyLesson(data.data);
      } else {
        console.error('重新生成今日一课失败:', data.message);
      }
    } catch (err) {
      console.error('重新生成今日一课异常:', err);
    }
  };

  // 从数据库加载紧急联系人列表
  const loadEmergencyContacts = async (elderId) => {
    if (!elderId) return;

    try {
      const { response, data } = await authFetch(`/api/emergency/v1/contacts?elderId=${elderId}`);


      if (response.ok && data.code === 200) {
        setEmergencyContacts(data.data);
      } else {
        console.error('获取紧急联系人列表失败:', data.message);
      }
    } catch (err) {
      console.error('获取紧急联系人列表异常:', err);
    }
  };

  // 今日用药计划缓存 key
  const TODAY_PLANS_CACHE_KEY = 'today_plans_cache';

  // 从本地缓存加载用药计划（断网时使用）
  const loadPlansFromCache = () => {
    try {
      const cached = localStorage.getItem(TODAY_PLANS_CACHE_KEY);
      if (cached) {
        let { plans } = JSON.parse(cached);
        
        // 过滤掉已过期药品的用药计划
        const today = new Date();
        today.setHours(0, 0, 0, 0);
        
        plans = plans.filter(plan => {
          const drug = drugList.find(d => d.boxItemId === plan.boxItemId);
          if (!drug) return true;
          
          if (drug.expiryDate) {
            const expiryDate = new Date(drug.expiryDate);
            expiryDate.setHours(0, 0, 0, 0);
            const isExpired = expiryDate < today;
            
            if (isExpired) {
              console.warn(`缓存中的药品已过期，已过滤 - 药品: ${drug.name}, 有效期: ${drug.expiryDate}`);
              return false;
            }
          }
          
          return true;
        });
        
        // 合并本地服药状态
        const plansWithStatus = mergeLocalMedicationStatus(plans);
        setCalendarPlans(plansWithStatus);
        
        const drugIds = new Set(plansWithStatus.map(p => p.drugId).filter(Boolean));
        setDrugsWithPlan(drugIds);
        
        showToast('已加载缓存的用药计划（离线模式）', 'info');
        return true;
      }
    } catch (err) {
      console.error('从缓存加载用药计划失败:', err);
    }
    setCalendarPlans([]);
    setDrugsWithPlan(new Set());
    return false;
  };

  // 从后端加载今日用药计划（根据家庭药箱自动生成）
  // userIdOverride: 可选，登录时直接传入 userId，避免等待 setUser 异步更新
  // This loader is intentionally recreated with the current auth state.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const loadCalendarPlans = async (userIdOverride) => {
    const effectiveUserId = userIdOverride || (user && user.userId);
    if (!effectiveUserId) {
      console.warn('用户未登录，无法加载用药计划');
      setCalendarPlans([]);
      setIsLoadingCalendar(false);
      return;
    }
    
    setIsLoadingCalendar(true);
    
    try {
      const { response, data } = await authFetch(`/api/v1/plan/generate-today?userId=${effectiveUserId}`);
      
      
      if (response.ok && data.code === 200 && data.data) {
        // 转换后端数据格式为前端需要的格式
        let plans = data.data.items.map((item, index) => ({
          id: item.planId || `temp_${index}_${Date.now()}`, // 使用planId或临时ID
          time: getTimeBySlot(item.timeSlot),
          period: item.timeSlotLabel,
          drug: item.drugName,
          dosage: item.dosageAtTime,
          taken: item.status === 'taken',
          missed: item.status === 'missed',
          lateTaken: item.status === 'late_taken',
          planId: item.planId,
          timeSlot: item.timeSlot,
          status: item.status,
          boxItemId: item.boxItemId,
          remainingQuantity: item.remainingQuantity,
          boxDrugName: item.boxDrugName,
          remindBefore: item.remindBefore,
          reminderStage: item.reminderStage || 'none'
        }));

        // 过滤掉已过期药品的用药计划（二次检查，确保数据安全）
        const today = new Date();
        today.setHours(0, 0, 0, 0);
        
        let validPlans = plans.filter(plan => {
          // 如果有boxItemId，在drugList中查找对应药品
          const drug = drugList.find(d => d.boxItemId === plan.boxItemId);
          if (!drug) return true; // 找不到药品信息，保留该计划
          
          // 检查药品是否过期
          if (drug.expiryDate) {
            const expiryDate = new Date(drug.expiryDate);
            expiryDate.setHours(0, 0, 0, 0);
            const isExpired = expiryDate < today;
            
            if (isExpired) {
              console.warn(`用药计划中的药品已过期，已过滤 - 药品: ${drug.name}, 有效期: ${drug.expiryDate}`);
              return false; // 已过期，过滤掉
            }
          }
          
          return true; // 未过期，保留
        });

        // 合并 localStorage 中保存的本地服药状态
        validPlans = mergeLocalMedicationStatus(validPlans);
        
        setCalendarPlans(validPlans);
        // 时间轴上另一半：今天的定时提醒。搭在这里刷新而不是另开一处调用点，
        // 是因为「用药日历什么时候重载」已经有确定的入口（登录、切回本页、语音办完事），
        // 再散出去一处就多一个"忘了同步"的机会
        void loadTodayReminders();
        // 更新已设置用药计划的药品ID集合
        const drugIds = new Set(validPlans.map(p => p.drugId).filter(Boolean));
        setDrugsWithPlan(drugIds);
        
        // 保存到本地缓存（用于断网可读）
        try {
          localStorage.setItem(TODAY_PLANS_CACHE_KEY, JSON.stringify({
            plans: validPlans,
            timestamp: Date.now()
          }));
        } catch (cacheErr) {
          console.error('缓存用药计划失败:', cacheErr);
        }
      } else {
        console.error('获取用药计划失败:', data.message);
        // 尝试从缓存读取
        loadPlansFromCache();
      }
    } catch (err) {
      console.error('获取用药计划异常:', err);
      // 尝试从缓存读取
      loadPlansFromCache();
    } finally {
      setIsLoadingCalendar(false);
    }
  };

  // 保持 ref 始终指向最新的 loadCalendarPlans，供跨日检测使用
  loadCalendarPlansRef.current = loadCalendarPlans;

  // 从后端加载一周用药记录（包括已删除但在查询范围内的记录）
  // This loader is intentionally recreated with the current auth state.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const loadWeeklyMedication = async () => {
    if (!user) {
      console.warn('用户未登录，无法加载用药记录');
      setWeeklyMedicationData(null);
      return;
    }

    setIsLoadingCalendar(true);

    try {
      const { response, data } = await authFetch(`/api/v1/plan/weekly`);


      if (response.ok && data.code === 200 && data.data) {
        setWeeklyMedicationData(data.data);
      } else {
        console.error('获取一周用药记录失败:', data.message);
        setWeeklyMedicationData(null);
      }
    } catch (err) {
      console.error('获取一周用药记录异常:', err);
      setWeeklyMedicationData(null);
    } finally {
      setIsLoadingCalendar(false);
    }
  };

  // 获取今日的 localStorage key 前缀
  const getTodayStorageKey = () => {
    return `medication_status_${new Date().toISOString().split('T')[0]}`;
  };

  // 将本地服药状态保存到 localStorage
  const saveLocalMedicationStatus = (planId, status) => {
    try {
      const key = getTodayStorageKey();
      const savedStatus = JSON.parse(localStorage.getItem(key) || '{}');
      if (status == null) {
        delete savedStatus[planId];
      } else {
        savedStatus[planId] = {
          status: status, // 'taken' 或 null(撤销)
          timestamp: Date.now()
        };
      }
      localStorage.setItem(key, JSON.stringify(savedStatus));
    } catch (err) {
      console.error('保存本地服药状态失败:', err);
    }
  };

  // 合并 localStorage 中的服药状态到计划列表
  const mergeLocalMedicationStatus = (plans) => {
    try {
      const key = getTodayStorageKey();
      const savedStatus = JSON.parse(localStorage.getItem(key) || '{}');
      
      if (Object.keys(savedStatus).length > 0) {
        
        return plans.map(plan => {
          const localStatus = savedStatus[plan.id] || savedStatus[plan.planId];
          if (localStatus && localStatus.status === 'taken') {
            return { ...plan, taken: true, missed: false };
          }
          return plan;
        });
      }
      
      return plans;
    } catch (err) {
      console.error('合并本地服药状态失败:', err);
      return plans;
    }
  };

  // 根据时间段返回对应的时间字符串
  const getTimeBySlot = (timeSlot) => {
    switch (timeSlot) {
      case 'morning': return '08:00';
      case 'noon': return '12:00';
      case 'evening': return '18:00';
      case 'before_bed': return '21:00';
      default: return '08:00';
    }
  };

  // 打开添加到用药日历的弹窗
  const handleOpenAddToPlanModal = (drug, event) => {
    if (event) {
      event.stopPropagation(); // 阻止事件冒泡，避免触发药品详情
    }
    setSelectedDrugForPlan(drug);
    setShowAddToPlanModal(true);
  };

  // 关闭添加到用药日历的弹窗
  const handleCloseAddToPlanModal = () => {
    setShowAddToPlanModal(false);
    setSelectedDrugForPlan(null);
  };

  // 切换用药日历视图（今日/本周）
  const handleCalendarViewChange = (viewMode) => {
    setCalendarViewMode(viewMode);
    
    // 只在没有对应数据时才加载，避免重复请求
    if (viewMode === 'week' && !weeklyMedicationData) {
      loadWeeklyMedication();
    }
    // 今日视图的数据已经在登录时预加载了，不需要再次加载
  };

  // 提交添加到用药日历
  // planArgs = { startDate, endDate, frequency, dosage } ——「打算怎么吃」这一整组。
  // 2026-09-24 起这四项都在**这个弹窗**里填（少爷口径），不再在"加药进药箱"时问：
  // 药箱只管"家里有没有这盒药"，可能只是一盒还没打算吃的备用药。
  const handleSubmitAddToPlan = async (selectedTimeSlots, planArgs) => {
    if (!selectedDrugForPlan || !selectedDrugForPlan.boxItemId) {
      showToast('请选择要添加的药品', 'warning');
      return;
    }

    if (!user || !user.userId) {
      showToast('用户未登录，请先登录', 'warning');
      return;
    }

    if (!selectedTimeSlots || selectedTimeSlots.length === 0) {
      showToast('请至少选择一个服药时间段', 'warning');
      return;
    }

    try {
      const { response, data } = await authFetch('/api/v1/plan/add-from-box', {
        method: 'POST',
        body: JSON.stringify({
          boxItemId: selectedDrugForPlan.boxItemId,
          timeSlots: selectedTimeSlots,
          // 起止日期一并交给后端：后端把区间**写回药箱**（决定每天该不该排、什么时候停），
          // 再把区间内的日历行铺出来。缺了它，后端只能按"今天一天"排，
          // 「吃到哪天」就永远传不过去，老人填了等于白填。
          //
          // 「怎么吃」同理（2026-09-24）：频率决定"隔几天吃一次"与一天几顿，
          // 用量是日历行上的"每次几片"、也是库存扣减的依据 ——
          // 这两栏从加药页搬到这里之后，只有这条链路能把它们送进库里。
          startDate: planArgs?.startDate || null,
          endDate: planArgs?.endDate || null,
          frequency: planArgs?.frequency || null,
          dosage: planArgs?.dosage || null
        })
      });


      if (response.ok && data.code === 200) {
        // 关闭弹窗
        handleCloseAddToPlanModal();

        // 更新已设置用药计划的药品集合
        setDrugsWithPlan(prev => new Set([...prev, selectedDrugForPlan.drugId]));

        // 显示成功提示
        showToast('已添加到用药日历！', 'success');

        // 刷新用药日历数据：今日 + 一周都刷
        loadCalendarPlans();
        if (typeof loadWeeklyMedication === 'function') {
          loadWeeklyMedication();
        }
      } else {
        showToast(data.message || '添加失败，请重试', 'error');
      }
    } catch (error) {
      console.error('添加到用药计划失败:', error);
      showToast('网络连接失败，请稍后重试', 'error');
    }
  };

  const handleLogin = (loginData) => {
    setUser({
      username: loginData.username,
      ...loginData
    });
    setIsLoggedIn(true);
    setRegisterSuccess(''); // 登录成功后清除注册成功提示

    // 用户信息仅保存在React state中，不存localStorage

    // 家属角色直接跳转家属端，不加载老人端数据
    if (loginData.role === 'family') {
      return;
    }

    // 登录成功后加载药箱列表和紧急联系人
    if (loginData.userId) {
      loadMedicineBoxList(loginData.userId);
      loadShortageWarnings(loginData.userId);
      // 登录后立即加载今日用药计划，传入userId避免等待setUser异步更新
      loadCalendarPlans(loginData.userId);

      // 检查已过期且未丢弃的药品
      setTimeout(() => {
        checkTodayExpiredMedicines(loginData.userId);
      }, 500);
    }
    if (loginData.id) {
      loadEmergencyContacts(loginData.id);
    }

    // 加载今日一课
    if (loginData.role !== 'family' && loginData.id) {
      fetchDailyLesson(loginData.id);
    }

    if (loginData.needProfile) {
      setShowProfileModal(true);
    }
  };

  const handleProfileComplete = (profileData) => {
    setUser(prev => ({ ...prev, ...profileData }));
    setShowProfileModal(false);
    // 同上：第一次把档案填完也要让卡片跟上，否则要退出重登才看得到
    if (user?.id) {
      fetchDailyLesson(user.id);
    }
  };

  const handleProfileUpdate = (profileData) => {
    setUser(prev => ({ ...prev, ...profileData }));
    setShowProfileEdit(false);

    // 显示成功提示弹窗
    showToast('个人信息已更新！', 'success');

    // 重新拉一次今日一课（只拉、不重新生成 —— AI 生成只在老人自己点「换一篇」时才跑）。
    // 不加这一行，改完档案得退出重登才能看到卡片跟上新档案（2026-09-26 修）。
    if (user?.id) {
      fetchDailyLesson(user.id);
    }
  };

  const handleAddContact = async () => {
    if (user && user.id) {
      await loadEmergencyContacts(user.id);
      showToast('紧急联系人已添加！', 'success');
    } else {
      console.error('用户ID为空，无法刷新联系人列表');
    }
  };

  const handleDeleteContact = async (contactId) => {
    if (user && user.id) {
      try {
        const { data: result } = await authFetch(`/api/emergency/v1/contacts/${contactId}`, {
          method: 'DELETE'
        });
        
        if (result.code === 200) {
          await loadEmergencyContacts(user.id);
          showToast('联系人已删除！', 'success');
        } else {
          console.error('删除联系人失败:', result.message);
          showToast('删除失败：' + (result.message || '未知错误'), 'error');
        }
      } catch (error) {
        console.error('删除联系人失败:', error);
        showToast('删除失败，请检查网络连接', 'error');
      }
    } else {
      console.error('用户ID为空，无法删除联系人');
    }
  };

  // 打开药品详情弹窗
  const handleOpenDrugDetail = (drug) => {
    setSelectedDrug(drug);
    setShowDrugDetailModal(true);
  };

  // 关闭药品详情弹窗
  const handleCloseDrugDetail = () => {
    setShowDrugDetailModal(false);
    setSelectedDrug(null);
  };

  // 编辑药品
  const handleEditDrug = (drug) => {
    // 关闭药品详情弹窗
    setShowDrugDetailModal(false);
    // 打开编辑弹窗
    setShowEditDrugModal(true);
  };

  // 保存编辑药品
  const handleSaveEditDrug = async (updatedDrug) => {
    // 关闭编辑弹窗
    setShowEditDrugModal(false);
    
    // 更新选中的药品数据（保持详情弹窗打开）
    setSelectedDrug(updatedDrug);
    
    // 显示成功提示
    showToast('药品修改成功！', 'success');
    
    // 重新加载列表（后台刷新，不影响当前详情显示）
    if (user && user.userId) {
      await loadMedicineBoxList(user.userId);
      loadShortageWarnings(user.userId);
    }
  };

  // 删除药品
  const handleDeleteDrug = (drug) => {
    // 打开确认删除弹窗
    setPendingDeleteDrug(drug);
    setShowConfirmDelete(true);
  };

  // 确认删除药品
  const handleConfirmDelete = async () => {
    if (!pendingDeleteDrug) return;
    
    try {
      const { response, data } = await authFetch(`/api/v1/box/${pendingDeleteDrug.boxItemId}`, { method: 'DELETE' });
      
      
      if (response.ok && data.code === 200) {
        // 关闭确认弹窗
        setShowConfirmDelete(false);
        setPendingDeleteDrug(null);
        
        // 关闭详情弹窗
        handleCloseDrugDetail();
        
        // 显示成功提示
        showToast(data.message || '药品删除成功！', 'success');
        
        // 重新加载列表（从数据库获取最新数据）
        if (user && user.userId) {
          await loadMedicineBoxList(user.userId);
        }
      } else {
        showToast(data.message || '删除失败，请重试', 'error');
      }
    } catch (err) {
      console.error('删除药品异常:', err);
      showToast('网络连接失败，请稍后重试', 'error');
    }
  };

  // 取消删除
  const handleCancelDelete = () => {
    setShowConfirmDelete(false);
    setPendingDeleteDrug(null);
  };

  /**
   * 新药入箱后自动检测冲突（只检测与新药相关的冲突）。
   * <p>
   * <b>「哪条冲突说的是新药」按药品库主键判，不按名字判。</b>
   * 同一个药在这套系统里有好几个名字：药箱列表取俗名（药 62 显示「华法林钠」），
   * AI 工具与回话取通用名（「华法林钠片」）。原先两端都拿名字做<b>精确相等</b>比对，
   * 于是名单里混进了同一个药的两种写法（新药自己那一行没被排掉），
   * 而模型报哪一个名字是不定的 —— 报成另一个写法时那条严重冲突就被整条滤掉，
   * 返回「没有冲突」、连报错都没有，<b>老人一句提醒都听不到</b>。id 只有一个写法。
   *
   * @param newDrugName 新药的显示名（回话/药箱列表里的那个写法）
   * @param newDrugId   新药的药品库主键；null/undefined = 药品库里没这药，只能退回按名字认
   * @param currentDrugList 药箱列表（每项要带 drugId 与 displayName 映射出的 name）
   */
  const checkConflictsForNewDrug = async (newDrugName, currentDrugList, newDrugId) => {
    if (!currentDrugList || currentDrugList.length === 0) return { noConflict: true, reason: 'empty' };
    
    try {
      // 「其他药」= 药箱里除**刚加的这一盒**之外的药。排除它必须按 id：
      // 按名字排会漏掉它（它挂在药箱列表里的显示名，和新药名是两个写法），
      // 于是下面发出去的名单里就出现「同一个药的两种写法」——模型报哪一个不定。
      const sameDrug = (drug) => (newDrugId != null && drug.drugId != null)
        ? String(drug.drugId) === String(newDrugId)
        : drug.name === newDrugName;
      const otherDrugs = currentDrugList.filter(drug => !sameDrug(drug));
      if (otherDrugs.length === 0) return { noConflict: true, reason: 'firstDrug' };

      // 名字 → 药品库主键。冲突返回体里只有名字（drugA / drugB），判「这条说的是新药吗」
      // 就拿这张表反查 id。查不到 = 模型把它改成了名单外的写法 —— 那是「说不准」，
      // 既不能说「是」，也不能说「不是」（说错「不是」就是静默丢掉一条严重冲突）。
      const idByName = new Map();
      otherDrugs.forEach(drug => { if (drug.name) idByName.set(drug.name, drug.drugId); });
      if (newDrugName) idByName.set(newDrugName, newDrugId);
      /** true = 这条说的是新药；false = 说的是别的药；null = 名字认不出来 */
      const speaksOfNewDrug = (name) => {
        if (!idByName.has(name)) return null;
        const thatId = idByName.get(name);
        // 两边都有主键 → 按 id 判；有一边没有（药不在药品库里）→ 只能退回按名字
        if (newDrugId != null && thatId != null) return String(thatId) === String(newDrugId);
        return name === newDrugName;
      };
      
      // 只检测新药与药箱中其他药品的冲突
      const drugNames = [newDrugName, ...otherDrugs.map(drug => drug.name)];
      const { data } = await authFetch('/api/conflict/check', {
        method: 'POST',
        body: JSON.stringify(drugNames)
      });
      if (data.code === 200 && data.data) {
        // 过滤出只与新药相关的冲突，并把新药一律摆到 drugA 那一侧。
        // 后端返回的 A/B 是它自己的比对顺序，念出来却是「新加的 X 和药箱里的 Y」——
        // 顺序反过来，老人会以为是他刚买的这盒有问题，而真正要停的是柜子里那盒旧的。
        // 弹窗（drugA ⚡ drugB）也跟着一起正过来。
        const newDrugConflicts = (data.data.conflicts || [])
          .filter((conflict) => {
            const sides = [conflict.drugA, conflict.drugB].map(speaksOfNewDrug);
            if (sides.includes(true)) return true;
            // 一侧认得出、另一侧认不出来 → 认不出来的那一侧只可能是新药（模型把名字改写成了
            // 名单外的写法），这是一条真冲突，必须留：宁可多念一句，也不能静默丢掉一条严重警告。
            // 两侧都认不出来 = 与本次加药无关（例如「阿司匹林 ⚡ 酒精」），照旧丢掉，
            // 否则每加一次药都要把陈年旧账念一遍，老人会以为系统坏了。
            return sides.includes(null) && sides.includes(false)
              && conflict.conflictType === 'DRUG_DRUG';
          })
          .map((conflict) => {
            const sideA = speaksOfNewDrug(conflict.drugA);
            const sideB = speaksOfNewDrug(conflict.drugB);
            // 「刚加的那盒」必须落在 drugA：念的话术和弹窗都固定读 drugA 当新药。
            // 认不出来的那一侧也要摆过去，否则会念成「新加的『阿司匹林』和药箱里的『华法林』」——
            // 老人听着像是他刚买的阿司匹林有问题，而真正要停的是柜子里那盒。
            const needSwap = sideB === true || (sideB === null && sideA === false);
            return needSwap
              ? { ...conflict, drugA: conflict.drugB, drugB: conflict.drugA }
              : conflict;
          });
        
        // 如果没有冲突，返回标记
        if (newDrugConflicts.length === 0) {
          return { noConflict: true, reason: 'noConflictFound' };
        }
        
        // 返回只包含新药相关冲突的结果
        return {
          noConflict: false,
          conflicts: newDrugConflicts,
          statistics: {
            ...data.data.statistics,
            totalConflicts: newDrugConflicts.length,
            severeCount: newDrugConflicts.filter(c => c.severity === 'SEVERE').length,
            moderateCount: newDrugConflicts.filter(c => c.severity === 'MODERATE').length,
            mildCount: newDrugConflicts.filter(c => c.severity === 'MILD').length
          }
        };
      }
    } catch (error) {
      console.error('新药冲突检测失败:', error);
    }
    return null;
  };

  /** 严重程度的念法：跟弹窗上那几个字对齐，别一处写「严重」一处念「重度」 */
  const CONFLICT_SEVERITY_SPOKEN = { SEVERE: '严重', MODERATE: '中度', MILD: '轻微' };

  /**
   * 把一条冲突说成一句老人听得住的话。
   * <p>
   * <b>只念「哪两个药 + 有多严重 + 去找谁」，不念 conflictExplanation。</b>
   * 那是给家里人看的原理（「抑制血小板聚集，增加出血风险」这类），后端口径是不超过 80 字，
   * 一次念这么久老人一个字也留不下，还会把最要紧的「先问过医生」挤到最后
   * —— 而那句话才是他真正要做的。所以只截 riskWarning（后端口径不超过 30 字），
   * 取到第一个句号为止。
   * <p>
   * <b>「有多严重」这一项必须真念出来。</b>严重程度落在「有严重冲突」这个说法上，
   * 词表见 {@link #CONFLICT_SEVERITY_SPOKEN}，与弹窗上那个角标用的是同一个词
   * （一处写「严重」一处念「重度」，他会以为是两回事）。
   * 原先这里算出了 severity 却没有用它，念出去只剩一句「有冲突」——
   * 严重和中度在他耳朵里就完全一样了，而这两者的处理方式并不相同。
   * <p>
   * <b>「药箱里的」只在药品-药品冲突时才说。</b>{@code drugB} 不一定在药箱里：
   * 后端的 ConflictType 里还有食物、酒、保健品，甚至有「吸烟」（DRUG_SMOKING）。
   * 照抄成「药箱里的吸烟」，这话就没法听了。
   */
  const buildConflictSpeech = (conflictResult) => {
    const conflicts = conflictResult?.conflicts || [];
    if (conflicts.length === 0) return '';
    const first = conflicts[0];
    const severity = CONFLICT_SEVERITY_SPOKEN[first.severity] || '';
    const otherSide = first.conflictType === 'DRUG_DRUG'
      ? `药箱里的「${first.drugB}」`
      : `「${first.drugB}」`;
    const risk = (first.riskWarning || first.conflictExplanation || '').split(/[。；;，,]/)[0];
    // 「有严重冲突」而不是「有冲突」——severity 认不出来时退回「有冲突」，不编一个程度
    let speech = `注意，新加的「${first.drugA}」和${otherSide}有${severity}冲突`;
    if (risk) speech += `，${risk}`;
    speech += '。要不要一起吃，您先问过医生再定。';
    if (conflicts.length > 1) {
      speech += `另外还有 ${conflicts.length - 1} 处，家里人可以在屏幕上看。`;
    }
    return speech;
  };

  /**
   * 检测到冲突后，把这件事同时摆到屏幕和耳朵上。
   * <p>
   * <b>只弹窗等于没告诉老人</b>：他不认字，也不会去点那个「我已知晓」。
   * 原来四个加药入口全都只是 {@code setShowConflictAlert(true)}，出声这一步是空的。
   * <p>
   * <b>为什么手动这条路要卡在 {@code voicePhase === 'idle'} 上</b>：
   * 全应用只有 {@code speak()} 这一个音频出口，而它一进来就 {@code stopSpeaking()}。
   * 到点窗正念着「该吃阿司匹林了」的时候硬插一句冲突，老人听到的是半句提醒加半句冲突，
   * 两句都不完整。这一刻只弹窗、不出声——屏幕上的字家属回来看得见，比把提醒掐断强。
   * <p>
   * <b>AI 那条路为什么可以 force</b>：那一句是它自己的回话念完之后、按顺序排上的下一句，
   * 不是抢话（见 {@link #checkConflictsAfterVoiceAdd}）。
   *
   * @param force true = 调用方已经确定此刻没有别的播报在念，不再判 voicePhase
   */
  const presentConflictAlert = (conflictResult, force = false) => {
    if (!conflictResult || conflictResult.noConflict) return;
    setConflictAlertResult(conflictResult);
    setShowConflictAlert(true);
    if (!force && voicePhase !== 'idle') return;
    const speech = buildConflictSpeech(conflictResult);
    if (speech) speakThen(speech, () => setVoicePhase('idle'));
  };

  /**
   * AI 那条链路加完药之后补一次冲突检测。
   * <p>
   * <b>为什么必须补这一处</b>：手动加药的四个入口各自都调了
   * {@link #checkConflictsForNewDrug}，唯独老人对着麦克风说「我买了阿司匹林」这条路口没有。
   * 药确实进了药箱，可它跟柜子里那盒的冲突，从此没有任何人提过一句。
   * <p>
   * <b>为什么要重新拉一次药箱列表</b>：这一句回话是后端在它自己那次请求里办完的，
   * 前端手上的 {@code drugList} 还是加药之前的那一份，拿它去比对等于把新药自己算成「没冲突」。
   * <p>
   * <b>为什么要等回话念完才调它</b>：回话里那句「已经给您记到药箱里了」才是他最先要知道的
   * —— 事办没办成。抢在它前面出声等于把回话掐掉，他会以为药没加上。
   */
  const checkConflictsAfterVoiceAdd = async (data) => {
    const newDrugName = data?.drugName;
    if (!user?.userId || !newDrugName) return;
    try {
      const { response, data: boxData } = await authFetch('/api/v1/box/list');
      if (!response.ok || boxData.code !== 200 || !Array.isArray(boxData.data)) return;
      const latestDrugList = boxData.data.map(item => ({ ...item, name: item.drugName }));
      const conflictResult = await checkConflictsForNewDrug(newDrugName, latestDrugList, data?.drugId);
      if (conflictResult && !conflictResult.noConflict) {
        presentConflictAlert(conflictResult, true);
      }
    } catch (error) {
      console.error('语音加药后的冲突检测失败:', error);
    }
  };

  // 添加药品到药箱（由 AddDrugModal 组件内部调用 API）
  const handleAddDrug = async (drugData) => {
    // 检查是否是过期药品
    if (drugData.expired) {
      // 显示过期弹窗
      setExpiredDrugInfo({
        drugName: drugData.drugName || drugData.genericName || '未知药品',
        expiryDate: drugData.expiryDate || '未知日期'
      });
      setShowExpiredDrugModal(true);
      setShowAddDrugModal(false);
      return;
    }
    
    // 构造新药数据（用于冲突检测）
    const newDrug = {
      boxItemId: drugData.boxItemId,
      drugId: drugData.drugId,
      name: drugData.drugName || drugData.genericName,
      spec: drugData.spec || drugData.specification,
      manufacturer: drugData.manufacturer,
      dosage: drugData.dosage,
      frequency: drugData.frequency,
      startDate: drugData.startDate,
      endDate: drugData.endDate,
      expiryDate: drugData.expiryDate,
      totalQuantity: drugData.totalQuantity,
      remaining: drugData.totalQuantity,
      note: drugData.note
    };
    
    setShowAddDrugModal(false);
    
    // 显示成功提示
    showToast('药品添加成功！', 'success');
    
    // 重新加载药箱列表
    if (user && user.userId) {
      await loadMedicineBoxList(user.userId);
      loadShortageWarnings(user.userId);
      
      // 如果当前在用药日历页面，同时刷新用药计划
      if (activeTab === 'calendar') {
        loadCalendarPlans();
      }
      
      // 新药入箱后自动触发冲突检测
      const conflictResult = await checkConflictsForNewDrug(newDrug.name, drugList, newDrug.drugId);
      // 屏幕弹窗 + 出声一起走同一条出口，见 presentConflictAlert
      if (conflictResult && !conflictResult.noConflict) {
        presentConflictAlert(conflictResult);
      }
      setConflictNeedsRecheck(true);
      setConflictReport(null);
    }
  };

  /**
   * 到点提醒窗里两项的销账。
   * <p>
   * 「已服用」和「我已完成」看着像同一个动作，底下走的是两条完全不同的账：
   * 药箱里的药记在用药计划上（{@code planId}），配好的一包这类定时提醒记在
   * {@code elder_reminder} 上。这个窗把它们摆在一起，但没有权利把两笔账并成一笔——
   * 少销一笔，老人第二天就会发现系统还在催他昨天已经做过的事。
   */
  const handleDueDonePlan = async (item) => {
    if (dueBusyKey) return;
    setDueBusyKey(item.key);
    try {
      // markAsTaken 内部已经 await API + reload 两个视图，这里不再重复 reload。
      // 它一回来 calendarPlans 就变了，allDueItems 会把这一行自然去掉——
      // 不需要手写"从列表里删除它"，那正是两份状态容易走岔的地方
      await markAsTaken(item.id, null);
    } finally {
      setDueBusyKey(null);
    }
  };

  const handleDueDoneReminder = async (item) => {
    if (dueBusyKey) return;
    // 先快照：下面 loadDueReminders 会让这一行从清单里消失，
    // 而这句话说的是**刚完成的这一条**（是不是每天、今天是不是最后一次）
    const finished = item;
    setDueBusyKey(item.key);
    try {
      const { data } = await authFetch(`/api/v1/elder/reminders/${item.reminderId}/done`, { method: 'POST' });
      if (data?.code !== 200) {
        showToast(data?.message || '没能记下，您再点一次', 'error');
        return;
      }
      // ⚠️ 后端「没记上」也回 HTTP 200，靠 {@code changed:false} 区分
      // （见 ElderReminderController#markDone：还没到点 / 已经记过 / 过了这顿归家属）。
      // 一律报「已经记下了」就是报喜不报忧 —— 他会以为记上了，
      // 而家属那边收不到这条记录。这时该把后端那句话原样念给他听：
      // 它已经说清了是哪一种、下一步该等几点或该找谁（定稿那句就是"请和家属确定"）
      if (data?.data?.changed === false) {
        const reply = data.message || '这条提醒已经处理过了';
        showToast(reply, 'info');
        speakThen(reply, () => setVoicePhase('idle'));
        // 清单要重拉：这一条在后端可能已经换了档位（比如刚到 T+15），
        // 屏幕上那个按钮该跟着收掉，否则他会以为"再点一次就成了"而反复点
        await loadDueReminders();
        await loadTodayReminders();
        return;
      }
      showToast('已经记下了', 'success');
      await loadDueReminders();
      // 用药日历上那同一条也要翻成「已完成」——两处显示的是同一件事，
      // 只刷一处的话，他点完按钮回到日历，那一行还挂着「待提醒」
      await loadTodayReminders();
      // 念一句短确认：老人可能根本没在看屏，声音才是他的主要反馈通道。
      // 顺序要紧——播报出口卡在 voicePhase === 'idle' 上，这句念完才轮到它宣布下一批；
      // 音频出口只有一个，叠着念就是互相掐断（同一时刻两段话的毛病就是这么来的）
      speakThen(reminderDoneReply(finished), () => setVoicePhase('idle'));
    } catch (e) {
      showToast('网络好像不太好，您再点一次', 'error');
    } finally {
      setDueBusyKey(null);
    }
  };

  /**
   * 老人点了「知道了」或右上角关闭：只关窗，不改任何状态。
   * <p>
   * 此刻他可能正忙着，不能逼他现在做完；那些事仍是待处理，后端过一会儿会再催一次，
   * 不会因为点过这里就被丢掉。
   */
  const handleDueClose = () => setShowDuePanel(false);

  /**
   * 老人点了窗里的「我知道了」：记下**今天**这些过期/缺药提醒已经回应过，然后关窗。
   * <p>
   * <b>和「暂时不做」是两回事</b>：关窗只是"让开屏幕"，这一分钟不动它还会自己收起；
   * 而「我知道了」是他明确回应过了，今天之内不再念——所以要真的往后端记一笔。
   * <p>
   * <b>只销过期/缺药，不动吃药项</b>：他点这句的意思是"我听懂了"，不是"我吃药了"。
   * 把吃药项一起销掉，家属那边就会看到一条假的服药记录。
   */
  const handleAckAllAlerts = async () => {
    await ackAlerts([ALERT_KEY_ALL]);
    setShowDuePanel(false);
  };

  /** 只回应其中一条（比如他手里正拿着那种药），其余的下次叫醒点还会提醒 */
  const handleAckAlertRow = async (item) => {
    if (dueBusyKey) return;
    setDueBusyKey(item.key);
    try {
      await ackAlerts([item.alertKey]);
    } finally {
      setDueBusyKey(null);
    }
  };

  const handleLogout = () => {
    setIsLoggedIn(false);
    setUser(null);
    setShowProfileModal(false);
    setActiveTab('home');

    // 语音结果面板也一起收掉。它是 createPortal 到 body 上的悬浮块（position: fixed），
    // 登录态没了它却还在 —— 少爷实测就撞见它盖在**登录页**上：退出登录之后屏幕上还挂着
    // 「回答您的问题」，像系统在跟谁说话，而人已经登出了。
    dismissVoicePanel();

    // 清除登录状态和JWT token
    clearAuth();
  };

  // 打开过期药品弹窗
  const handleOpenExpiringDrugsModal = () => {
    setShowExpiringDrugsModal(true);
  };

  // 关闭过期药品弹窗
  const handleCloseExpiringDrugsModal = () => {
    setShowExpiringDrugsModal(false);
  };

  // 关闭添加药品时发现过期的弹窗
  const handleCloseExpiredDrugModal = () => {
    setShowExpiredDrugModal(false);
    setExpiredDrugInfo(null);
  };

  // 关闭已过期且未丢弃药品弹窗
  const handleCloseTodayExpiredModal = () => {
    setShowTodayExpiredModal(false);
    setTodayExpiredDrugs([]);
  };

  // 检查所有已过期且未丢弃的药品（status=active）
  const checkTodayExpiredMedicines = async (userId) => {
    if (!userId) return;
    
    try {
      const { response, data } = await authFetch(`/api/v1/box/expired/today`);
      
      
      if (response.ok && data.code === 200 && data.data && data.data.length > 0) {
        // 有已过期且未丢弃的药品，显示弹窗
        setTodayExpiredDrugs(data.data);
        setShowTodayExpiredModal(true);
      }
    } catch (error) {
      console.error('检查已过期药品失败:', error);
      // 不显示错误提示，避免影响用户体验
    }
  };

  // 点击过期药品查看详情
  const handleExpiringDrugClick = (drug) => {
    setSelectedDrug(drug);
    setShowExpiringDrugsModal(false);
    setShowDrugDetailModal(true);
  };

  // 处理丢弃临期/过期药品
  // eslint-disable-next-line no-unused-vars
  const handleDiscardDrug = async () => {
    if (!selectedDrug || !selectedDrug.boxItemId) {
      showToast('缺少必要参数，无法丢弃', 'error');
      return;
    }

    // 从 React state 获取用户ID
    const currentUserId = user?.userId || user?.id;

    if (!currentUserId) {
      showToast('用户信息异常，请重新登录', 'error');
      return;
    }

    try {
      // 调用后端API更新status为stopped
      const { response, data } = await authFetch(`/api/v1/box/${selectedDrug.boxItemId}`, {
        method: 'PATCH',
        headers: {
          'Content-Type': 'application/json'
        },
        body: JSON.stringify({
          status: 'stopped'
        })
      });

      if (response.ok && data.code === 200) {
        showToast('已标记为丢弃，药品已移除', 'success');
        // 关闭详情弹窗
        setShowDrugDetailModal(false);
        // 重新加载药箱列表
        await loadMedicineBoxList(currentUserId);
      } else {
        showToast(data.message || '丢弃失败', 'error');
      }
    } catch (error) {
      console.error('丢弃药品失败:', error);
      showToast('丢弃失败，请稍后重试', 'error');
    }
  };

  // 处理从药箱卡片直接丢弃药品
  const handleDiscardDrugFromCard = async (drug) => {
    if (!drug || !drug.boxItemId) {
      showToast('缺少必要参数，无法丢弃', 'error');
      return;
    }

    // 从 React state 获取用户ID
    const currentUserId = user?.userId || user?.id;

    if (!currentUserId) {
      showToast('用户信息异常，请重新登录', 'error');
      return;
    }

    try {
      // 调用后端API更新status为stopped
      const { response, data } = await authFetch(`/api/v1/box/${drug.boxItemId}`, {
        method: 'PATCH',
        headers: {
          'Content-Type': 'application/json'
        },
        body: JSON.stringify({
          status: 'stopped'
        })
      });

      if (response.ok && data.code === 200) {
        showToast('已标记为丢弃，药品已移除', 'success');
        // 重新加载药箱列表
        await loadMedicineBoxList(currentUserId);
      } else {
        showToast(data.message || '丢弃失败', 'error');
      }
    } catch (error) {
      console.error('丢弃药品失败:', error);
      showToast('丢弃失败，请稍后重试', 'error');
    }
  };

  const handleFileUpload = (e) => {
    const file = e.target.files[0];
    if (file) {
      const reader = new FileReader();
      reader.onload = (e) => {
        setImagePreview(e.target.result);
      };
      reader.readAsDataURL(file);
    }
  };

  const handleDragOver = (e) => {
    e.preventDefault();
    e.stopPropagation();
    setIsDragging(true);
    
    // 关键：阻止浏览器默认的文件打开行为
    if (e.dataTransfer) {
      e.dataTransfer.dropEffect = 'copy';
    }
  };

  const handleDragLeave = (e) => {
    e.preventDefault();
    e.stopPropagation();
    // 只有当鼠标真正离开上传区域时才设置为非拖拽状态
    const rect = e.currentTarget.getBoundingClientRect();
    const clientX = e.clientX;
    const clientY = e.clientY;
    if (clientX < rect.left || clientX > rect.right || clientY < rect.top || clientY > rect.bottom) {
      setIsDragging(false);
    }
  };

  const handleDrop = (e) => {
    e.preventDefault();
    e.stopPropagation();
    setIsDragging(false);
    
    const file = e.dataTransfer.files[0];
    if (file && file.type.startsWith('image/')) {
      const reader = new FileReader();
      reader.onload = (e) => {
        setImagePreview(e.target.result);
        
        // 同时更新隐藏的文件输入（确保后续分析函数能正确获取文件）
        const dt = new DataTransfer();
        dt.items.add(file);
        fileInputRef.current.files = dt.files;
        
        
        // 自动开始识别
        setTimeout(() => {
          analyzeImage();
        }, 100);
      };
      reader.readAsDataURL(file);
    } else {
      console.warn('拖拽的文件不是图片类型');
      showToast('请选择图片文件！', 'warning');
    }
    
    // 确保焦点回到窗口，关闭可能的文件对话框
    window.focus();
  };

  const handleDragEnter = (e) => {
    e.preventDefault();
    e.stopPropagation();
    setIsDragging(true);
  };

  // 监听认证过期事件，自动跳转到登录页
  useEffect(() => {
    const handleAuthExpired = () => {
      setIsLoggedIn(false);
      setUser(null);
      showToast('认证已过期，请重新登录', 'error');
    };
    window.addEventListener('elder-auth-expired', handleAuthExpired);
    return () => window.removeEventListener('elder-auth-expired', handleAuthExpired);
  }, [showToast]);

  // 页面加载时恢复登录状态：家属端 token 优先，否则检查老人端 token
  // 用户信息通过API获取，不依赖localStorage
  // 自动恢复登录逻辑已禁用 - 用户每次需要手动登录
  /*
  useEffect(() => {
    // 家属端恢复
    if (isGuardianAuthenticated()) {
      const guardianToken = getGuardianToken();
      if (guardianToken) {
        // 通过API获取家属用户信息
        fetch('/api/v1/user/profile', {
          headers: { 'Authorization': `Bearer ${guardianToken}` }
        })
        .then(res => res.json())
        .then(data => {
          if (data.code === 200 && data.data && data.data.role === 'family') {
            // 不自动切换loginMode，保持当前状态（默认elder）
            // setLoginMode('guardian');  // 注释掉自动切换逻辑
            setUser(data.data);
            setIsLoggedIn(true);
          } else {
            // token无效，清除并跳登录
            clearAuth();
          }
        })
        .catch(() => {
          clearAuth();
        });
        return;
      }
    }

    // 老人端恢复
    if (isAuthenticated()) {
      const elderToken = getToken();
      if (elderToken) {
        fetch('/api/v1/user/profile', {
          headers: { 'Authorization': `Bearer ${elderToken}` }
        })
        .then(res => res.json())
        .then(data => {
          if (data.code === 200 && data.data && data.data.role && data.data.role !== 'family') {
            const userData = data.data;
            setUser(userData);
            setIsLoggedIn(true);

            // 加载老人端数据
            if (userData.id) {
              loadMedicineBoxList(userData.userId);
              loadShortageWarnings(userData.userId);
              loadCalendarPlans(userData.userId);
              loadEmergencyContacts(userData.id);
              fetchDailyLesson(userData.id);
            }
          } else {
            // token无效或角色不对，清除并跳登录
            clearAuth();
          }
        })
        .catch(() => {
          clearAuth();
        });
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  */

  // Token过期事件监听 - 自动跳转到对应登录页
  useEffect(() => {
    const handleElderAuthExpired = () => {
      setUser(null);
      setIsLoggedIn(false);
      setLoginMode('elder'); // 跳转到老人端登录
    };

    const handleGuardianAuthExpired = () => {
      setUser(null);
      setIsLoggedIn(false);
      setLoginMode('guardian'); // 跳转到家属端登录
    };

    window.addEventListener('elder-auth-expired', handleElderAuthExpired);
    window.addEventListener('guardian-auth-expired', handleGuardianAuthExpired);

    return () => {
      window.removeEventListener('elder-auth-expired', handleElderAuthExpired);
      window.removeEventListener('guardian-auth-expired', handleGuardianAuthExpired);
    };
  }, []);

  // WebSocket 连接管理 - 老人端实时通知
  useEffect(() => {
    if (!user || user.role === 'family' || !user.id) return;

    const connectWebSocket = () => {
      const wsProtocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      // 与 HTTP 请求保持同源（相对路径 /api/... 的做法一致）：
      // Docker 下经 nginx 80 端口的 /ws/ 反向代理到后端；
      // 开发模式下由 src/setupProxy.js 的 /ws 代理规则转发到本机 8080。
      // 不能写死 :8080 —— 后端容器的 8080 未映射到宿主机，会直接连接被拒。
      // token 通过查询参数传递，因为浏览器 WebSocket API 无法自定义请求头，
      // 后端拦截器同时支持查询参数与 Authorization 头两种方式。
      const host = window.location.host;
      const token = getToken();
      const wsUrl = `${wsProtocol}//${host}/ws/notifications?token=${encodeURIComponent(token || '')}&elderId=${user.id}`;
      try {
        const ws = new WebSocket(wsUrl);
        wsRef.current = ws;

        ws.onopen = () => {
          setWsConnected(true);
        };

        ws.onmessage = (event) => {
          try {
            const msg = JSON.parse(event.data);
            if (msg.type === 'new_notification') {
              // 收到新通知，更新未读数
              setNotificationUnreadCount(prev => prev + 1);
              // 到点定时提醒：这里只负责"把前端叫醒"，弹窗要显示什么一律反查
              // /api/v1/elder/reminders/due —— 保证不管这条推送有没有收到过，
              // 老人看到的都是同一份、且只有一份待办清单（见那段的注释）
              if (msg.data?.notificationType === 'elder_reminder') {
                // 这里也是一个「叫醒点」：正好有药到点，过期/缺药跟着再念一次
                setWakeTick((t) => t + 1);
                loadDueRemindersRef.current?.();
              }
            }
          } catch (e) {
            // 忽略解析错误
          }
        };

        ws.onclose = () => {
          wsRef.current = null;
          setWsConnected(false);
          // 5秒后重连
          setTimeout(() => {
            if (user && user.role !== 'family' && user.id) {
              connectWebSocket();
            }
          }, 5000);
        };

        ws.onerror = (error) => {
          console.warn('WebSocket连接错误');
          ws.close();
        };
      } catch (e) {
        console.warn('WebSocket连接失败，将使用轮询模式');
        setWsConnected(false);
      }
    };

    connectWebSocket();

    return () => {
      if (wsRef.current) {
        wsRef.current.close();
        wsRef.current = null;
      }
    };
  }, [user, user?.id, user?.role]);

  // 全局阻止拖拽默认行为，防止文件被浏览器打开
  useEffect(() => {
    const preventDefault = (e) => {
      e.preventDefault();
      e.stopPropagation();
    };

    // 阻止所有拖拽的默认行为
    document.addEventListener('dragover', preventDefault);
    document.addEventListener('dragenter', preventDefault);
    document.addEventListener('drop', preventDefault);

    return () => {
      // 组件卸载时移除监听器
      document.removeEventListener('dragover', preventDefault);
      document.removeEventListener('dragenter', preventDefault);
      document.removeEventListener('drop', preventDefault);
    };
  }, []);

  // 这里原来挂着两段「用药提醒」逻辑：一段把播报方法挂到 window 上给弹窗用，
  // 一段每分钟轮询 calendarPlans、在阶段升级时打开用药窗并自己念一句。
  // 现在都并进上面的 allDueItems（清单）+ 宣布出口（一个窗、一句话），
  // 不要再单独加回来：两段播报各自念，就会互相掐断。

  // 跨日检测：页面长时间不刷新时，发现日期变化则自动刷新今日用药计划
  // 解决"昨天开着页面到今天，日历仍是昨天数据"的问题
  useEffect(() => {
    // 跨日重载的是**老人端**的今日计划，家属端不发（见 isElderSession）
    if (!isElderSession) return;

    const checkDateChange = () => {
      const todayKey = getLocalDateKey();
      if (lastDateRef.current && lastDateRef.current !== todayKey) {
        lastDateRef.current = todayKey;
        // 清空昨日缓存，避免断网时误读昨天的计划
        localStorage.removeItem(TODAY_PLANS_CACHE_KEY);
        // 重新加载今日用药计划（通过 ref 调用最新版本，避免闭包陈旧）
        if (loadCalendarPlansRef.current) {
          loadCalendarPlansRef.current();
        }
      } else if (!lastDateRef.current) {
        lastDateRef.current = todayKey;
      }
    };

    const intervalId = setInterval(checkDateChange, 60 * 1000); // 每分钟检查一次
    return () => clearInterval(intervalId);
  }, [isElderSession]);

  // 用药窗自己那段「打开就念一句」也一并去掉了：现在到点这一句话只有一个来源
  // （ElderDueModal 的 buildDueSpeech），念的就是窗里列着的那份清单。
  // 留着它就会变成第二个出口——同一时刻两句话，后一句把前一句掐掉。

  // 调用后端追问API
  const handleAskFollowUp = async () => {
    if (!followUpQuestion.trim() || isFollowUpLoading) return;

    const userMessage = { role: 'user', content: followUpQuestion.trim() };
    const newMessages = [...followUpMessages, userMessage];
    setFollowUpMessages(newMessages);
    setFollowUpQuestion('');
    setIsFollowUpLoading(true);

    try {
      // 构造药品详细信息对象
      const drugDetail = {
        genericName: selectedDrug.name,
        tradeName: selectedDrug.tradeName || '',
        specification: selectedDrug.spec || selectedDrug.specification || '',
        manufacturer: selectedDrug.manufacturer || '',
        ingredient: selectedDrug.ingredient || '',
        indications: selectedDrug.indications || '',
        usage: selectedDrug.usage || selectedDrug.dosage || '',
        precautions: selectedDrug.precautions || '',
        adverseReactions: selectedDrug.adverseReactions || ''
      };

      const { data } = await authFetch('/api/ai/follow-up-question', {
        method: 'POST',
        body: JSON.stringify({
          drugDetail,
          question: userMessage.content,
          conversationHistory: newMessages.slice(-12).map(m => ({ role: m.role, content: m.content }))
        })
      });
      if (data.code === 200 && data.data) {
        setFollowUpMessages(prev => [...prev, { role: 'assistant', content: data.data }]);
      } else {
        setFollowUpMessages(prev => [...prev, { role: 'assistant', content: '抱歉，我暂时无法回答这个问题，请稍后再试。' }]);
      }
    } catch (error) {
      setFollowUpMessages(prev => [...prev, { role: 'assistant', content: '网络异常，请检查网络连接后重试。' }]);
    } finally {
      setIsFollowUpLoading(false);
    }
  };

  // 监听activeTab变化，离开上传页面时清除图片
  useEffect(() => {
    if (activeTab !== 'upload') {
      // 离开上传页面时清除图片预览
      setImagePreview(null);
      if (fileInputRef.current) {
        fileInputRef.current.value = '';
      }
    }

    // 切换到用药日历时，只在数据为空时才加载（避免每次切换都重新加载）
    if (activeTab === 'calendar' && isLoggedIn) {
      // 提醒那一半每次进这一页都刷：它说的是"今天还剩什么事"，是随时间走的；
      // 而服药计划那半天不变，走下面的缓存判断就够了
      loadTodayRemindersRef.current?.();
      // 如果已经有数据，不重新加载，提升用户体验
      if (calendarViewMode === 'today' && calendarPlans.length === 0) {
        loadCalendarPlansRef.current?.();
      } else if (calendarViewMode === 'week' && !weeklyMedicationData) {
        loadWeeklyMedicationRef.current?.();
      }
    }

    // 切换到冲突检测页面时，自动调用本地规则快速检测
    if (activeTab === 'conflict' && drugList.length >= 2) {
      const doAutoCheck = async () => {
        setIsAutoChecking(true);
        setAutoCheckResult(null);
        try {
          const drugNames = drugList.map(d => d.name);
          const { data } = await authFetch('/api/conflict/quick-check-local', {
            method: 'POST',
            body: JSON.stringify(drugNames)
          });
          if (data.code === 200 && data.data) {
            setAutoCheckResult(data.data);
          }
        } catch (err) {
          console.error('自动快速检测失败:', err);
        } finally {
          setIsAutoChecking(false);
        }
      };
      doAutoCheck();
    } else if (activeTab === 'conflict') {
      // 药品不足2种，清除之前的自动检测结果
      setAutoCheckResult(null);
    }
  }, [activeTab, isLoggedIn, calendarPlans.length, calendarViewMode, drugList, weeklyMedicationData]);

  const [ocrTaskId, setOcrTaskId] = useState(null);
  const [ocrPolling, setOcrPolling] = useState(false);
  const [elderlyGuide, setElderlyGuide] = useState(''); // 老年友好用药指导
  const [isLoadingGuide, setIsLoadingGuide] = useState(false); // 是否正在加载AI指导
  const [followUpMessages, setFollowUpMessages] = useState([]); // 追问对话消息列表
  const [followUpQuestion, setFollowUpQuestion] = useState(''); // 当前追问输入
  const [isFollowUpLoading, setIsFollowUpLoading] = useState(false); // 追问加载中

  // 追问消息变化时自动滚动到底部（用户发送新问题后跳到最下方）
  useEffect(() => {
    if (followUpMessagesRef.current) {
      followUpMessagesRef.current.scrollTop = followUpMessagesRef.current.scrollHeight;
    }
  }, [followUpMessages, isFollowUpLoading, followUpMessagesRef]);

  // 当selectedDrug变化时，自动调用AI生成老年友好指导
  useEffect(() => {
    if (selectedDrug && selectedDrug.name) {
      fetchElderlyGuide(selectedDrug);
    }
    // 切换药品时清空追问消息和播放状态
    setFollowUpMessages([]);
    setFollowUpQuestion('');
    stopFollowUpSpeaking();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selectedDrug?.name, selectedDrug?.usage, selectedDrug?.precautions]);

  // 调用AI生成老年友好用药指导（三层保障策略）
  const fetchElderlyGuide = async (drugInfo) => {
    if (!drugInfo || !drugInfo.name) return;
    
    setIsLoadingGuide(true);
    setElderlyGuide('');
    
    try {
      // 构造药品详细信息对象
      const drugDetail = {
        genericName: drugInfo.name,
        tradeName: drugInfo.tradeName || '',
        specification: drugInfo.spec || drugInfo.specification || '',
        manufacturer: drugInfo.manufacturer || '',
        category: drugInfo.category || '',
        ingredient: drugInfo.ingredient || '',
        indications: drugInfo.indications || '',
        usage: drugInfo.usage || drugInfo.dosage || '',
        precautions: drugInfo.precautions || '',
        adverseReactions: drugInfo.adverseReactions || '',
        description: drugInfo.description || ''
      };

      
      // 第一层：尝试调用后端 AI 服务
      const { data } = await authFetch('/api/ai/elderly-guide', {
        method: 'POST',
        body: JSON.stringify(drugDetail)
      });
      
      if (data.code === 200 && data.data) {
        // 将<br/>标签替换为换行符，方便阅读
        const guideText = data.data.replace(/<br\/>/g, '\n');
        setElderlyGuide(guideText);
        return; // 成功则直接返回
      } else {
        console.error('❌ 后端 AI 服务失败:', data.message);
        throw new Error(data.message || '后端 AI 服务异常');
      }
    } catch (error) {
      console.error('️ 后端 AI 服务异常，尝试 DeepSeek 兜底:', error);
      
      // 第二层：使用 DeepSeek API 作为兜底
      try {
        await callDeepSeekForGuide(drugInfo);
        return;
      } catch (deepseekError) {
        console.error('❌ DeepSeek 兜底也失败，使用本地规则集:', deepseekError);
        
        // 第三层：使用本地扩充的规则集生成
        const fallbackGuide = generateFallbackGuide(drugInfo);
        setElderlyGuide(fallbackGuide);
        showToast('已使用本地用药指导（AI服务暂时不可用）', 'info');
      }
    } finally {
      setIsLoadingGuide(false);
    }
  };

  // DeepSeek 兜底函数
  const callDeepSeekForGuide = async (drugInfo) => {
    try {
      const prompt = `你是一位专业的药师，专门为老年人提供用药指导。请用通俗易懂、温暖亲切的语言，为一位老年患者解释以下药品的使用方法。

药品信息：
- 药品名称：${drugInfo.name}
- 商品名：${drugInfo.tradeName || '无'}
- 规格：${drugInfo.spec || drugInfo.specification || '无'}
- 生产厂家：${drugInfo.manufacturer || '无'}
- 药品类别：${drugInfo.category || '无'}
- 主要成分：${drugInfo.ingredient || '无'}
- 适应症：${drugInfo.indications || '无'}
- 用法用量：${drugInfo.usage || drugInfo.dosage || '无'}
- 注意事项：${drugInfo.precautions || '无'}
- 不良反应：${drugInfo.adverseReactions || '无'}
- 详细说明：${drugInfo.description || '无'}

请按照以下格式生成用药指导（每个部分都要有）：

1. 【这是什么药】：简单说明这个药是治什么病的
2. 【怎么吃】：详细说明用法用量，用老年人能听懂的话
3. 【什么时候吃】：说明最佳服用时间
4. 【特别要注意】：列出重要的注意事项和禁忌
5. 【可能出现的不舒服】：说明可能的不良反应，但要让老人不要过度担心
6. 【保存方法】：如何正确保存药品
7. 【温馨提醒】：给老人的贴心建议

要求：
- 语言要通俗易懂，避免专业术语
- 语气要温暖亲切，像跟家里长辈说话一样
- 重点内容要用强调的语气
- 适当使用表情符号增加亲和力
- 控制在500字以内
- 用中文回答`;

      
      const { data } = await authFetch('/api/ai/deepseek/chat', {
        method: 'POST',
        body: JSON.stringify({
          messages: [{ role: 'user', content: prompt }],
          model: 'deepseek-chat',
          temperature: 0.7,
          max_tokens: 800
        })
      });
      
      if (data.choices && data.choices[0]) {
        const aiResponse = data.choices[0].message.content;
        setElderlyGuide(aiResponse);
      } else {
        throw new Error('DeepSeek API 返回异常');
      }
    } catch (error) {
      console.error('DeepSeek API 调用失败:', error);
      throw error; // 向上抛出错误，让外层捕获并使用本地规则集
    }
  };

  // 生成备用老年友好指导（当AI不可用时使用）
  // 采用三层保障策略：后端AI -> DeepSeek兜底 -> 本地规则集
  const generateFallbackGuide = (drugInfo) => {
    // ========== 配置区域 ==========
    
    // 1. 药品分类关键词映射
    const drugCategories = {
      '降压药': ['硝苯地平', '氨氯地平', '沙坦', '厄贝沙坦', '卡托普利', '缬沙坦', '氯沙坦'],
      '降糖药': ['二甲双', '格列美脲', '阿卡波糖', '胰岛素', '格列齐特', '罗格列酮'],
      '抗生素': ['阿莫西林', '头孢', '罗红霉素', '左氧氟沙星', '青霉素', '阿奇霉素'],
      '止痛药': ['布洛芬', '对乙酰氨基酚', '阿司匹林', '双氯芬酸', '塞来昔布'],
      '感冒药': ['感康', '白加黑', '泰诺', '999感冒灵', '快克', '新康泰克'],
      '胃药': ['奥美拉唑', '雷尼替丁', '铝碳酸镁', '多潘立酮', '泮托拉唑'],
      '安眠药': ['艾司唑仑', '佐匹克隆', '劳拉西泮', '地西泮'],
      '心脏病药': ['硝酸甘油', '速效救心丸', '地高辛', '单硝酸异山梨酯']
    };
    
    // 2. 服用时间关键词规则
    const timingRules = [
      { keywords: ['空腹', '饭前1小时', '清晨'], text: '建议在早上起床后空腹吃，这样吸收效果最好' },
      { keywords: ['饭前', '餐前', '吃饭前半小时'], text: '建议在吃饭前半个小时吃，这样药效会更好' },
      { keywords: ['饭后', '餐后', '吃完饭'], text: '建议在吃完饭半小时后吃，这样可以减少对胃的刺激' },
      { keywords: ['睡前', '临睡', '晚上睡觉前'], text: '建议在晚上睡觉前30分钟吃' },
      { keywords: ['晨起', '早晨'], text: '建议在早上起床后吃' },
      { keywords: ['中午', '午餐'], text: '建议在中午午饭后吃' }
    ];
    
    // 3. 禁忌事项关键词库（扩展版）
    const contraindications = {
      '饮酒': {
        keywords: ['酒', '酒精', '啤酒', '白酒', '红酒', '黄酒'],
        warning: '服药期间千万不要喝酒，包括啤酒、白酒、红酒等所有含酒精的饮料',
        severity: 'high'
      },
      '驾驶': {
        keywords: ['开车', '驾驶', '操作机械', '高空作业'],
        warning: '吃完药后最好不要开车或操作机器，因为可能会犯困或头晕',
        severity: 'high'
      },
      '孕妇禁用': {
        keywords: ['孕妇禁用', '妊娠禁用', '孕妇不宜'],
        warning: '如果您怀孕了，这个药千万不能吃，一定要告诉医生',
        severity: 'critical'
      },
      '哺乳期禁用': {
        keywords: ['哺乳期禁用', '哺乳禁用'],
        warning: '如果您正在喂奶，这个药不能吃，会影响宝宝',
        severity: 'critical'
      },
      '肝肾功能': {
        keywords: ['肝功能', '肾功能', '肝肾损害'],
        warning: '如果您的肝脏或肾脏不好，吃这个药要小心，最好先问问医生',
        severity: 'medium'
      },
      '过敏': {
        keywords: ['过敏', '过敏反应'],
        warning: '如果您对这种药或以前吃过类似的药有过敏反应，千万不能再吃',
        severity: 'critical'
      },
      '儿童禁用': {
        keywords: ['儿童禁用', '小儿禁用', '18岁以下禁用'],
        warning: '这个药不适合小孩子吃，如果是给孩子用药一定要咨询医生',
        severity: 'high'
      },
      '老人慎用': {
        keywords: ['老年', '老人慎用', '65岁以上'],
        warning: '年纪大了吃这个药要特别小心，剂量可能需要调整',
        severity: 'medium'
      },
      '相互作用': {
        keywords: ['药物相互作用', '不能同服', '避免合用'],
        warning: '这个药不能和其他某些药一起吃，如果您同时在吃别的药，一定要告诉医生',
        severity: 'high'
      }
    };
    
    // 4. 常见不良反应模板
    const commonSideEffects = {
      '胃肠道反应': ['恶心', '呕吐', '胃痛', '腹泻', '便秘', '腹胀'],
      '神经系统': ['头晕', '头痛', '嗜睡', '失眠', '乏力'],
      '皮肤反应': ['皮疹', '瘙痒', '红肿', '荨麻疹'],
      '心血管': ['心慌', '心跳加快', '血压变化'],
      '其他': ['口干', '口苦', '食欲下降', '体重变化']
    };
    
    // ========== 生成逻辑 ==========
    
    const usage = drugInfo.usage || drugInfo.dosage || '';
    const precautions = drugInfo.precautions || '';
    const adverseReactions = drugInfo.adverseReactions || '';
    const indications = drugInfo.indications || '';
    const category = drugInfo.category || '';
    
    let guide = `您好，您查询的药品是【${drugInfo.name}】。\n\n`;
    
    // 1. 药品用途说明
    if (indications) {
      guide += `【治什么病】：${indications}\n\n`;
    } else if (category) {
      guide += `【药品类型】：这是${category}类药物\n\n`;
    }
    
    // 2. 用法用量
    if (usage) {
      guide += `【怎么吃】：${usage}\n\n`;
    } else {
      guide += `【怎么吃】：请按照医生说的剂量来吃，不要自己随便增减\n\n`;
    }
    
    // 3. 服用时间智能判断
    let timingFound = false;
    for (const rule of timingRules) {
      if (rule.keywords.some(kw => usage.includes(kw))) {
        guide += `【什么时候吃】：${rule.text}\n\n`;
        timingFound = true;
        break;
      }
    }
    if (!timingFound) {
      guide += `【什么时候吃】：按照医生说的时间吃就好，一般是早中晚各一次\n\n`;
    }
    
    // 4. 检测药品类别并给出针对性建议
    let detectedCategory = null;
    for (const [catName, keywords] of Object.entries(drugCategories)) {
      if (keywords.some(kw => drugInfo.name.includes(kw) || (drugInfo.genericName && drugInfo.genericName.includes(kw)))) {
        detectedCategory = catName;
        break;
      }
    }
    
    if (detectedCategory) {
      guide += `【药品类别】：这是${detectedCategory}\n\n`;
      
      // 根据类别给出特殊提醒
      // eslint-disable-next-line default-case
      switch(detectedCategory) {
        case '降压药':
          guide += `【特别提醒】：降压药要坚持每天吃，不能随便停药。最好在固定时间吃，比如每天早上起床后。记得定期量血压哦。\n\n`;
          break;
        case '降糖药':
          guide += `【特别提醒】：降糖药一定要按时吃，特别是饭前吃的药，要在吃饭前半小时就准备好。平时要注意监测血糖。\n\n`;
          break;
        case '抗生素':
          guide += `【特别提醒】：抗生素要吃够疗程，即使症状好了也不能提前停药，否则容易复发。一般要吃5-7天。\n\n`;
          break;
        case '止痛药':
          guide += `【特别提醒】：止痛药不要长期大量吃，连续吃超过3天就要去看医生了。饭后吃可以减少对胃的刺激。\n\n`;
          break;
        case '安眠药':
          guide += `【特别提醒】：安眠药要在睡前30分钟吃，吃了之后就不要再做别的事情了，直接准备睡觉。第二天早上起来可能会觉得有点晕，这是正常的。\n\n`;
          break;
        case '心脏病药':
          guide += `【特别提醒】：心脏病的药一定要随身携带，特别是硝酸甘油这类急救药。如果出现胸痛胸闷要立即含服。\n\n`;
          break;
      }
    }
    
    // 5. 注意事项和禁忌（扩展版）
    const importantWarnings = [];
    const mediumWarnings = [];
    const criticalWarnings = [];
    
    for (const [, data] of Object.entries(contraindications)) {
      if (data.keywords.some(kw => precautions.includes(kw) || indications.includes(kw))) {
        if (data.severity === 'critical') {
          criticalWarnings.push(data.warning);
        } else if (data.severity === 'high') {
          importantWarnings.push(data.warning);
        } else {
          mediumWarnings.push(data.warning);
        }
      }
    }
    
    if (criticalWarnings.length > 0) {
      guide += `️ 【重要警告】：\n`;
      criticalWarnings.forEach(w => guide += `• ${w}\n`);
      guide += `\n`;
    }
    
    if (importantWarnings.length > 0) {
      guide += `【特别注意】：\n`;
      importantWarnings.forEach(w => guide += `• ${w}\n`);
      guide += `\n`;
    }
    
    if (mediumWarnings.length > 0) {
      guide += `【温馨提示】：\n`;
      mediumWarnings.forEach(w => guide += `• ${w}\n`);
      guide += `\n`;
    }
    
    // 6. 不良反应说明（更友好）
    if (adverseReactions && adverseReactions !== '暂无详细信息') {
      guide += `【可能出现的不舒服】：\n`;
      
      // 尝试匹配常见不良反应
      let matchedEffects = [];
      for (const [catName, effects] of Object.entries(commonSideEffects)) {
        const found = effects.filter(effect => adverseReactions.includes(effect));
        if (found.length > 0) {
          matchedEffects.push({ category: catName, effects: found });
        }
      }
      
      if (matchedEffects.length > 0) {
        matchedEffects.forEach(({ category, effects }) => {
          guide += `• ${category}：可能会有${effects.join('、')}等情况\n`;
        });
      } else {
        guide += `${adverseReactions}\n`;
      }
      
      guide += `\n如果出现这些情况不要太紧张，大多数都是轻微的。但如果感觉很难受或者持续不好转，一定要去找医生看看。\n\n`;
    }
    
    // 7. 保存和丢弃提醒
    guide += `【保存方法】：放在阴凉干燥的地方，避免阳光直射。注意看有效期，过期的药就不能吃了。\n\n`;
    
    // 8. 结尾关怀语
    guide += `【最后提醒您】：\n`;
    guide += `• 一定要按照医生说的剂量和时间来吃药\n`;
    guide += `• 不要自己随便停药或换药\n`;
    guide += `• 如果同时吃好几种药，要问清楚能不能一起吃\n`;
    guide += `• 吃药后感觉不舒服要及时告诉家人或医生\n`;
    guide += `• 定期去医院复查，让医生看看药效怎么样\n\n`;
    
    guide += `祝您早日康复，身体健康！🙏`;
    
    return guide;
  };

  // 将图片转换为JPEG格式
  const convertToJpeg = (file) => {
    return new Promise((resolve) => {
      
      if (!file.type.startsWith('image/')) {
        resolve(file);
        return;
      }

      // 如果不是WebP格式，直接返回
      if (!file.type.includes('webp') && !file.name.toLowerCase().endsWith('.webp')) {
        resolve(file);
        return;
      }

      
      const reader = new FileReader();
      reader.onload = (e) => {
        const img = new Image();
        img.onload = () => {
          const canvas = document.createElement('canvas');
          canvas.width = img.width;
          canvas.height = img.height;
          const ctx = canvas.getContext('2d');
          ctx.drawImage(img, 0, 0);
          
          canvas.toBlob((blob) => {
            if (blob) {
              const jpegFile = new File([blob], file.name.replace(/\.webp$/i, '.jpg'), { type: 'image/jpeg' });
              resolve(jpegFile);
            } else {
              resolve(file);
            }
          }, 'image/jpeg', 0.9);
        };
        img.onerror = () => {
          resolve(file);
        };
        img.src = e.target.result;
      };
      reader.onerror = () => {
        resolve(file);
      };
      reader.readAsDataURL(file);
    });
  };

  // 触发批量选择文件
  const handleBatchSelectFiles = () => {
    batchFileInputRef.current?.click();
  };

  // 处理批量文件选择
  const handleBatchFileSelect = async (e) => {
    const files = Array.from(e.target.files || []);
    if (files.length === 0) return;

    // 将WebP图片转换为JPEG格式
    const convertedFiles = await Promise.all(files.map(async (file) => {
      if (!file.type.includes('webp')) return file;
      
      return new Promise((resolve) => {
        const reader = new FileReader();
        reader.onload = (evt) => {
          const img = new Image();
          img.onload = () => {
            const canvas = document.createElement('canvas');
            canvas.width = img.width;
            canvas.height = img.height;
            const ctx = canvas.getContext('2d');
            ctx.drawImage(img, 0, 0);
            canvas.toBlob((blob) => {
              if (blob) {
                const converted = new File([blob], file.name.replace('.webp', '.jpg'), { type: 'image/jpeg' });
                resolve(converted);
              } else {
                resolve(file);
              }
            }, 'image/jpeg', 0.95);
          };
          img.onerror = () => resolve(file);
          img.src = evt.target.result;
        };
        reader.onerror = () => resolve(file);
        reader.readAsDataURL(file);
      });
    }));

    // 创建预览URL
    const newItems = convertedFiles.map((file, index) => ({
      id: Date.now() + index,
      file: file,
      previewUrl: URL.createObjectURL(file),
      status: 'pending',
      result: null
    }));

    setBatchRecognizeItems(prev => [...prev, ...newItems]);
    e.target.value = '';
  };

  // 移除单个图片
  const removeImage = (imageId) => {
    setBatchRecognizeItems(prev => {
      const itemToRemove = prev.find(item => item.id === imageId);
      if (itemToRemove?.previewUrl) {
        URL.revokeObjectURL(itemToRemove.previewUrl); // 释放预览URL，避免内存泄漏
      }
      return prev.filter(item => item.id !== imageId);
    });
    
    // 如果该图片已被选中，从选中列表中移除
    setBatchSelectedForAdd(prev => {
      const newSet = new Set(prev);
      newSet.delete(imageId);
      return newSet;
    });
  };

  // 批量识别所有图片
  const handleBatchRecognize = async () => {
    if (batchRecognizeItems.length === 0) {
      showToast('请先选择要识别的图片', 'warning');
      return;
    }

    // 清空之前的选中状态
    setBatchSelectedForAdd(new Set());
    
    // 更新状态为识别中
    setBatchRecognizeItems(prev => prev.map(item => ({ ...item, status: 'recognizing' })));

    try {
      const files = batchRecognizeItems.map(item => item.file);
      const formData = new FormData();
      files.forEach(file => formData.append('files', file));

      const response = await fetch('/api/v1/drug/recognize/batch-upload', {
        method: 'POST',
        headers: { 'Authorization': `Bearer ${getToken()}` },
        body: formData
      });

      const data = await response.json();

      if (data.code === 200 && data.data) {
        const results = data.data.items || [];

        // 更新图片状态和结果
        setBatchRecognizeItems(prev => prev.map((item, index) => {
          const result = results[index] || {};
          return {
            ...item,
            status: result.status === 'matched' ? 'success' : 'failed',
            result: {
              drugId: result.matchedDrugId,
              drugName: result.matchedDrugName,
              rawText: result.rawText,
              matchScore: result.matchScore,
              message: result.message
            }
          };
        }));

        // 自动选中识别成功的项目
        const newSelected = new Set();
        const matchedDrugs = [];
        batchRecognizeItems.forEach((item, index) => {
          const result = results[index] || {};
          if (result.status === 'matched' && result.matchedDrugId) {
            // 使用药品ID而不是图片ID
            newSelected.add(result.matchedDrugId);
            matchedDrugs.push({
              id: result.matchedDrugId,
              name: result.matchedDrugName,
              spec: result.matchedDrugSpec || '',
              manufacturer: '',
              matchScore: result.matchScore ? Math.round(result.matchScore * 100) : 0
            });
          }
        });
        setBatchSelectedForAdd(newSelected);

        // 同步命中药品到识别结果列表，并跳转到识别结果页查看
        if (matchedDrugs.length > 0) {
          setRecognizedDrugs(matchedDrugs);
          setActiveTab('recognition');
        }

        showToast(`识别完成！成功: ${data.data.successCount}, 失败: ${data.data.failedCount}`,
          data.data.failedCount > 0 ? 'warning' : 'success');
      } else {
        showToast(data.message || '批量识别失败', 'error');
        setBatchRecognizeItems(prev => prev.map(item => ({ ...item, status: 'pending' })));
      }
    } catch (error) {
      console.error('批量识别失败:', error);
      showToast('批量识别失败，请检查网络连接', 'error');
      setBatchRecognizeItems(prev => prev.map(item => ({ ...item, status: 'pending' })));
    }
  };

  // 批量添加到药箱
  // eslint-disable-next-line no-unused-vars
  const handleBatchAddToMedicineBox = async () => {
    if (batchSelectedForAdd.size === 0) {
      showToast('请选择要添加到药箱的药品', 'warning');
      return;
    }

    setIsBatchAdding(true);

    try {
      const selectedItems = batchRecognizeItems.filter(item => batchSelectedForAdd.has(item.id) && item.result?.drugId);
      let successCount = 0;
      let failCount = 0;

      for (const item of selectedItems) {
        try {
          const { response } = await authFetch(`/api/v1/box`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              drugId: item.result.drugId,
              dosage: '1片',
              frequency: '每日一次',
              // 不再传 startDate / endDate：药箱只回答"家里有没有这盒药"。
              // 「从哪天吃到哪天」是**加入用药日历**那一刻才说的事（2026-09-23 少爷口径），
              // 拍照批量入库时给它塞个硬编码的区间，等于系统替老人编了一个他没说过的疗程。
              expiryDate: new Date(Date.now() + 365 * 24 * 60 * 60 * 1000).toISOString().split('T')[0],
              totalQuantity: 30,
              status: 'active'
            })
          });

          const data = await response.json();
          if (data.code === 200) {
            successCount++;
          } else {
            failCount++;
          }
        } catch (err) {
          console.error('添加到药箱失败:', err);
          failCount++;
        }
      }

      if (successCount > 0) {
        showToast(`成功添加 ${successCount} 个药品到药箱`, 'success');
        loadMedicineBoxList(user?.userId);
        // 清空批量识别列表
        batchRecognizeItems.forEach(item => URL.revokeObjectURL(item.previewUrl));
        setBatchRecognizeItems([]);
        setBatchSelectedForAdd(new Set());
      } else if (failCount > 0) {
        showToast(`添加失败 ${failCount} 个药品`, 'error');
      }
    } finally {
      setIsBatchAdding(false);
    }
  };

  const analyzeImage = async () => {
    
    if (!fileInputRef.current?.files[0]) {
      showToast('请先选择图片', 'warning');
      return;
    }

    const file = fileInputRef.current.files[0];
    const MAX_SIZE = 10 * 1024 * 1024; // 10MB
    const MIN_PX = 15;
    const MAX_PX = 4096;

    if (file.size === 0) {
      showToast('上传文件为空，请选择图片后再上传', 'error');
      return;
    }

    if (file.size > MAX_SIZE) {
      showToast('图片大小不能超过 10MB', 'error');
      return;
    }

    let imgUrl = null;
    try {
      imgUrl = URL.createObjectURL(file);
      const imgObj = new Image();
      const sizeOk = await new Promise((resolve) => {
        imgObj.onload = () => {
          if (imgObj.width < MIN_PX || imgObj.height < MIN_PX) {
            showToast('图片太小，无法识别（最小 15×15 像素）', 'error');
            resolve(false);
          } else if (imgObj.width > MAX_PX || imgObj.height > MAX_PX) {
            showToast('图片尺寸过大，请使用不超过 4096×4096 像素的图片', 'error');
            resolve(false);
          } else {
            resolve(true);
          }
        };
        imgObj.onerror = () => {
          showToast('无法读取图片，请换一张试试', 'error');
          resolve(false);
        };
        imgObj.src = imgUrl;
      });
      if (!sizeOk) return;
    } catch (e) {
      console.error('图片校验失败', e);
      showToast('图片校验失败，请换一张试试', 'error');
      setIsLoading(false);
      return;
    } finally {
      if (imgUrl) {
        URL.revokeObjectURL(imgUrl);
      }
    }

    setIsLoading(true);
    setOcrTaskId(null);

    try {
      // 将WebP图片转换为JPEG格式
      const convertedFile = await convertToJpeg(fileInputRef.current.files[0]);
      
      
      const formData = new FormData();
      formData.append('file', convertedFile);

      // 不设置Content-Type，让浏览器自动处理
      // 通过代理转发到后端
      const response = await fetch('/api/v1/drug/recognize/upload', {
        method: 'POST',
        headers: {
          'Authorization': `Bearer ${getToken()}`
          // 注意：不要设置Content-Type，浏览器会自动设置multipart/form-data及boundary
        },
        body: formData
      });
      
      // 调试：查看实际发送的请求头

      const data = await response.json();


      if (data.code === 200 && data.data?.taskId) {
        setOcrTaskId(data.data.taskId);
        pollOcrResult(data.data.taskId);
      } else {
        showToast(data.message || '上传失败', 'error');
        setIsLoading(false);
      }
    } catch (error) {
      console.error('=== 上传失败 ===', error);
      showToast('上传失败，请检查网络连接', 'error');
      setIsLoading(false);
    }
  };

  const pollOcrResult = async (taskId) => {
    setOcrPolling(true);
    let pollingCount = 0;
    const maxPollingCount = 30;

    const poll = async () => {
      try {
        const { data } = await authFetch(`/api/v1/drug/recognize/result/${taskId}`);


        if (data.code === 200 && data.data) {
          const result = data.data;
          
          if (result.status === 'matched' || result.status === 'unmatched' || result.status === 'failed') {
            setOcrPolling(false);
            
            if (result.status === 'matched' && result.matchedDrugName) {
              const drug = {
                id: Date.now(),
                name: result.matchedDrugName,
                spec: result.matchedDrugSpec || '',
                manufacturer: '',
                matchScore: result.matchScore ? Math.round(result.matchScore * 100) : 0
              };
              setRecognizedDrugs([drug]);
              
              // 显示完成状态
              setShowComplete(true);
              
              // 延迟跳转，让用户看到完成动画
              setTimeout(() => {
                // 调用统一的药品信息获取函数
                fetchDrugDetail(result.matchedDrugName, drug, {
                  showLoading: false,
                  onComplete: () => {
                    // 只有在成功跳转到说明页面后，才清除加载状态
                    setIsLoading(false);
                    setShowComplete(false);
                  }
                });
              }, 1500);
            } else if (result.status === 'unmatched') {
              setIsLoading(false);
              showToast('未能识别出匹配的药品，请尝试手动输入', 'warning');
            } else if (result.status === 'failed') {
              setIsLoading(false);
              const detail = result.rawText && result.rawText.trim() ? result.rawText : '识别失败，请重试';
              showToast(detail, 'error');
            }
          } else if (pollingCount < maxPollingCount) {
            pollingCount++;
            setTimeout(poll, 1000);
          } else {
            setOcrPolling(false);
            setIsLoading(false);
            showToast('识别超时，请重试', 'error');
          }
        } else {
          setOcrPolling(false);
          setIsLoading(false);
          showToast(data.message || '查询失败', 'error');
        }
      } catch (error) {
        console.error('查询失败:', error);
        setOcrPolling(false);
        setIsLoading(false);
        showToast('查询失败，请检查网络连接', 'error');
      }
    };

    poll();
  };

  const addToMedicineBox = async (drug) => {
    if (!user || !user.userId) {
      showToast('请先登录', 'warning');
      return;
    }

    try {
      // 先查询药品基础库，获取药品ID和详细信息
      const { data: searchData } = await authFetch(`/api/v1/drug/list?keyword=${encodeURIComponent(drug.name)}`);
      
      let drugId = null;
      let drugDetail = null;
      if (searchData.code === 200 && searchData.data && searchData.data.length > 0) {
        drugId = searchData.data[0].id;
        drugDetail = searchData.data[0];
      }

      // 准备药品信息，用于预填充弹窗
      // 优先使用数据库中的信息，如果数据库没有则使用AI搜索或手动输入的信息
      //
      // frequency / dosage / usage 这三个字段**确认弹窗里已经不显示了**（2026-09-24 少爷口径：
      // 「怎么吃」归「加入用药日历」），这里照旧带过去，是为了将来在日历页显示
      // 「药品库建议用法」时还有一份现成来源；确认弹窗自己不会再拿它们落库。
      const drugInfo = {
        drugId: drugId,  // 如果为null，后端需要处理
        name: drug.name || drugDetail?.drugName,
        genericName: drugDetail?.drugName || drug.genericName || drug.name,
        specification: drugDetail?.specification || drug.spec || '',
        frequency: drug.frequency || drugDetail?.frequency || '',
        dosage: drug.dosage || drugDetail?.dosage || '',
        usage: drug.usage || drugDetail?.usage || '',
        totalQuantity: drug.totalQuantity || 30,
        manufacturer: drug.manufacturer || drugDetail?.manufacturer || ''
      };

      // 弹出确认弹窗
      setPendingDrugInfo(drugInfo);
      setShowConfirmDrugModal(true);
    } catch (error) {
      console.error('查询药品信息失败:', error);
      showToast('添加失败，请稍后重试', 'error');
    }
  };

  // 确认添加药品到药箱
  const confirmAddToMedicineBox = async (drugData) => {
    // 关闭确认弹窗
    setShowConfirmDrugModal(false);
    
    // 显示正在添加的反馈
    showToast('正在添加药品...', 'info');
    
    try {
      const { response: addResponse, data: addData } = await authFetch(`/api/v1/box`, {
        method: 'POST',
        body: JSON.stringify(drugData)
      });

      if (addResponse.ok && addData.code === 200) {
        // 添加成功后重新加载药箱列表
        await loadMedicineBoxList(user.userId);
        showToast('药品已加入药箱！正在检测冲突...', 'success');

        // 等待状态更新后获取最新药箱列表
        // 使用 setTimeout 确保状态已更新
        await new Promise(resolve => setTimeout(resolve, 100));
        
        // 新药入箱后自动触发冲突检测（传入当前药箱列表）
        const conflictResult = await checkConflictsForNewDrug(drugData.name, drugList, drugData.drugId);
        
        if (conflictResult) {
          if (conflictResult.noConflict) {
            // 没有冲突，根据原因显示不同提示
            if (conflictResult.reason === 'empty' || conflictResult.reason === 'firstDrug') {
              showToast('药品已加入药箱！药箱中暂无其他药品', 'success');
            } else {
              showToast('药品已加入药箱！未检测到冲突', 'success');
            }
          } else {
            // 检测到冲突：屏幕弹窗和出声两条都不能少——老人不认字，
            // 只把窗摆上去他也不知道该看哪一行
            showToast('检测到冲突！', 'warning');
            presentConflictAlert(conflictResult);
          }
        }
        
        // 标记冲突检测页面需要重新检测
        setConflictNeedsRecheck(true);
        setConflictReport(null); // 清除之前的检测结果
      } else {
        showToast(addData.message || '添加失败，请重试', 'error');
      }
    } catch (error) {
      showToast('添加失败，请稍后重试', 'error');
      console.error('添加药品失败:', error);
    }
  };

  // 批量添加所有确认的药品并检测冲突
  // eslint-disable-next-line no-unused-vars
  const handleBatchAddAllDrugs = async () => {
    
    if (batchConfirmedDrugs.length === 0) {
      showToast('没有需要添加的药品', 'warning');
      return;
    }
    
    setIsBatchAddingAll(true);
    
    try {
      let successCount = 0;
      let failCount = 0;
      const addedDrugNames = []; // 记录成功添加的药品名称
      let lastAddedDrugName = null; // 记录最后添加成功的药品名称（用于冲突检测）
      let lastAddedDrugId = null;   // 同一个药的药品库主键（判「这条冲突说的是不是它」用它，别用名字）
      
      // 逐个添加药品，每次添加后刷新药箱列表
      for (let i = 0; i < batchConfirmedDrugs.length; i++) {
        const drug = batchConfirmedDrugs[i];
        
        try {
          const { response } = await authFetch(`/api/v1/box`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              drugId: drug.drugId,
              // 不带 dosage / frequency：拍照这条链路只回答"家里多了这么一盒药"，
              // 「怎么吃」由老人在药箱里点「加入用药日历」时填（2026-09-24 少爷口径）。
              // 传 undefined 会被 JSON 丢掉，落库就是"还没安排吃法"。
              expiryDate: drug.expiryDate,
              totalQuantity: drug.totalQuantity,
              status: drug.status
            })
          });
          
          const data = await response.json();
          
          if (data.code === 200) {
            successCount++;
            addedDrugNames.push(drug.name);
            
            // 立即刷新药箱列表，确保数据同步
            await loadMedicineBoxList(user?.userId);
            
            // 记录最后添加成功的药品（用于后续冲突检测）。id 和名字都记：
            // 名字是给老人看的，判「这条冲突说的是不是它」要用 id（见 checkConflictsForNewDrug）
            lastAddedDrugName = drug.name;
            lastAddedDrugId = drug.drugId;
          } else {
            failCount++;
            console.error(`❌ 第 ${i + 1} 个药品添加失败:`, data.message);
            showToast(`第 ${i + 1} 个药品添加失败: ${data.message}`, 'error');
          }
        } catch (err) {
          console.error(`❌ 第 ${i + 1} 个药品添加异常:`, err);
          failCount++;
          showToast(`第 ${i + 1} 个药品添加失败: ${err.message}`, 'error');
        }
      }
      
      
      if (successCount > 0) {
        showToast(`成功添加 ${successCount} 个药品到药箱`, 'success');
        
        // 只清空已确认的药品列表和索引，保留识别结果
        setBatchConfirmedDrugs([]);
        setBatchDrugIndex(0);
        // 注意：不清空 recognizedDrugs 和 batchSelectedForAdd，让用户可以继续使用
        
        // 对最后添加的药品进行冲突检测
        if (lastAddedDrugName && addedDrugNames.length > 0) {
          showToast('正在进行冲突检测...', 'info');
          
          // 重要：重新获取最新的药箱列表，确保包含刚添加的所有药品
          let latestDrugList = drugList;
          try {
            const { response, data } = await authFetch(`/api/v1/box/list`);
            if (response.ok && data.code === 200) {
              latestDrugList = data.data.map(item => ({
                boxItemId: item.boxItemId,
                drugId: item.drugId,
                name: item.drugName,
                genericName: item.genericName,
                tradeName: item.tradeName,
                commonName: item.commonName,
                spec: item.specification,
                dosage: item.dosage,
                frequency: item.frequency,
                startDate: item.startDate,
                endDate: item.endDate,
                expiryDate: item.expiryDate,
                totalQuantity: item.totalQuantity,
                remaining: item.remainingQuantity || item.totalQuantity,
                note: item.note,
                status: item.status,
                createdAt: item.createdAt
              }));
            }
          } catch (err) {
            console.error('获取最新药箱列表失败:', err);
          }
          
          
          // 使用最新的药箱列表进行冲突检测
          const conflictResult = await checkConflictsForNewDrug(lastAddedDrugName, latestDrugList, lastAddedDrugId);
          
          if (conflictResult && !conflictResult.noConflict) {
            showToast(`检测到 ${conflictResult.conflicts?.length || 0} 条冲突警告`, 'warning');
            presentConflictAlert(conflictResult);
          }
        }
        
        setConflictNeedsRecheck(true);
        setConflictReport(null);
      } else if (failCount > 0) {
        showToast(`添加失败 ${failCount} 个药品`, 'error');
      }
    } catch (error) {
      showToast('批量添加失败，请稍后重试', 'error');
      console.error('批量添加药品失败:', error);
    } finally {
      setIsBatchAddingAll(false);
    }
  };

  // 批量添加指定药品列表（不依赖状态）
  const handleBatchAddAllDrugsWithList = async (drugList) => {
    
    if (!drugList || drugList.length === 0) {
      showToast('没有需要添加的药品', 'warning');
      return;
    }
    
    setIsBatchAddingAll(true);
    
    try {
      let successCount = 0;
      let failCount = 0;
      const addedDrugNames = []; // 记录成功添加的药品名称
      let lastAddedDrugName = null; // 记录最后添加成功的药品名称（用于冲突检测）
      let lastAddedDrugId = null;   // 同一个药的药品库主键（判「这条冲突说的是不是它」用它，别用名字）
      
      // 逐个添加药品，每次添加后刷新药箱列表
      for (let i = 0; i < drugList.length; i++) {
        const drug = drugList[i];
        
        try {
          const { response } = await authFetch(`/api/v1/box`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              drugId: drug.drugId,
              // 不带 dosage / frequency：拍照这条链路只回答"家里多了这么一盒药"，
              // 「怎么吃」由老人在药箱里点「加入用药日历」时填（2026-09-24 少爷口径）。
              // 传 undefined 会被 JSON 丢掉，落库就是"还没安排吃法"。
              expiryDate: drug.expiryDate,
              totalQuantity: drug.totalQuantity,
              status: drug.status
            })
          });
          
          const data = await response.json();
          
          if (data.code === 200) {
            successCount++;
            addedDrugNames.push(drug.name);
            
            // 立即刷新药箱列表，确保数据同步
            await loadMedicineBoxList(user?.userId);
            
            // 记录最后添加成功的药品（用于后续冲突检测）。id 和名字都记：
            // 名字是给老人看的，判「这条冲突说的是不是它」要用 id（见 checkConflictsForNewDrug）
            lastAddedDrugName = drug.name;
            lastAddedDrugId = drug.drugId;
          } else {
            failCount++;
            console.error(`❌ 第 ${i + 1} 个药品添加失败:`, data.message);
            showToast(`第 ${i + 1} 个药品添加失败: ${data.message}`, 'error');
          }
        } catch (err) {
          console.error(`❌ 第 ${i + 1} 个药品添加异常:`, err);
          failCount++;
          showToast(`第 ${i + 1} 个药品添加失败: ${err.message}`, 'error');
        }
      }
      
      
      if (successCount > 0) {
        showToast(`成功添加 ${successCount} 个药品到药箱`, 'success');
        
        // 对最后添加的药品进行冲突检测
        if (lastAddedDrugName && addedDrugNames.length > 0) {
          showToast('正在进行冲突检测...', 'info');
          
          // 重要：重新获取最新的药箱列表，确保包含刚添加的所有药品
          const latestDrugList = await authFetch(`/api/v1/box/list`)
            .then(({ data }) => {
              if (data.code === 200) {
                return data.data.map(item => ({
                  boxItemId: item.boxItemId,
                  drugId: item.drugId,
                  name: item.drugName,
                  genericName: item.genericName,
                  tradeName: item.tradeName,
                  commonName: item.commonName,
                  spec: item.specification,
                  dosage: item.dosage,
                  frequency: item.frequency,
                  startDate: item.startDate,
                  endDate: item.endDate,
                  expiryDate: item.expiryDate,
                  totalQuantity: item.totalQuantity,
                  remaining: item.remainingQuantity || item.totalQuantity,
                  note: item.note,
                  status: item.status,
                  createdAt: item.createdAt
                }));
              }
              return [];
            })
            .catch(err => {
              console.error('获取最新药箱列表失败:', err);
              return drugList; // 如果失败，使用传入的 drugList
            });
          
          
          // 使用最新的药箱列表进行冲突检测
          const conflictResult = await checkConflictsForNewDrug(lastAddedDrugName, latestDrugList, lastAddedDrugId);
          
          if (conflictResult && !conflictResult.noConflict) {
            showToast(`检测到 ${conflictResult.conflicts?.length || 0} 条冲突警告`, 'warning');
            presentConflictAlert(conflictResult);
          }
        }
        
        setConflictNeedsRecheck(true);
        setConflictReport(null);
      } else if (failCount > 0) {
        showToast(`添加失败 ${failCount} 个药品`, 'error');
      }
    } catch (error) {
      showToast('批量添加失败，请稍后重试', 'error');
      console.error('批量添加药品失败:', error);
    } finally {
      setIsBatchAddingAll(false);
    }
  };

  const parseDosageToNumber = (dosageStr) => {
    if (!dosageStr) return 1;
    
    const match = dosageStr.match(/(\d+\.?\d*)/);
    if (match) {
      return parseInt(match[1], 10) || 1;
    }
    
    return 1;
  };

  const markAsTaken = async (id, event) => {
    if (event) {
      const rect = event.target.getBoundingClientRect();
      const x = rect.left + rect.width / 2;
      const y = rect.top + rect.height / 2;
      const newParticles = Array.from({ length: 12 }, (_, i) => ({
        id: Date.now() + i,
        x,
        y,
        color: i % 2 === 0 ? 'var(--mint-green)' : 'var(--tech-blue)',
        tx: (Math.random() - 0.5) * 200,
        ty: (Math.random() - 0.5) * 200 - 100
      }));
      setParticles(newParticles);
      setTimeout(() => setParticles([]), 1000);
      setTakenButtons(prev => ({ ...prev, [id]: true }));
    }

    // 取出目标 plan（提前，避免在 setState 闭包里取不到更新后的 calendarPlans）
    const targetPlan = calendarPlans.find(r => r.id === id);
    const targetPlanId = targetPlan?.planId;
    const targetDosage = targetPlan?.dosage;

    // 乐观更新本地 state
    setReminders(reminders.map(r =>
      r.id === id ? { ...r, taken: true, missed: false } : r
    ));
    setCalendarPlans(calendarPlans.map(r => {
      if (r.id === id) {
        saveLocalMedicationStatus(id, 'taken');
        if (r.planId) {
          saveLocalMedicationStatus(r.planId, 'taken');
        }
        return { ...r, taken: true, missed: false };
      }
      return r;
    }));

    setShowCelebration(true);
    setTimeout(() => setShowCelebration(false), 2500);

    // 等后端真正接受这次操作，再用后端数据做一次校验，避免本地乐观更新和后端脱节
    if (targetPlanId && user?.userId) {
      try {
        await executeMedicationActionWithAPI(targetPlanId, 'confirm', targetDosage);
      } catch (err) {
        // executeMedicationActionWithAPI 内部已经 toast 报错；继续 reload 让 UI 与后端对齐
        console.error('确认服药 API 调用异常:', err);
      }
    }

    // API 已落定，删掉 localStorage 里这条临时记录，让后端成为唯一真相源
    // 不论成功失败都清：成功时没必要再缓存，失败时也要避免下次刷新把旧乐观值覆盖回来
    if (targetPlanId) {
      saveLocalMedicationStatus(targetPlanId, null);
    }

    // 不论成功失败都拉后端做最终校验：今日 + 一周 + 药箱都刷
    // 成功时：本地就是 taken、后端也是 completed，状态对齐
    // 失败时：后端仍是 pending，reload 后 UI 自动回退到"待吃"，消除本地和后端的不一致
    await Promise.all([
      loadCalendarPlans(),
      typeof loadWeeklyMedication === 'function' ? loadWeeklyMedication() : Promise.resolve(),
      user?.userId ? loadMedicineBoxList(user.userId) : Promise.resolve()
    ]);

    // 服药后刷新缺药预警
    if (user?.userId) {
      loadShortageWarnings(user.userId);
    }
  };

  // 调用后端统一幂等用药操作接口
  const executeMedicationActionWithAPI = async (planId, action, dosage = '') => {
    try {
      const { response, data: result } = await authFetch(`/api/v1/plan/${planId}/action`, {
        method: 'PUT',
        body: JSON.stringify({ action })
      });

      if (!response.ok || result.code !== 200) {
        const errorMsg = result.message || '操作失败';
        // 显示失败 Toast 提示
        showToast(errorMsg, 'error');
        return { success: false, error: errorMsg };
      }

      return { success: true, data: result.data };
    } catch (err) {
      const errorMsg = '网络错误，请检查连接';
      showToast(errorMsg, 'error');
      return { success: false, error: errorMsg };
    }
  };

  // 周视图：把 weeklyMedicationData 中某条 item 的状态按 action 乐观更新
  const patchWeeklyItemStatus = (date, planId, nextStatus) => {
    setWeeklyMedicationData(prev => {
      if (!prev || !prev.dailyRecords) return prev;
      return {
        ...prev,
        dailyRecords: prev.dailyRecords.map(day => {
          if (day.date !== date) return day;
          return {
            ...day,
            items: day.items.map(item =>
              item.planId === planId ? { ...item, status: nextStatus } : item
            )
          };
        })
      };
    });
  };

  // 周视图：「我吃了」（confirm 动作）。
  // 只有「今天」那一格会渲染这个按钮 —— 过去日期一律不给记（少爷 2026-09-25），"补打"这条路已移除。
  const handleWeekItemConfirm = async (date, item) => {
    if (!item || !item.planId) {
      showToast('该计划无法记录', 'warning');
      return;
    }
    if (!user || !user.userId) {
      showToast('请先登录', 'warning');
      return;
    }
    // 乐观更新：confirm 之后一定是 taken
    patchWeeklyItemStatus(date, item.planId, 'taken');
    const result = await executeMedicationActionWithAPI(item.planId, 'confirm');
    if (result.success) {
      // 刷新药箱列表和缺药预警
      loadMedicineBoxList(user.userId);
      loadShortageWarnings(user.userId);
    } else {
      // 回滚：重新拉一次
      loadWeeklyMedication();
    }
  };

  // 周视图：撤销（undo 动作）
  // 撤销后的状态后端说了算（pending 或 missed），不在前端猜
  const handleWeekItemUndo = async (date, item) => {
    if (!item || !item.planId) {
      showToast('该计划无法撤销', 'warning');
      return;
    }
    if (!user || !user.userId) {
      showToast('请先登录', 'warning');
      return;
    }
    const result = await executeMedicationActionWithAPI(item.planId, 'undo');
    if (result.success) {
      // 重拉当周数据，让后端的真实状态覆盖本地
      loadWeeklyMedication();
      // 刷新药箱列表和缺药预警
      loadMedicineBoxList(user.userId);
      loadShortageWarnings(user.userId);
      // 如果撤销的是今天那一格，顺便刷新今日视图数据
      const todayKey = toDateKey(new Date());
      if (date === todayKey) {
        loadCalendarPlans();
      }
    }
  };

  // 周视图：切换某天就地展开
  const handleWeekDayToggle = (date) => {
    setSelectedWeekDay(prev => (prev === date ? null : date));
  };

  // 更新药箱剩余数量（仅用于乐观更新 UI，实际由后端处理）
  // eslint-disable-next-line no-unused-vars
  const updateMedicineBoxQuantity = async (boxItemId, currentRemaining, dosage, isRestore = false) => {
    if (!boxItemId || !user || !user.userId) {
      console.warn('缺少必要参数，无法更新药箱库存');
      return false;
    }

    // 数量没记清的药（总量为空）不做扣减：后端那条 SQL 本来就只更新 remaining IS NOT NULL 的行，
    // 这里再减一次就成了「屏幕显示 0、库里其实没扣」，两边对不上
    if (currentRemaining == null) {
      return false;
    }

    const amount = parseDosageToNumber(dosage);
    const newRemaining = isRestore 
      ? currentRemaining + amount  // 恢复时增加数量
      : Math.max(0, currentRemaining - amount);  // 正常时减少数量

    // 仅更新前端 UI 状态，不再单独调用后端（后端统一处理）
    setDrugList(prevList => prevList.map(drug => 
      drug.boxItemId === boxItemId 
        ? { ...drug, remaining: newRemaining } 
        : drug
    ));
    
    return true;
  };

  const undoMarkAsTaken = (id) => {
    setPendingUndoId(id);
    setShowUndoConfirmModal(true);
  };

  const confirmUndo = async () => {
    const id = pendingUndoId;
    if (!id) return;

    setShowUndoConfirmModal(false);
    setPendingUndoId(null);

    // 取出目标 plan（提前，避免在 setState 闭包里取不到更新后的 calendarPlans）
    const targetPlan = calendarPlans.find(r => r.id === id);
    const targetPlanId = targetPlan?.planId;
    const targetDosage = targetPlan?.dosage;

    // 乐观更新本地 state
    setReminders(reminders.map(r =>
      r.id === id ? { ...r, taken: false } : r
    ));
    setCalendarPlans(calendarPlans.map(r => {
      if (r.id === id) {
        return { ...r, taken: false };
      }
      return r;
    }));

    setTakenButtons(prev => {
      const newState = { ...prev };
      delete newState[id];
      return newState;
    });

    // 等后端真正接受这次撤销操作
    if (targetPlanId && user?.userId) {
      try {
        await executeMedicationActionWithAPI(targetPlanId, 'undo', targetDosage);
      } catch (err) {
        console.error('撤销服药 API 调用异常:', err);
      }
    }

    // 清掉 localStorage + reload 两个视图 + 药箱，让后端做最终校验
    if (targetPlanId) {
      saveLocalMedicationStatus(targetPlanId, null);
    }
    await Promise.all([
      loadCalendarPlans(),
      typeof loadWeeklyMedication === 'function' ? loadWeeklyMedication() : Promise.resolve(),
      user?.userId ? loadMedicineBoxList(user.userId) : Promise.resolve()
    ]);

    // 撤销服药后刷新缺药预警
    if (user?.userId) {
      loadShortageWarnings(user.userId);
    }
  };

  const takenCount = calendarPlans.filter(r => r.taken).length;
  const totalCount = calendarPlans.length;
  const isFullProgress = takenCount === totalCount && totalCount > 0;

  const renderHeader = () => (
    <header className="header">
      <div className="header-content">
        <div className="header-left">
          <span className="header-logo">💊</span>
          <div className="header-brand">
            <h1 className="header-title">安芯守护</h1>
            <p className="header-subtitle">您身边贴心的用药安全小助手</p>
          </div>
        </div>
        <div className="header-right">
          <div className="user-actions">
            <button className="header-btn profile-btn" onClick={() => setShowProfileEdit(true)}>
              <span className="btn-icon">👤</span>
              <span className="btn-label">个人档案</span>
            </button>
            <button className="header-btn contact-btn" onClick={() => setShowAddContact(true)}>
              <span className="btn-icon">📞</span>
              <span className="btn-label">紧急联系人</span>
            </button>
            {user?.role !== 'family' && (
              <button className="header-btn guardian-btn" onClick={() => setShowMyGuardians(true)}>
                <span className="btn-icon">👨‍👩‍👧</span>
                <span className="btn-label">我的家属</span>
              </button>
            )}
          </div>
          <span className="virtual-pharmacist">👨‍⚕️</span>
          <div className="user-greeting">
            <p className="user-name">您好，{user?.realName || user?.username || '用户'}！</p>
            <button className="logout-btn" onClick={handleLogout}>退出登录</button>
          </div>
        </div>
        <button className="notification-bell-btn" onClick={() => setShowNotificationPanel(true)}>
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2">
            <path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9" />
            <path d="M13.73 21a2 2 0 0 1-3.46 0" />
          </svg>
          {notificationUnreadCount > 0 && (
            <span className="notification-bell-badge">
              {notificationUnreadCount > 99 ? '99+' : notificationUnreadCount}
            </span>
          )}
        </button>
      </div>
      {user?.role !== 'family' && (
        <div className="header-sos-wrapper">
          <button className="header-sos-btn" onClick={() => setActiveTab('emergency')}>
            🚨 SOS 紧急求助
          </button>
        </div>
      )}
    </header>
  );

  const renderHomeTab = () => (
    <div>
      {/* 缺药预警横幅 */}
      {shortageWarnings.length > 0 && (
        <div className="shortage-warning-banner" onClick={() => setShowShortageDetail(true)}>
          <div className="shortage-warning-header">
            <span className="shortage-warning-icon">
              {shortageWarnings.some(w => w.warningLevel === 'critical') ? '🚨' : '⚠️'}
            </span>
            <div className="shortage-warning-text">
              <span className="shortage-warning-title">
                {/* 「已用尽」是假话：剩余天数是向下取整的，剩 2 片一天吃 3 片也算 0 天，
                    药还在柜子里躺着。说成「今天不够吃了」才是它真正的意思 */}
                {shortageWarnings.some(w => w.warningLevel === 'critical')
                  ? `${shortageWarnings.filter(w => w.warningLevel === 'critical').length}种药今天不够吃了`
                  : shortageWarnings.length === 1
                    ? `${shortageWarnings[0].drugName}快吃完了`
                    : `${shortageWarnings.length}种药快吃完了`}
              </span>
              <span className="shortage-warning-subtitle">
                {shortageWarnings.some(w => w.warningLevel === 'critical')
                  ? '请尽快补充药品'
                  : `最近${shortageWarnings[0].remainingDays}天将用完，建议提前购买`}
              </span>
            </div>
          </div>
          <div className="shortage-warning-actions">
            <button
              className="shortage-action-btn shortage-action-pharmacy"
              onClick={(e) => {
                e.stopPropagation();
                setActiveTab('drugs');
              }}
            >
              🏪 去购药
            </button>
            <button
              className="shortage-action-btn shortage-action-hospital"
              onClick={(e) => {
                e.stopPropagation();
                setActiveTab('emergency');
              }}
            >
              🏥 在线问诊
            </button>
          </div>
        </div>
      )}

      {/* 今日一课 - 慢病科普卡片 */}
      <DailyLessonCard
        lesson={dailyLesson}
        loading={dailyLessonLoading}
        onRefresh={handleDailyLessonRefresh}
        onGoProfile={() => setShowProfileEdit(true)}
              />

      {/* 用药问问 - RAG 知识库问答（externalQuestion 用于接收语音提问转过来的问题） */}
      <RagAskCard
        externalQuestion={ragInjectedQuestion}
        onExternalQuestionHandled={() => setRagInjectedQuestion(null)}
      />

      <div className="dashboard-grid">
        <div className="dashboard-card" onClick={() => setActiveTab('upload')}>
          <div className="upload-card-icon">
            <span>📷</span>
          </div>
          <h3 className="dashboard-card-title">查药品</h3>
          <div className="dashboard-card-desc">
            <p>上传药盒照片，AI帮您识别</p>
            <button className="btn btn-primary btn-large" style={{ marginTop: '20px', width: '100%' }}>
              📷 上传药盒照片
            </button>
          </div>
        </div>

        <div className="dashboard-card" onClick={() => setActiveTab('calendar')}>
          <h3 className="dashboard-card-title">今日用药</h3>
          <div className="dashboard-card-desc">
            {totalCount > 0 ? (
              <div className="progress-ring-wrapper">
                <div className="progress-ring-container">
                  <svg className="progress-ring" viewBox="0 0 180 180">
                    <defs>
                      <linearGradient id="progressGradient" x1="0%" y1="0%" x2="100%" y2="100%">
                        <stop offset="0%" stopColor="#4A90E2" />
                        <stop offset="100%" stopColor="#98D4BB" />
                      </linearGradient>
                    </defs>
                    <circle className="progress-ring-circle-bg" cx="90" cy="90" r="80" />
                    {takenCount > 0 && (
                      <circle
                        className={`progress-ring-circle${isFullProgress ? ' full' : ''}`}
                        cx="90" cy="90" r="80"
                        strokeDasharray="502.65"
                        strokeDashoffset={502.65 - (takenCount / totalCount) * 502.65}
                      />
                    )}
                  </svg>
                  <div className="progress-ring-text">
                    <div className="progress-ring-value">{takenCount}/{totalCount}</div>
                    <div className="progress-ring-label">已完成</div>
                  </div>
                </div>
                <div className="progress-ring-encourage">
                  {isFullProgress ? '太棒了，今日用药已全部完成！' :
                   takenCount === 0 ? '新的一天，记得按时用药哦～' :
                   '继续加油，坚持就是胜利！'}
                </div>
              </div>
            ) : (
              <div className="empty-plan-hint">
                <div className="empty-plan-icon">💊</div>
                <div className="empty-plan-text">暂无用药计划</div>
                <div className="empty-plan-subtext">请先添加药品到药箱</div>
              </div>
            )}
          </div>
        </div>

        <div className="dashboard-card" onClick={() => setActiveTab('drugs')}>
          <h3 className="dashboard-card-title">我的药箱</h3>
          <div className="dashboard-card-desc">
            <div className="medicine-box-stats">
              <div className="medicine-box-count">{drugList.length}</div>
              <div className="medicine-box-unit">种药品</div>
            </div>
            {(() => {
              const { expiredDrugs, expiringDrugs } = expiringDrugsResult;
              const expiredCount = expiredDrugs.length;
              const expiringCount = expiringDrugs.length;
              const totalExpiring = expiredCount + expiringCount;
              
              if (totalExpiring > 0) {
                // 生成提示文本
                let alertText = '⚠️ ';
                if (expiringCount > 0 && expiredCount > 0) {
                  alertText += `${expiringCount}盒药品即将过期，${expiredCount}盒药品已过期，点击处理`;
                } else if (expiringCount > 0) {
                  alertText += `${expiringCount}盒药品即将过期，点击处理`;
                } else {
                  alertText += `${expiredCount}盒药品已过期，点击处理`;
                }
                
                const isAllExpired = totalExpiring === expiredCount;
                return (
                  <button
                    className="btn"
                    style={{
                      marginTop: '20px',
                      width: '100%',
                      padding: '14px 16px',
                      fontSize: '15px',
                      fontWeight: 'bold',
                      background: isAllExpired
                        ? 'linear-gradient(135deg, #e74c3c 0%, #c0392b 100%)'
                        : 'linear-gradient(135deg, #f39c12 0%, #e67e22 100%)',
                      color: 'white',
                      border: 'none',
                      borderRadius: '10px',
                      boxShadow: isAllExpired
                        ? '0 4px 15px rgba(231, 76, 60, 0.4)'
                        : '0 4px 15px rgba(243, 156, 18, 0.4)',
                      animation: 'pulse 2s infinite'
                    }}
                    onClick={(e) => {
                      e.stopPropagation();
                      // 直接跳转到药箱管理模块
                      setActiveTab('drugs');
                    }}
                  >
                    {alertText}
                  </button>
                );
              }
              return null;
            })()}
          </div>
        </div>
      </div>

      {(() => {
        const { expiredDrugs, expiringDrugs } = expiringDrugsResult;
        const expiredCount = expiredDrugs.length;
        const expiringCount = expiringDrugs.length;
        const totalExpiring = expiredCount + expiringCount;
        
        if (totalExpiring > 0) {
          // 生成提示文本
          let alertText = ' 您有';
          if (expiringCount > 0 && expiredCount > 0) {
            alertText += `${expiringCount}盒药品即将过期，${expiredCount}盒药品已过期，点击查看详情`;
          } else if (expiringCount > 0) {
            alertText += `${expiringCount}盒药品即将过期，点击查看详情`;
          } else {
            alertText += `${expiredCount}盒药品已过期，点击查看详情`;
          }
          
          const isAllExpired = totalExpiring === expiredCount;
          return (
            <div
              onClick={handleOpenExpiringDrugsModal}
              style={{
                cursor: 'pointer',
                background: isAllExpired
                  ? 'linear-gradient(135deg, #e74c3c 0%, #c0392b 100%)'
                  : 'linear-gradient(135deg, #f39c12 0%, #e67e22 100%)',
                color: 'white',
                padding: '16px 20px',
                borderRadius: '12px',
                marginTop: '20px',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                gap: '10px',
                boxShadow: isAllExpired
                  ? '0 4px 20px rgba(231, 76, 60, 0.5)'
                  : '0 4px 20px rgba(243, 156, 18, 0.5)',
                animation: 'pulse 2s infinite',
                fontWeight: 'bold',
                fontSize: '15px'
              }}
            >
              <span style={{ fontSize: '20px' }}>{alertText.includes('即将过期') && alertText.includes('已过期') ? '🔔' : alertText.includes('已过期') ? '⚠️' : '🔔'}</span>
              <span>
                {alertText.replace('🔔 您有', '')}
              </span>
            </div>
          );
        }
        return null;
      })()}
    </div>
  );

  const renderUploadTab = () => (
    <div className="card">
      <RecognitionHistoryModal
        ref={recognitionHistoryModalRef}
        authFetch={authFetch}
        onJumpToRecognition={(drug) => {
          setRecognizedDrugs([drug]);
          setBatchSelectedForAdd(new Set([drug.id]));
          setActiveTab('recognition');
        }}
      />
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <h2 className="card-title">
          <span className="card-title-icon">📷</span>
          上传药品照片
        </h2>
        <button
          onClick={() => recognitionHistoryModalRef.current?.loadHistory()}
          style={{
            padding: '6px 14px', borderRadius: '8px', border: '1.5px solid #6366f1',
            background: '#eef2ff', color: '#4f46e5', fontSize: '13px', cursor: 'pointer',
            display: 'flex', alignItems: 'center', gap: '4px'
          }}
        >
          📋 识药历史
        </button>
      </div>

      {/* 批量识别区域 */}
      {batchRecognizeItems.length > 0 ? (
        <div className="batch-recognize-section">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '16px' }}>
            <h3 style={{ fontSize: '20px', color: '#4A90E2', margin: 0 }}>
              📸 批量识别结果 ({batchRecognizeItems.filter(i => i.status === 'success').length} 成功)
            </h3>
            <div style={{ display: 'flex', gap: '8px' }}>
              {/* 只有识别成功后才显示查看按钮 */}
              {batchRecognizeItems.some(item => item.status === 'success') && (
                <button
                  onClick={() => setActiveTab('recognition')}
                  style={{
                    padding: '12px 24px',
                    fontSize: '16px',
                    border: '3px solid #FF6B35',
                    borderRadius: '12px',
                    background: '#FFF5F0',
                    color: '#FF6B35',
                    cursor: 'pointer',
                    fontWeight: 'bold',
                    boxShadow: '0 2px 8px rgba(255, 107, 53, 0.2)',
                    transition: 'all 0.3s ease'
                  }}
                  onMouseEnter={(e) => {
                    e.target.style.background = '#FF6B35';
                    e.target.style.color = 'white';
                    e.target.style.transform = 'scale(1.05)';
                  }}
                  onMouseLeave={(e) => {
                    e.target.style.background = '#FFF5F0';
                    e.target.style.color = '#FF6B35';
                    e.target.style.transform = 'scale(1)';
                  }}
                >
                  ️ 查看识别结果
                </button>
              )}
              <button
                onClick={() => {
                  // 释放所有预览URL，避免内存泄漏
                  batchRecognizeItems.forEach(item => URL.revokeObjectURL(item.previewUrl));
                  setBatchRecognizeItems([]);
                  setBatchSelectedForAdd(new Set());
                }}
                style={{
                  padding: '8px 16px',
                  fontSize: '14px',
                  border: '2px solid #E0E0E0',
                  borderRadius: '8px',
                  background: 'white',
                  color: '#6B6B6B',
                  cursor: 'pointer'
                }}
              >
                清空
              </button>
            </div>
          </div>

          <div className="batch-preview-grid">
            {batchRecognizeItems.map((item) => (
              <div
                key={item.id}
                className={`batch-preview-item ${item.status === 'success' ? 'success' : item.status === 'failed' ? 'failed' : 'pending'}`}
              >
                <img src={item.previewUrl} alt="预览" className="batch-preview-image" />
                {/* 状态标签 - 左上角 */}
                {item.status === 'recognizing' && (
                  <div className="batch-preview-status-label recognizing">
                    识别中
                  </div>
                )}
                {/* 删除按钮 - 右上角 */}
                <button
                  className="batch-preview-delete-btn"
                  onClick={(e) => {
                    e.stopPropagation();
                    removeImage(item.id);
                  }}
                  title={batchRecognizeItems.some(img => img.status === 'recognizing') ? '识别中，无法删除' : '移除图片'}
                  disabled={batchRecognizeItems.some(img => img.status === 'recognizing')}
                  style={{
                    opacity: batchRecognizeItems.some(img => img.status === 'recognizing') ? 0.5 : 1,
                    cursor: batchRecognizeItems.some(img => img.status === 'recognizing') ? 'not-allowed' : 'pointer'
                  }}
                >
                  ✕
                </button>
              </div>
            ))}
          </div>

          {/* 开始识别按钮 */}
          <div style={{ marginTop: '24px', textAlign: 'center' }}>
            <button
              className="btn btn-primary btn-large"
              onClick={handleBatchRecognize}
              disabled={batchRecognizeItems.some(item => item.status === 'recognizing')}
              style={{ minWidth: '200px' }}
            >
              {batchRecognizeItems.some(item => item.status === 'recognizing') ? '⏳ 识别中...' : ' 开始识别'}
            </button>
          </div>

        </div>
      ) : (
        <>
          <div
            className={`upload-area ${isDragging ? 'dragging' : ''} ${imagePreview ? 'has-image' : ''}`}
            data-spot="upload"
            onClick={(e) => {
              if (!imagePreview) {
                fileInputRef.current?.click();
              }
            }}
            onDragOver={handleDragOver}
            onDragLeave={handleDragLeave}
            onDrop={handleDrop}
            onDragEnter={handleDragEnter}
          >
            <input
              ref={fileInputRef}
              id="file-input"
              type="file"
              accept="image/*"
              style={{ display: 'none' }}
              onChange={handleFileUpload}
            />
            
            {/* 加载动画覆盖层 */}
            {(isLoading || showComplete) && (
              <div className={`loading-overlay ${showComplete ? 'loading-complete' : ''}`}>
                {!showComplete ? (
                  <>
                    <div className="loading-spinner-container">
                      <div className="loading-spinner"></div>
                    </div>
                    <div className="loading-progress-bar">
                      <div className="loading-progress-fill"></div>
                    </div>
                  </>
                ) : (
                  <div className="loading-complete-icon">✅</div>
                )}
                <p className="loading-text">
                  {showComplete ? '🎉 识别完成！正在跳转到结果页面...' : 
                   (ocrPolling ? '⏳ 正在查询识别结果，请稍候...' : '🔍 AI正在识别药品，请稍候...')}
                </p>
                {ocrTaskId && !showComplete && (
                  <p className="loading-task-id">
                    任务ID: {ocrTaskId}
                  </p>
                )}
                <div className="loading-steps">
                  <div className="loading-step completed">
                    <span className="step-icon">📤</span>
                    <span className="step-text">上传图片</span>
                  </div>
                  <div className="loading-step-arrow">→</div>
                  <div className={`loading-step ${showComplete ? 'completed' : 'active'}`}>
                    <span className="step-icon">🔍</span>
                    <span className="step-text">{showComplete ? '识别完成' : (ocrPolling ? '查询结果' : '识别中')}</span>
                  </div>
                  <div className="loading-step-arrow">→</div>
                  <div className={`loading-step ${showComplete ? 'completed' : 'pending'}`}>
                    <span className="step-icon">✅</span>
                    <span className="step-text">完成</span>
                  </div>
                </div>
              </div>
            )}
            
            {/* 图片预览 */}
            {imagePreview && !isLoading && !showComplete && (
              <div className="upload-preview-container">
                <img src={imagePreview} alt="药品预览" className="upload-preview-image" />
                <button 
                  className="upload-clear-btn" 
                  onClick={(e) => {
                    e.stopPropagation();
                    setImagePreview(null);
                    if (fileInputRef.current) {
                      fileInputRef.current.value = '';
                    }
                  }}
                >
                  ✕
                </button>
              </div>
            )}
            
            {/* 默认提示内容 */}
            {!imagePreview && !isLoading && !showComplete && (
              <>
                <span className="upload-icon">💊</span>
                <p className="upload-text">拖拽药盒图片到此处，或点击上传</p>
                <p className="upload-hint">支持 JPG、PNG 格式，文件小于10MB</p>
              </>
            )}
          </div>

          <div className="btn-group">
            <button
              className={`btn btn-primary btn-large ${isLoading ? 'btn-loading' : ''}`}
              onClick={analyzeImage}
              disabled={!imagePreview || isLoading}
            >
              {isLoading ? (
                <>
                  <span className="btn-spinner"></span>
                  识别中...
                </>
              ) : (
                '🔍 开始识别'
              )}
            </button>
            <button
              className="btn btn-secondary btn-large"
              onClick={handleBatchSelectFiles}
              style={{ marginLeft: '16px' }}
            >
              📸 批量拍照
            </button>
          </div>
        </>
      )}

      {/* 隐藏的批量文件输入 */}
      <input
        type="file"
        ref={batchFileInputRef}
        id="batch-file-input"
        accept="image/*"
        multiple
        onChange={handleBatchFileSelect}
        style={{ display: 'none' }}
      />

      <div style={{ marginTop: '48px' }}>
        <h3 style={{ fontSize: '26px', fontWeight: 'bold', color: 'var(--tech-blue)', marginBottom: '24px' }}>
          ✍️ 手动搜索药品
        </h3>
        <div className="manual-search-wrapper">
          <ManualDrugSearch 
            onSelectDrug={(drug, callbacks = {}) => {
              const { onComplete, onProgress } = callbacks;
              
              // 使用统一的药品信息获取函数
              const drugInfo = {
                id: drug.id || Date.now(),
                spec: drug.spec || '',
                name: drug.name,
                manufacturer: drug.manufacturer || '',
                matchScore: drug.matchScore || 0,
                genericName: drug.genericName || drug.name,
                tradeName: drug.tradeName || '',
                category: drug.category || ''
              };
              
              // 更新进度消息
              if (onProgress) {
                onProgress('正在获取药品详情...');
              }
              
              fetchDrugDetail(drug.name, drugInfo, {
                showLoading: false,
                onComplete: () => {
                  // 更新进度消息
                  if (onProgress) {
                    onProgress('正在跳转到用药说明页面...');
                  }
                  // 延迟执行完成回调，确保页面跳转完成
                  setTimeout(() => {
                    if (onComplete) {
                      onComplete();
                    }
                  }, 500);
                }
              });
            }}
          />
        </div>
        <p style={{ 
          fontSize: '14px', 
          color: '#9E9E9E', 
          marginTop: '16px', 
          textAlign: 'center',
          lineHeight: '1.6'
        }}>
          💡 支持输入药品名称、别名、商品名或类别（如：感冒药、止痛药）进行智能搜索
        </p>
      </div>
    </div>
  );

  const renderRecognitionTab = () => (
    <div className="card" style={{ position: 'relative' }}>
      {/* 加载动画覆盖层 */}
      {isFetchingDrug && (
        <div className="loading-overlay">
          <div className="loading-spinner-container">
            <div className="loading-spinner"></div>
          </div>
          <div className="loading-progress-bar">
            <div className="loading-progress-fill"></div>
          </div>
          <p className="loading-text"> 正在查询药品详情，请稍候...</p>
        </div>
      )}
      
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '20px' }}>
        <h2 className="card-title" style={{ margin: 0 }}>
          <span className="card-title-icon">✅</span>
          识别结果
          {recognizedDrugs.length > 0 && (
            <span style={{ fontSize: '16px', color: '#6B6B6B', marginLeft: '12px', fontWeight: 'normal' }}>
              （共 {recognizedDrugs.length} 个药品）
            </span>
          )}
        </h2>
        <div style={{ display: 'flex', gap: '8px' }}>
          {/* 只有有识别结果时才显示全部加入药箱按钮 */}
          {recognizedDrugs.length > 0 && (
            <button
              onClick={async () => {
                // 获取所有选中的药品ID
                const selectedDrugIds = Array.from(batchSelectedForAdd);
                
                if (selectedDrugIds.length === 0) {
                  showToast('请先选择要加入药箱的药品', 'warning');
                  return;
                }
                
                // 筛选出选中的药品
                const selectedDrugs = recognizedDrugs.filter(drug => selectedDrugIds.includes(drug.id));
                
                if (selectedDrugs.length === 0) {
                  showToast('未找到选中的药品', 'error');
                  return;
                }
                
                // 清空之前的确认数据
                setBatchConfirmedDrugs([]);
                setBatchDrugIndex(0);
                
                // 打开第一个药品的确认弹窗
                setShowBatchConfirmModal(true);
              }}
              disabled={isBatchAdding || batchSelectedForAdd.size === 0}
              style={{
                padding: '12px 24px',
                fontSize: '16px',
                border: 'none',
                borderRadius: '12px',
                background: isBatchAdding ? '#CCCCCC' : (batchSelectedForAdd.size === 0 ? '#E0E0E0' : '#4CAF50'),
                color: 'white',
                cursor: isBatchAdding || batchSelectedForAdd.size === 0 ? 'not-allowed' : 'pointer',
                fontWeight: 'bold',
                boxShadow: '0 2px 8px rgba(76, 175, 80, 0.3)',
                transition: 'all 0.3s ease'
              }}
              onMouseEnter={(e) => {
                if (!isBatchAdding && batchSelectedForAdd.size > 0) {
                  e.target.style.background = '#45a049';
                  e.target.style.transform = 'scale(1.05)';
                }
              }}
              onMouseLeave={(e) => {
                if (!isBatchAdding && batchSelectedForAdd.size > 0) {
                  e.target.style.background = '#4CAF50';
                  e.target.style.transform = 'scale(1)';
                }
              }}
            >
              {isBatchAdding ? '⏳ 添加中...' : `✅ 加入药箱 (${batchSelectedForAdd.size}/${recognizedDrugs.length})`}
            </button>
          )}
          {recognizedDrugs.length > 0 && (
            <button
              className="btn btn-secondary"
              onClick={() => setActiveTab('upload')}
            >
              ← 返回继续识别
            </button>
          )}
        </div>
      </div>

      {recognizedDrugs.length > 0 ? (
        <div className="drug-list">
          {recognizedDrugs.map((drug, index) => {
            const isSelected = batchSelectedForAdd.has(drug.id);
            return (
              <div 
                key={index} 
                className={`drug-card ${isSelected ? 'selected' : ''}`} 
                style={{ 
                  animationDelay: `${index * 0.15}s`,
                  border: isSelected ? '3px solid #4CAF50' : '2px solid transparent',
                  boxShadow: isSelected ? '0 8px 24px rgba(76, 175, 80, 0.3)' : '0 2px 8px rgba(0, 0, 0, 0.08)',
                  cursor: 'pointer',
                  position: 'relative',
                  transition: 'all 0.3s ease'
                }}
                onClick={() => {
                  // 切换选中状态
                  setBatchSelectedForAdd(prev => {
                    const newSet = new Set(prev);
                    if (newSet.has(drug.id)) {
                      newSet.delete(drug.id);
                    } else {
                      newSet.add(drug.id);
                    }
                    return newSet;
                  });
                }}
              >
                {/* 选中状态标签 - 右上角 */}
                {isSelected && (
                  <div style={{
                    position: 'absolute',
                    top: '12px',
                    right: '12px',
                    background: 'linear-gradient(135deg, #4CAF50 0%, #66BB6A 100%)',
                    color: 'white',
                    padding: '8px 16px',
                    borderRadius: '20px',
                    fontSize: '15px',
                    fontWeight: 'bold',
                    boxShadow: '0 4px 12px rgba(76, 175, 80, 0.5)',
                    zIndex: 10,
                    display: 'flex',
                    alignItems: 'center',
                    gap: '6px',
                    animation: 'fadeInScale 0.3s ease-out'
                  }}>
                    <span style={{ fontSize: '18px' }}>✓</span>
                    <span>已选择</span>
                  </div>
                )}
                
                <span className="drug-card-icon">💊</span>
                <h4 className="drug-name">{drug.name}</h4>
                <p className="drug-info">规格：{drug.spec}</p>
                <p className="drug-info">生产厂家：{drug.manufacturer}</p>
                <p className="drug-info">匹配度：<span className="drug-match">{drug.matchScore}%</span></p>
                <button
                  className="btn btn-primary"
                  style={{ marginTop: '20px', width: '100%', minHeight: '56px' }}
                  onClick={(e) => {
                    e.stopPropagation(); // 阻止事件冒泡
                    fetchDrugDetail(drug.name, drug, {
                      showLoading: true
                    });
                  }}
                >
                   查看用药说明
                </button>
                {!drugList.some(d => d.name === drug.name) && (
                <button
                  className="btn btn-success"
                  style={{ marginTop: '12px', width: '100%', minHeight: '56px' }}
                  onClick={(e) => {
                    e.stopPropagation(); // 阻止事件冒泡
                    addToMedicineBox(drug);
                  }}
                >
                  ➕ 加入我的药箱
                </button>
                )}
              </div>
            );
          })}
        </div>
      ) : (
        <div className="loading-container">
          <p style={{ fontSize: '22px', color: 'var(--text-light)' }}>请先上传药品照片进行识别</p>
          <button className="btn btn-primary" style={{ marginTop: '24px' }} onClick={() => setActiveTab('upload')}>
            去上传
          </button>
        </div>
      )}
    </div>
  );

  const [showDrugList, setShowDrugList] = useState(false);
  const [isFetchingDrug, setIsFetchingDrug] = useState(false);

  // 统一的药品信息获取函数
  const fetchDrugDetail = (drugName, drugInfo = {}, options = {}) => {
    const { 
      showLoading = true,  // 是否显示加载状态
      onComplete = null    // 完成后的回调函数
    } = options;
    
    if (showLoading) {
      setIsFetchingDrug(true);
    }
    
    authFetch(`/api/v1/drug/detail?drugName=${encodeURIComponent(drugName)}`)
      .then(({ data }) => {
        if (data.code === 200 && data.data) {
          const drugDetail = data.data;
          // 合并基础信息和详细信息，确保字段完整性
          const fullDrugInfo = {
            id: drugInfo.id || Date.now(),
            name: drugInfo.name || drugDetail.genericName || drugName,
            spec: drugInfo.spec || drugDetail.specification || '',
            manufacturer: drugInfo.manufacturer || drugDetail.manufacturer || '',
            matchScore: drugInfo.matchScore || 0,
            genericName: drugDetail.genericName || drugName,
            tradeName: drugDetail.tradeName || '',
            approvalNumber: drugDetail.approvalNumber || '',
            category: drugDetail.category || '',
            ingredient: drugDetail.ingredient || '',
            indications: drugDetail.indications || '',
            usage: drugDetail.usage || '',
            precautions: drugDetail.precautions || '',
            adverseReactions: drugDetail.adverseReactions || '',
            description: drugDetail.description || '',
            dosage: drugDetail.usage || drugInfo.dosage || '',
            note: drugInfo.note || ''
          };
          // 先设置药品数据，然后立即切换标签
          setSelectedDrug(fullDrugInfo);
          setActiveTab('explanation');
          // 确保回调被调用
          setTimeout(() => {
            if (onComplete) onComplete();
          }, 0);
        } else {
          // 如果API返回数据不完整，使用现有信息并标记为不完整
          const fallbackDrug = {
            ...drugInfo,
            name: drugInfo.name || drugName,
            genericName: drugInfo.genericName || drugName,
            ingredient: drugInfo.ingredient || '暂无详细信息',
            indications: drugInfo.indications || '暂无详细信息',
            usage: drugInfo.usage || drugInfo.dosage || '暂无详细信息',
            precautions: drugInfo.precautions || '暂无详细信息',
            adverseReactions: drugInfo.adverseReactions || '暂无详细信息',
            description: drugInfo.description || ''
          };
          setSelectedDrug(fallbackDrug);
          setActiveTab('explanation');
          setTimeout(() => {
            if (onComplete) onComplete();
          }, 0);
        }
      })
      .catch(error => {
        console.error('获取药品详情失败:', error);
        // API调用失败时使用现有信息
        const fallbackDrug = {
          ...drugInfo,
          name: drugInfo.name || drugName,
          genericName: drugInfo.genericName || drugName,
          ingredient: drugInfo.ingredient || '暂无详细信息',
          indications: drugInfo.indications || '暂无详细信息',
          usage: drugInfo.usage || drugInfo.dosage || '暂无详细信息',
          precautions: drugInfo.precautions || '暂无详细信息',
          adverseReactions: drugInfo.adverseReactions || '暂无详细信息',
          description: drugInfo.description || ''
        };
        setSelectedDrug(fallbackDrug);
        setActiveTab('explanation');
        setTimeout(() => {
          if (onComplete) onComplete();
        }, 0);
      })
      .finally(() => {
        if (showLoading) {
          setIsFetchingDrug(false);
        }
      });
  };

  const renderExplanationTab = () => {
    // 初始状态：没有选中的药品时保持空白
    const hasSelectedDrug = selectedDrug !== null && selectedDrug !== undefined;
    
    if (!hasSelectedDrug) {
      return (
        <div className="card explanation-card empty-state">
          <div className="empty-state-icon">💊</div>
          <h2 className="card-title">
            <span className="card-title-icon">📖</span>
            用药说明（老年友好版）
          </h2>
          
          <div className="empty-state-content">
            <p className="empty-state-text">
              请先选择或识别一种药品，获取详细的用药指导
            </p>
            
            <div className="empty-state-actions">
              <button 
                className="btn btn-primary btn-large"
                onClick={() => setShowDrugList(true)}
              >
                📦 从药箱选择药品
              </button>
              <button 
                className="btn btn-secondary btn-large"
                onClick={() => setActiveTab('upload')}
              >
                📷 上传图片识别
              </button>
            </div>
          </div>
        </div>
      );
    }

    // 根据选中的药品获取用药说明数据
    const drugInfo = selectedDrug;

    // 使用从API获取的真实药品详细信息，如果没有则使用默认值
    const drugDetails = {
      ingredient: drugInfo.ingredient || '暂无详细信息',
      indications: drugInfo.indications || '暂无详细信息',
      usage: drugInfo.usage || drugInfo.dosage || '暂无详细信息',
      precautions: drugInfo.precautions || '暂无详细信息',
      adverseReactions: drugInfo.adverseReactions || '暂无详细信息'
    };

    // 将老年友好指导转换为HTML格式显示
    const formatGuideForDisplay = (guideText) => {
      if (!guideText) return '';
      
      // 将换行符转换为HTML换行，并添加高亮样式
      return guideText
        .split('\n')
        .filter(line => line.trim())
        .map((line, index) => {
          // 为【】中的内容添加高亮
          let formattedLine = line.replace(
            /【([^】]+)】/g,
            '<span class="highlight">【$1】</span>'
          );
          return `<div key={${index}} style="margin-bottom: 12px; line-height: 1.8;">${formattedLine}</div>`;
        })
        .join('');
    };

    // 生成用于显示的HTML内容
    const displayGuideHtml = formatGuideForDisplay(elderlyGuide);

    return (
      <div className="card explanation-card">
        <div className="herb-pattern"></div>
        
        {/* 头部区域：标题和操作按钮 */}
        <div className="explanation-header">
          <h2 className="card-title">
            <span className="card-title-icon">📖</span>
            用药说明（老年友好版）
          </h2>
          
          <div className="explanation-actions">
            <button 
              className="btn btn-secondary btn-medium"
              onClick={() => setShowDrugList(true)}
            >
              📦 切换药品
            </button>
            <button 
              className="btn btn-primary btn-medium"
              onClick={() => setActiveTab('upload')}
            >
              📷 上传识别
            </button>
          </div>
        </div>

        <div className="explanation-layout">
          {/* 医学原文折叠对照 */}
          <div style={{
            borderRadius: '12px',
            marginBottom: '16px',
            border: '1px solid #e2e8f0',
            overflow: 'hidden'
          }}>
            <div
              onClick={() => setShowOriginalText(!showOriginalText)}
              style={{
                display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                padding: '10px 16px',
                background: 'linear-gradient(135deg, #faf5ff 0%, #f3e8ff 100%)',
                cursor: 'pointer', userSelect: 'none'
              }}
            >
              <span style={{ fontSize: '14px', fontWeight: 'bold', color: '#7c3aed', display: 'flex', alignItems: 'center', gap: '6px' }}>
                📄 医学原文
                <span style={{ fontSize: '11px', fontWeight: 'normal', color: '#a78bfa' }}>对照查看</span>
              </span>
              <span style={{ fontSize: '13px', color: '#7c3aed', transition: 'transform 0.2s', transform: showOriginalText ? 'rotate(180deg)' : 'rotate(0deg)' }}>
                ▼
              </span>
            </div>
            {showOriginalText && (
              <div style={{ padding: '14px 16px', background: '#fafafa' }}>
                {/* 左右对照布局 */}
                <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px', height: '400px' }}>
                  {/* 左侧：老年友好版摘要 */}
                  <div style={{ background: '#f0fdf4', borderRadius: '10px', padding: '12px', border: '1px solid #bbf7d0', overflowY: 'auto' }}>
                    <h4 style={{ fontSize: '16px', fontWeight: 'bold', color: '#16a34a', marginBottom: '10px', display: 'flex', alignItems: 'center', gap: '4px' }}>
                      👴 老年友好版
                    </h4>
                    {elderlyGuide ? (
                      <div style={{ fontSize: '16px', lineHeight: '2', color: '#374151', whiteSpace: 'pre-wrap' }}
                        dangerouslySetInnerHTML={{ __html: DOMPurify.sanitize(displayGuideHtml) }}
                      />
                    ) : (
                      <p style={{ fontSize: '16px', color: '#999' }}>加载中...</p>
                    )}
                  </div>
                  {/* 右侧：医学原文 */}
                  <div style={{ background: '#fffbeb', borderRadius: '10px', padding: '12px', border: '1px solid #fde68a', overflowY: 'auto' }}>
                    <h4 style={{ fontSize: '16px', fontWeight: 'bold', color: '#b45309', marginBottom: '10px', display: 'flex', alignItems: 'center', gap: '4px' }}>
                      📋 医学原文
                    </h4>
                    <div style={{ fontSize: '16px', lineHeight: '2', color: '#374151' }}>
                      <div style={{ marginBottom: '10px' }}>
                        <span style={{ fontWeight: 'bold', color: '#92400e', fontSize: '17px' }}>【成分】</span>
                        <p style={{ margin: '2px 0' }}>{drugDetails.ingredient}</p>
                      </div>
                      <div style={{ marginBottom: '10px' }}>
                        <span style={{ fontWeight: 'bold', color: '#92400e', fontSize: '17px' }}>【适应症】</span>
                        <p style={{ margin: '2px 0' }}>{drugDetails.indications}</p>
                      </div>
                      <div style={{ marginBottom: '10px' }}>
                        <span style={{ fontWeight: 'bold', color: '#92400e', fontSize: '17px' }}>【用法用量】</span>
                        <p style={{ margin: '2px 0' }}>{drugDetails.usage}</p>
                      </div>
                      <div style={{ marginBottom: '10px' }}>
                        <span style={{ fontWeight: 'bold', color: '#92400e', fontSize: '17px' }}>【注意事项】</span>
                        <p style={{ margin: '2px 0' }}>{drugDetails.precautions}</p>
                      </div>
                      <div>
                        <span style={{ fontWeight: 'bold', color: '#92400e', fontSize: '17px' }}>【不良反应】</span>
                        <p style={{ margin: '2px 0' }}>{drugDetails.adverseReactions}</p>
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            )}
          </div>

          {/* 上方区域：虚拟药剂师 */}
          <div className="pharmacist-section">
            <div className="chat-section">
              <div className="chat-header">
                <div className="speaker-avatar">👨‍⚕️</div>
                <div className="speaker-info">
                  <p className="speaker-name">虚拟药剂师</p>
                  <p className="speaker-title">老年友好用药指导</p>
                </div>
              </div>

              <div className="chat-bubble-wrapper">
                <div className="chat-bubble-avatar">👨‍⚕️</div>
                <div className="chat-bubble-content">
                  {isLoadingGuide ? (
                    <div style={{ textAlign: 'center', padding: '20px', color: '#666' }}>
                      <div className="loading-dna" style={{ marginBottom: '10px' }}>
                        <div className="dna-dot"></div>
                        <div className="dna-dot"></div>
                        <div className="dna-dot"></div>
                      </div>
                      <p style={{ fontSize: '14px' }}>正在生成老年友好用药指导...</p>
                    </div>
                  ) : elderlyGuide ? (
                    <div 
                      className="chat-bubble-text elderly-guide"
                      style={{ 
                        whiteSpace: 'pre-wrap', 
                        lineHeight: '2',
                        fontSize: '16px'
                      }}
                      dangerouslySetInnerHTML={{ __html: DOMPurify.sanitize(displayGuideHtml) }}
                    />
                  ) : (
                    <p className="chat-bubble-text" style={{ color: '#999' }}>
                      正在加载用药指导...
                    </p>
                  )}
                  <div className="voice-wave-animation">
                    <span className="wave-bar"></span>
                    <span className="wave-bar"></span>
                    <span className="wave-bar"></span>
                    <span className="wave-bar"></span>
                    <span className="wave-bar"></span>
                  </div>
                </div>
              </div>

              <div className="voice-controls">
                <button
                  className={`btn ${isSpeaking ? 'btn-secondary' : 'btn-primary'}`}
                  onClick={() => isSpeaking ? stopSpeaking() : speak(elderlyGuide || '您好，正在加载用药指导')}
                  disabled={!elderlyGuide}
                >
                  {isSpeaking ? '⏸️ 停止播放' : '🔊 播放语音'}
                </button>
                <div className="speed-controls">
                  <span>语速：</span>
                  <button
                    className={`speed-btn ${speechRate === 0.6 ? 'active' : ''}`}
                    onClick={() => setSpeechRate(0.6)}
                  >
                    慢速
                  </button>
                  <button
                    className={`speed-btn ${speechRate === 1 ? 'active' : ''}`}
                    onClick={() => setSpeechRate(1)}
                  >
                    正常
                  </button>
                </div>
              </div>
            </div>
          </div>

          {/* 追问功能区域 */}
          <div style={{
            marginTop: '16px',
            borderRadius: '12px',
            border: '1px solid #bfdbfe',
            overflow: 'hidden',
            background: '#fff'
          }}>
            {/* 标题栏 - 蓝色渐变 */}
            <div style={{
              padding: '10px 16px',
              background: 'linear-gradient(135deg, #3b82f6 0%, #1d4ed8 100%)',
              color: '#fff',
              fontSize: '15px',
              fontWeight: 'bold',
              display: 'flex',
              alignItems: 'center',
              gap: '6px'
            }}>
              💬 向药师追问
              <span style={{ fontSize: '11px', fontWeight: 'normal', opacity: 0.8 }}>有疑问随时问</span>
            </div>

            {/* 对话消息区域 */}
            <div ref={followUpMessagesRef} style={{
              maxHeight: '300px',
              overflowY: 'auto',
              padding: '12px',
              background: '#f8fafc'
            }}>
              {followUpMessages.length === 0 && !isFollowUpLoading && (
                <p style={{ textAlign: 'center', color: '#94a3b8', fontSize: '14px', padding: '20px 0' }}>
                  如果对用药说明有疑问，请在下方输入您的问题
                </p>
              )}
              {followUpMessages.map((msg, idx) => {
                const isAssistant = msg.role === 'assistant';
                const isThisSpeaking = speakingFollowUpIdx === idx && isFollowUpSpeaking;
                return (
                  <div key={idx} style={{
                    display: 'flex',
                    gap: '8px',
                    marginBottom: '10px',
                    flexDirection: isAssistant ? 'row' : 'row-reverse'
                  }}>
                    {isAssistant && (
                      <div style={{
                        width: '32px', height: '32px', borderRadius: '50%',
                        background: '#3b82f6', color: '#fff',
                        display: 'flex', alignItems: 'center', justifyContent: 'center',
                        fontSize: '16px', flexShrink: 0
                      }}>👨‍⚕️</div>
                    )}
                    <div style={{
                      display: 'flex', flexDirection: 'column',
                      maxWidth: '75%',
                      alignItems: isAssistant ? 'flex-start' : 'stretch'
                    }}>
                      <div style={{
                        padding: '10px 14px',
                        borderRadius: '12px',
                        fontSize: '15px',
                        lineHeight: '1.6',
                        whiteSpace: 'pre-wrap',
                        background: isAssistant ? '#fff' : '#3b82f6',
                        color: isAssistant ? '#1e293b' : '#fff',
                        border: isAssistant ? '1px solid #e2e8f0' : 'none',
                        boxShadow: '0 1px 2px rgba(0,0,0,0.05)'
                      }}>
                        {msg.content}
                      </div>
                      {isAssistant && msg.content && (
                        <button
                          onClick={() => toggleFollowUpSpeech(idx, msg.content)}
                          title={isThisSpeaking ? '停止播放' : '播放语音'}
                          style={{
                            marginTop: '4px', padding: '4px 8px', fontSize: '16px',
                            color: isThisSpeaking ? '#dc2626' : '#2563eb',
                            background: '#fff',
                            border: `1px solid ${isThisSpeaking ? '#fecaca' : '#bfdbfe'}`,
                            borderRadius: '50%', cursor: 'pointer',
                            display: 'inline-flex', alignItems: 'center', justifyContent: 'center',
                            width: '32px', height: '32px', alignSelf: 'flex-start', lineHeight: 1
                          }}
                        >
                          {isThisSpeaking ? '🔊' : '🔇'}
                        </button>
                      )}
                    </div>
                  </div>
                );
              })}
              {isFollowUpLoading && (
                <div style={{ display: 'flex', gap: '8px', marginBottom: '10px' }}>
                  <div style={{
                    width: '32px', height: '32px', borderRadius: '50%',
                    background: '#3b82f6', color: '#fff',
                    display: 'flex', alignItems: 'center', justifyContent: 'center',
                    fontSize: '16px', flexShrink: 0
                  }}>👨‍⚕️</div>
                  <div style={{
                    padding: '10px 14px', borderRadius: '12px',
                    background: '#fff', border: '1px solid #e2e8f0',
                    fontSize: '14px', color: '#64748b'
                  }}>
                    正在思考...
                  </div>
                </div>
              )}
            </div>

            {/* 输入区域 */}
            <div style={{
              padding: '10px 12px',
              borderTop: '1px solid #e2e8f0',
              background: '#fff',
              display: 'flex',
              gap: '8px'
            }}>
              <input
                type="text"
                value={followUpQuestion}
                onChange={(e) => setFollowUpQuestion(e.target.value)}
                onKeyDown={(e) => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); handleAskFollowUp(); } }}
                placeholder="输入您的问题，回车发送..."
                disabled={isFollowUpLoading}
                style={{
                  flex: 1, padding: '8px 12px', fontSize: '15px',
                  border: '1px solid #cbd5e1', borderRadius: '8px',
                  outline: 'none'
                }}
              />
              <button
                onClick={handleAskFollowUp}
                disabled={!followUpQuestion.trim() || isFollowUpLoading}
                style={{
                  padding: '8px 16px', fontSize: '15px',
                  background: (!followUpQuestion.trim() || isFollowUpLoading) ? '#94a3b8' : '#3b82f6',
                  color: '#fff', border: 'none', borderRadius: '8px',
                  cursor: (!followUpQuestion.trim() || isFollowUpLoading) ? 'not-allowed' : 'pointer',
                  whiteSpace: 'nowrap'
                }}
              >
                发送
              </button>
            </div>
          </div>

          {/* 下方区域：药品信息 */}
          <div className="drug-details-section">
            <div className="left-drug-column">
              <div className="drug-info-panel">
                <div className="drug-info-card">
                  <div className="drug-info-icon">💊</div>
                  <h3 className="drug-info-name">{drugInfo.name}</h3>
                  <p className="drug-info-spec">规格：{drugInfo.spec}</p>
                  <p className="drug-info-mfr">{drugInfo.manufacturer}</p>
                  <div className="drug-info-divider"></div>
                  <p className="drug-info-dosage">💉 {drugInfo.dosage}</p>
                  <p className="drug-info-note">📌 {drugInfo.note}</p>
                </div>

                {/* 药品基本信息卡片 */}
                <div className="drug-details-card basic-info">
                  <div className="detail-section">
                    <h4 className="detail-title">🧪 药品成分</h4>
                    <p className="detail-content">{drugDetails.ingredient}</p>
                  </div>
                  <div className="detail-section">
                    <h4 className="detail-title">🎯 适应症</h4>
                    <p className="detail-content">{drugDetails.indications}</p>
                  </div>
                </div>
              </div>

              {/* 突出的加入药箱按钮 - 已在药箱中则隐藏 */}
              {!drugList.some(d => d.name === drugInfo.name) && (
              <div className="add-to-box-prominent">
                <button
                  className="btn btn-success btn-extra-large"
                  onClick={() => addToMedicineBox(drugInfo)}
                >
                  <span className="btn-icon">➕</span>
                  <span className="btn-text">加入我的药箱</span>
                </button>
              </div>
              )}
            </div>

            <div className="right-panel">
              {/* 核心用药信息 - 突出显示 */}
              <div className="key-info-card">
                <div className="key-info-header">
                  <div className="key-info-icon">📋</div>
                  <h3 className="key-info-title">用法用量</h3>
                </div>
                <div className="key-info-content">
                  <p className="key-info-text">{drugDetails.usage}</p>
                </div>
              </div>

              {/* 重要注意事项 */}
              <div className="warning-info-card">
                <div className="warning-info-header">
                  <div className="warning-info-icon">⚠️</div>
                  <h3 className="warning-info-title">注意事项</h3>
                </div>
                <div className="warning-info-content">
                  <p className="warning-info-text">{drugDetails.precautions}</p>
                </div>
              </div>

              {/* 不良反应 */}
              <div className="side-effect-card">
                <div className="side-effect-header">
                  <div className="side-effect-icon">🤒</div>
                  <h3 className="side-effect-title">不良反应</h3>
                </div>
                <div className="side-effect-content">
                  <p className="side-effect-text">{drugDetails.adverseReactions}</p>
                </div>
              </div>
            </div>
          </div>
        </div>

        <div className="warning-box">
          <h4 className="warning-title">
            ⚠️ 重要提醒
          </h4>
          <p className="warning-text">以上内容由AI生成，用药请遵医嘱</p>
        </div>
      </div>
    );
  };

  const renderConflictTab = () => {
    // 冲突规则缓存 key
    const CONFLICT_RULES_CACHE_KEY = 'conflict_rules_cache';

    // 从本地缓存加载冲突规则（断网时使用）
    const loadConflictFromCache = () => {
      try {
        const cached = localStorage.getItem(CONFLICT_RULES_CACHE_KEY);
        if (cached) {
          const { report, drugNames } = JSON.parse(cached);
          
          // 检查缓存的药品列表是否与当前药箱匹配
          const currentDrugNames = drugList.map(d => d.name).sort();
          const cachedDrugNames = [...drugNames].sort();
          const isCacheValid = JSON.stringify(currentDrugNames) === JSON.stringify(cachedDrugNames);
          
          if (isCacheValid) {
            setConflictReport(report);
            showToast('已加载缓存的冲突规则（离线模式）', 'info');
            return true;
          } else {
            showToast('缓存的冲突规则与当前药箱不匹配，请联网后重新检测', 'warning');
          }
        }
      } catch (err) {
        console.error('从缓存加载冲突规则失败:', err);
      }
      return false;
    };

    // 调用冲突检测API
    const handleCheckConflicts = async () => {
      if (drugList.length === 0) {
        showToast('请先添加药品到药箱', 'warning');
        return;
      }

      setIsCheckingConflicts(true);
      setConflictError(null);

      try {
        // 获取药箱中的药品名称列表
        const drugNames = drugList.map(drug => drug.name);
        

        const { data } = await authFetch('/api/conflict/check', {
          method: 'POST',
          body: JSON.stringify(drugNames)
        });

        if (data.code === 200 && data.data) {
          setConflictReport(data.data);
          
          // 保存到本地缓存（用于断网可读）
          try {
            localStorage.setItem(CONFLICT_RULES_CACHE_KEY, JSON.stringify({
              report: data.data,
              drugNames: drugNames,
              timestamp: Date.now()
            }));
          } catch (cacheErr) {
            console.error('缓存冲突规则失败:', cacheErr);
          }
        } else {
          setConflictError(data.message || '冲突检测失败');
          // 尝试从缓存读取
          loadConflictFromCache();
        }
      } catch (error) {
        console.error('冲突检测异常:', error);
        setConflictError('网络错误，请稍后重试');
        // 尝试从缓存读取
        loadConflictFromCache();
      } finally {
        setIsCheckingConflicts(false);
      }
    };

    // 生成冲突报告卡片
    const handleGenerateReport = async (action) => {
      if (!conflictReport || !conflictReport.conflicts || conflictReport.conflicts.length === 0) {
        return;
      }
      
      if (action === 'screenshot') {
        // 截图/图片合成 - 使用隐藏容器
        try {
          // 1. 显示隐藏容器
          setShowScreenshotContainer(true);
          
          // 2. 等待渲染完成
          await new Promise(resolve => setTimeout(resolve, 150));
          
          // 3. 对隐藏容器截图
          if (screenshotContainerRef.current) {
            const canvas = await html2canvas(screenshotContainerRef.current, {
              backgroundColor: '#ffffff',
              scale: 2,
              useCORS: true
            });
            
            // 4. 下载图片
            const link = document.createElement('a');
            link.download = `用药冲突报告_${new Date().toLocaleDateString('zh-CN').replace(/\//g, '-')}.png`;
            link.href = canvas.toDataURL('image/png');
            link.click();
          }
          
          // 5. 隐藏容器
          setShowScreenshotContainer(false);
        } catch (error) {
          console.error('截图失败:', error);
          setShowScreenshotContainer(false);
        }
      } else if (action === 'copy') {
        // 显示弹窗并复制文本
        setShowConflictReport(true);
        await new Promise(resolve => setTimeout(resolve, 100));
        
        const textContent = [
          ` 用药冲突检测报告`,
          `检测时间: ${formatDateTime(conflictReport.checkTime)}`,
          `检测药品数: ${conflictReport.drugsChecked?.length || 0} 种`,
          '',
          `🔴 严重: ${conflictReport.statistics.severeCount} | 🟡 中度: ${conflictReport.statistics.moderateCount} |  轻微: ${conflictReport.statistics.mildCount}`,
          '',
          '冲突详情:',
          ...conflictReport.conflicts.map((c, i) => {
            let level = c.severity === 'SEVERE' ? '🔴 严重冲突' : c.severity === 'MODERATE' ? '🟡 中等冲突' : '🔵 轻微注意';
            let text = `${i + 1}. ${level}: ${c.drugA} ⚡ ${c.drugB}`;
            if (c.conflictExplanation) text += `\n   说明: ${c.conflictExplanation}`;
            if (c.riskWarning) text += `\n   ⚠️ ${c.riskWarning}`;
            return text;
          }),
          '',
          conflictReport.generalAdvice ? `💊 总体建议: ${conflictReport.generalAdvice}` : ''
        ].join('\n');

        try {
          await navigator.clipboard.writeText(textContent);
        } catch (error) {
          console.error('复制失败:', error);
        }
      }
    };

    // 场景化选项配置（精简预设，鼓励用户自定义）
    const scenarioOptions = [
      { id: 'grapefruit', label: '🍊 西柚汁', type: 'beverage', value: '西柚汁' },
      { id: 'alcohol', label: '🍺 酒', type: 'beverage', value: '酒精' },
      { id: 'coffee', label: '☕ 咖啡', type: 'beverage', value: '咖啡' },
      { id: 'tea', label: '🍵 浓茶', type: 'beverage', value: '浓茶' },
      { id: 'vitamin_c', label: '💊 维C', type: 'supplement', value: '维生素C' },
      { id: 'calcium', label: '💊 钙片', type: 'supplement', value: '钙片' },
      { id: 'ginseng', label: '🌿 人参', type: 'supplement', value: '人参' },
      { id: 'seafood', label: '🦐 海鲜', type: 'food', value: '海鲜' },
    ];

    // 切换场景标签选中状态
    const toggleScenario = (scenario) => {
      setSelectedScenarios(prev => {
        const exists = prev.find(s => s.id === scenario.id);
        if (exists) return prev.filter(s => s.id !== scenario.id);
        return [...prev, scenario];
      });
      setScenarioConflictReport(null);
    };

    // 添加自定义食物
    const addCustomFood = () => {
      const trimmed = customFoodInput.trim();
      if (!trimmed) return;
      const customId = 'custom_' + Date.now();
      setSelectedScenarios(prev => [...prev, { id: customId, label: trimmed, type: 'food', value: trimmed }]);
      setCustomFoodInput('');
      setScenarioConflictReport(null);
    };

    // 调用 /analyze 端点进行综合冲突检测
    const handleAnalyzeConflicts = async () => {
      if (drugList.length === 0) {
        showToast('请先添加药品到药箱', 'warning');
        return;
      }
      if (selectedScenarios.length === 0) {
        showToast('请至少选择一个场景选项', 'warning');
        return;
      }

      setIsCheckingScenario(true);
      setScenarioConflictReport(null);

      try {
        const drugNames = drugList.map(d => d.name);
        const supplements = selectedScenarios.filter(s => s.type === 'supplement').map(s => s.value);
        const beverages = selectedScenarios.filter(s => s.type === 'beverage').map(s => s.value);
        const foods = selectedScenarios.filter(s => s.type === 'food').map(s => s.value);

        const requestBody = {
          drugNames,
          supplements: supplements.length > 0 ? supplements : undefined,
          beverages: beverages.length > 0 ? beverages : undefined,
          foods: foods.length > 0 ? foods : undefined,
          detailed: true,
          includeAlternatives: true
        };


        const { data } = await authFetch('/api/conflict/analyze', {
          method: 'POST',
          body: JSON.stringify(requestBody)
        });

        if (data.code === 200 && data.data) {
          setScenarioConflictReport(data.data);
        } else {
          showToast(data.message || '综合冲突检测失败', 'error');
        }
      } catch (error) {
        console.error('综合冲突检测异常:', error);
        showToast('网络错误，请稍后重试', 'error');
      } finally {
        setIsCheckingScenario(false);
      }
    };

    return (
      <div className="card">
        <h2 className="card-title">
          <span className="card-title-icon">⚠️</span>
          用药安全检查
        </h2>

        {/* 自动快速检测结果横幅 */}
        {isAutoChecking && (
          <div style={{
            borderRadius: '12px',
            padding: '14px 16px',
            marginBottom: '20px',
            background: '#f0f9ff',
            border: '1px solid #bae6fd',
            display: 'flex',
            alignItems: 'center',
            gap: '10px'
          }}>
            <div className="loading-spinner" style={{ width: '18px', height: '18px', borderWidth: '2px' }}></div>
            <span style={{ fontSize: '14px', color: '#0369a1' }}>正在自动检测药品冲突...</span>
          </div>
        )}
        {!isAutoChecking && autoCheckResult && autoCheckResult.conflicts && autoCheckResult.conflicts.length > 0 && (
          <div style={{
            borderRadius: '12px',
            padding: '14px 16px',
            marginBottom: '20px',
            background: autoCheckResult.hasSevereConflict ? '#fef2f2' : '#fffbeb',
            border: autoCheckResult.hasSevereConflict ? '1px solid #fca5a5' : '1px solid #fcd34d',
            animation: 'pulse-border 2s ease-in-out infinite'
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '8px', marginBottom: '8px' }}>
              <span style={{ fontSize: '20px' }}>{autoCheckResult.hasSevereConflict ? '🔴' : '🟡'}</span>
              <span style={{
                fontSize: '15px',
                fontWeight: 'bold',
                color: autoCheckResult.hasSevereConflict ? '#dc2626' : '#d97706'
              }}>
                {autoCheckResult.hasSevereConflict ? '发现严重冲突！' : '发现潜在冲突'}
              </span>
            </div>
            <p style={{ fontSize: '13px', color: '#555', marginBottom: '8px' }}>
              快速检测发现 {autoCheckResult.conflicts.length} 个冲突项
              {autoCheckResult.statistics && (
                <>（
                {autoCheckResult.statistics.severeCount > 0 && <span style={{ color: '#dc2626', fontWeight: 'bold' }}>{autoCheckResult.statistics.severeCount}严重 </span>}
                {autoCheckResult.statistics.moderateCount > 0 && <span style={{ color: '#d97706' }}>{autoCheckResult.statistics.moderateCount}中度 </span>}
                {autoCheckResult.statistics.mildCount > 0 && <span style={{ color: '#ca8a04' }}>{autoCheckResult.statistics.mildCount}轻微</span>}
                ）</>
              )}
            </p>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: '6px' }}>
              {autoCheckResult.conflicts.slice(0, 3).map((c, i) => (
                <span key={i} style={{
                  padding: '3px 10px',
                  borderRadius: '8px',
                  fontSize: '12px',
                  background: c.severity === 'SEVERE' ? '#fee2e2' : c.severity === 'MODERATE' ? '#fef3c7' : '#f0fdf4',
                  color: c.severity === 'SEVERE' ? '#dc2626' : c.severity === 'MODERATE' ? '#d97706' : '#16a34a'
                }}>
                  {c.drugA} × {c.drugB}
                </span>
              ))}
              {autoCheckResult.conflicts.length > 3 && (
                <span style={{ padding: '3px 10px', borderRadius: '8px', fontSize: '12px', background: '#f1f5f9', color: '#64748b' }}>
                  +{autoCheckResult.conflicts.length - 3}项
                </span>
              )}
            </div>
            <p style={{ fontSize: '12px', color: '#888', marginTop: '10px' }}>
              以上为本地规则快速检测结果，点击下方"开始检测"可获取AI深度分析
            </p>
          </div>
        )}
        {!isAutoChecking && autoCheckResult && (!autoCheckResult.conflicts || autoCheckResult.conflicts.length === 0) && drugList.length >= 2 && !conflictReport && (
          <div style={{
            borderRadius: '12px',
            padding: '14px 16px',
            marginBottom: '20px',
            background: '#f0fdf4',
            border: '1px solid #86efac'
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
              <span style={{ fontSize: '20px' }}>🟢</span>
              <span style={{ fontSize: '14px', color: '#16a34a', fontWeight: 'bold' }}>快速检测未发现明显冲突</span>
            </div>
            <p style={{ fontSize: '12px', color: '#888', marginTop: '6px' }}>
              本地规则未发现冲突，如需更全面的分析请点击"开始检测"
            </p>
          </div>
        )}

        {/* 药品/食物/保健品综合冲突 - 折叠面板 */}
        <div style={{
          borderRadius: '12px',
          marginBottom: '20px',
          border: '1px solid #bae6fd',
          overflow: 'hidden'
        }}>
          {/* 折叠标题栏 */}
          <div
            onClick={() => setShowScenarioPanel(!showScenarioPanel)}
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              padding: '12px 16px',
              background: 'linear-gradient(135deg, #f0f9ff 0%, #e0f2fe 100%)',
              cursor: 'pointer',
              userSelect: 'none'
            }}
          >
            <span style={{ fontSize: '15px', fontWeight: 'bold', color: '#0369a1', display: 'flex', alignItems: 'center', gap: '6px' }}>
              🍽️ 药品/食物/保健品综合冲突
              {selectedScenarios.length > 0 && (
                <span style={{
                  fontSize: '11px', padding: '2px 8px', borderRadius: '10px',
                  background: '#0284c7', color: 'white'
                }}>
                  {selectedScenarios.length}项
                </span>
              )}
            </span>
            <span style={{ fontSize: '14px', color: '#0369a1', transition: 'transform 0.2s', transform: showScenarioPanel ? 'rotate(180deg)' : 'rotate(0deg)' }}>
              ▼
            </span>
          </div>

          {/* 折叠内容 */}
          {showScenarioPanel && (
            <div style={{ padding: '14px 16px', background: '#f8fafc' }}>
              <p style={{ fontSize: '13px', color: '#64748b', marginBottom: '10px' }}>
                选择今天的饮食/保健品，AI分析与您药品是否冲突
              </p>

              {/* 场景标签选择 */}
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: '8px', marginBottom: '10px' }}>
                {scenarioOptions.map(scenario => {
                  const isSelected = selectedScenarios.some(s => s.id === scenario.id);
                  return (
                    <button
                      key={scenario.id}
                      onClick={() => toggleScenario(scenario)}
                      style={{
                        padding: '5px 12px',
                        borderRadius: '16px',
                        fontSize: '13px',
                        border: isSelected ? '2px solid #0284c7' : '1.5px solid #cbd5e1',
                        background: isSelected ? '#0284c7' : '#ffffff',
                        color: isSelected ? '#ffffff' : '#475569',
                        cursor: 'pointer',
                        transition: 'all 0.15s ease'
                      }}
                    >
                      {scenario.label}
                    </button>
                  );
                })}
              </div>

              {/* 自定义输入 */}
              <div style={{ display: 'flex', gap: '6px', marginBottom: '10px' }}>
                <input
                  type="text"
                  value={customFoodInput}
                  onChange={(e) => setCustomFoodInput(e.target.value)}
                  onKeyDown={(e) => e.key === 'Enter' && addCustomFood()}
                  placeholder="输入其他食物/饮品，回车添加"
                  style={{
                    flex: 1, padding: '7px 12px', borderRadius: '8px',
                    border: '1.5px solid #cbd5e1', fontSize: '13px', outline: 'none'
                  }}
                />
                <button
                  onClick={addCustomFood}
                  style={{
                    padding: '7px 14px', borderRadius: '8px', border: 'none',
                    background: '#0284c7', color: 'white', fontSize: '13px', cursor: 'pointer'
                  }}
                >
                  添加
                </button>
              </div>

              {/* 已选标签 */}
              {selectedScenarios.length > 0 && (
                <div style={{ marginBottom: '10px' }}>
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: '5px' }}>
                    {selectedScenarios.map(s => (
                      <span key={s.id} style={{
                        padding: '3px 10px', borderRadius: '10px', fontSize: '11px',
                        background: s.type === 'beverage' ? '#dbeafe' : s.type === 'supplement' ? '#fce7f3' : '#dcfce7',
                        color: s.type === 'beverage' ? '#1d4ed8' : s.type === 'supplement' ? '#be185d' : '#15803d',
                        display: 'flex', alignItems: 'center', gap: '3px'
                      }}>
                        {s.value}
                        <span onClick={() => toggleScenario(s)} style={{ cursor: 'pointer', fontWeight: 'bold' }}>×</span>
                      </span>
                    ))}
                  </div>
                </div>
              )}

              {/* 检测按钮 */}
              <button
                className="btn btn-primary"
                onClick={handleAnalyzeConflicts}
                disabled={isCheckingScenario || drugList.length === 0 || selectedScenarios.length === 0}
                style={{
                  width: '100%', minHeight: '40px', fontSize: '14px',
                  opacity: (isCheckingScenario || drugList.length === 0 || selectedScenarios.length === 0) ? 0.6 : 1
                }}
              >
                {isCheckingScenario ? '🔍 AI分析中...' : '🔬 综合冲突检测'}
              </button>
            </div>
          )}
        </div>

        {/* 综合冲突检测结果 */}
        {isCheckingScenario && (
          <div style={{ textAlign: 'center', padding: '20px' }}>
            <div className="loading-spinner-container" style={{ margin: '0 auto 12px' }}>
              <div className="loading-spinner"></div>
            </div>
            <p style={{ fontSize: '14px', color: 'var(--text-primary)' }}>
              🔍 AI分析中：{drugList.map(d => d.name).join('、')} × {selectedScenarios.map(s => s.value).join('、')}
            </p>
          </div>
        )}

        {scenarioConflictReport && !isCheckingScenario && (
          <div style={{
            borderRadius: '12px',
            padding: '14px',
            marginBottom: '16px',
            border: scenarioConflictReport.hasSevereConflict ? '1px solid #fca5a5' : '1px solid #86efac',
            background: scenarioConflictReport.hasSevereConflict ? '#fef2f2' : '#f0fdf4'
          }}>
            <h4 style={{
              fontSize: '15px', fontWeight: 'bold', marginBottom: '10px',
              color: scenarioConflictReport.hasSevereConflict ? '#dc2626' : '#16a34a',
              display: 'flex', alignItems: 'center', gap: '6px'
            }}>
              {scenarioConflictReport.hasSevereConflict ? '🔴 发现严重冲突' : '🟢 未发现严重冲突'}
            </h4>

            {/* 检测范围 */}
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: '6px', marginBottom: '10px' }}>
              {scenarioConflictReport.drugsChecked?.length > 0 && (
                <span style={{ padding: '2px 8px', borderRadius: '6px', fontSize: '14px', background: '#dbeafe', color: '#1d4ed8' }}>
                  💊{scenarioConflictReport.drugsChecked.join('、')}
                </span>
              )}
              {scenarioConflictReport.beveragesChecked?.length > 0 && (
                <span style={{ padding: '2px 8px', borderRadius: '6px', fontSize: '14px', background: '#fef3c7', color: '#92400e' }}>
                  🥤{scenarioConflictReport.beveragesChecked.join('、')}
                </span>
              )}
              {scenarioConflictReport.supplementsChecked?.length > 0 && (
                <span style={{ padding: '2px 8px', borderRadius: '6px', fontSize: '14px', background: '#fce7f3', color: '#9d174d' }}>
                  💊{scenarioConflictReport.supplementsChecked.join('、')}
                </span>
              )}
              {scenarioConflictReport.foodsChecked?.length > 0 && (
                <span style={{ padding: '2px 8px', borderRadius: '6px', fontSize: '14px', background: '#dcfce7', color: '#15803d' }}>
                  🍽️{scenarioConflictReport.foodsChecked.join('、')}
                </span>
              )}
            </div>

            {/* 统计 */}
            {scenarioConflictReport.conflicts?.length > 0 && (
              <div style={{ display: 'flex', gap: '8px', marginBottom: '10px' }}>
                {scenarioConflictReport.statistics?.severeCount > 0 && (
                  <span style={{ padding: '4px 10px', borderRadius: '8px', background: '#dc2626', color: 'white', fontSize: '14px' }}>
                    严重×{scenarioConflictReport.statistics.severeCount}
                  </span>
                )}
                {scenarioConflictReport.statistics?.moderateCount > 0 && (
                  <span style={{ padding: '4px 10px', borderRadius: '8px', background: '#ea580c', color: 'white', fontSize: '14px' }}>
                    中度×{scenarioConflictReport.statistics.moderateCount}
                  </span>
                )}
                {scenarioConflictReport.statistics?.mildCount > 0 && (
                  <span style={{ padding: '4px 10px', borderRadius: '8px', background: '#ca8a04', color: 'white', fontSize: '14px' }}>
                    轻微×{scenarioConflictReport.statistics.mildCount}
                  </span>
                )}
              </div>
            )}

            {/* 冲突详情 */}
            {scenarioConflictReport.conflicts?.map((conflict, index) => (
              <div
                key={index}
                className={`conflict-item conflict-level-${conflict.severity?.toLowerCase() || 'mild'}`}
                style={{ marginBottom: '8px', padding: '8px 10px' }}
              >
                <span className={`conflict-badge ${conflict.severity?.toLowerCase() || 'mild'}`}>
                  {conflict.severity === 'SEVERE' && '🔴 严重'}
                  {conflict.severity === 'MODERATE' && '🟡 中度'}
                  {conflict.severity === 'MILD' && '🔵 轻微'}
                  {(!conflict.severity || conflict.severity === 'NONE') && '🟢 安全'}
                </span>
                <div className="drug-connection">
                  <div className="drug-node">{conflict.drugA}</div>
                  <span className="drug-connector">⚡</span>
                  <div className="drug-node">{conflict.drugB}</div>
                </div>
                {conflict.conflictExplanation && (
                  <p className="conflict-explanation-text">{conflict.conflictExplanation}</p>
                )}
                {conflict.riskWarning && (
                  <p className="conflict-explanation-text" style={{
                    color: conflict.severity === 'SEVERE' ? '#dc2626' : conflict.severity === 'MODERATE' ? '#ea580c' : '#856404',
                    fontWeight: 'bold', marginTop: '4px', fontSize: '14px'
                  }}>
                    ⚠️ {conflict.riskWarning}
                  </p>
                )}
                {conflict.alternatives?.length > 0 && (
                  <div style={{ marginTop: '4px' }}>
                    {conflict.alternatives.map((alt, i) => (
                      <p key={i} style={{ fontSize: '14px', color: '#666', marginLeft: '8px' }}>💡 {alt}</p>
                    ))}
                  </div>
                )}
              </div>
            ))}

            {/* 无冲突 */}
            {scenarioConflictReport.conflicts?.length === 0 && (
              <div style={{ textAlign: 'center', padding: '10px' }}>
                <span style={{ fontSize: '32px' }}>🛡️</span>
                <p style={{ fontSize: '14px', fontWeight: 'bold', color: '#16a34a' }}>未发现冲突</p>
              </div>
            )}

            {/* 总体建议 */}
            {scenarioConflictReport.generalAdvice && (
              <div className="warning-box" style={{ marginTop: '10px', background: '#e0f2fe', padding: '8px 10px' }}>
                <p style={{ fontSize: '14px', color: '#075985' }}>💊 {scenarioConflictReport.generalAdvice}</p>
              </div>
            )}

            <button
              className="btn btn-secondary"
              style={{ width: '100%', marginTop: '10px', fontSize: '14px', minHeight: '36px' }}
              onClick={() => { setScenarioConflictReport(null); }}
            >
              🔄 重新检测
            </button>
          </div>
        )}

        {drugList.length === 0 ? (
          <div className="safe-display">
            <span className="shield-icon">📦</span>
            <h3 className="safe-title">药箱为空</h3>
            <p className="safe-subtitle">请先在"药箱管理"中添加药品</p>
            <button
              className="btn btn-primary btn-large"
              style={{ marginTop: '24px' }}
              onClick={() => setActiveTab('drugs')}
            >
              🏠 去添加药品
            </button>
          </div>
        ) : isCheckingConflicts ? (
          <div className="conflict-section">
            <div style={{ textAlign: 'center', padding: '48px' }}>
              <div className="loading-spinner-container" style={{ margin: '0 auto 20px' }}>
                <div className="loading-spinner"></div>
              </div>
              <p style={{ fontSize: '18px', color: 'var(--text-primary)' }}>
                🔍 正在调用AI分析药品冲突，请稍候...
              </p>
              <p style={{ fontSize: '15px', color: 'var(--text-light)', marginTop: '12px' }}>
                系统正在检测 {drugList.length} 种药品之间的相互作用
              </p>
            </div>
          </div>
        ) : conflictError ? (
          <div className="conflict-section">
            <div className="safe-display">
              <span className="shield-icon">❌</span>
              <h3 className="safe-title">检测失败</h3>
              <p className="safe-subtitle">{conflictError}</p>
              <button
                className="btn btn-primary btn-large"
                style={{ marginTop: '24px' }}
                onClick={handleCheckConflicts}
              >
                🔄 重新检测
              </button>
            </div>
          </div>
        ) : conflictReport && conflictReport.conflicts && conflictReport.conflicts.length > 0 ? (
          <div className="conflict-section">
            {/* 统计信息 */}
            <div style={{ 
              display: 'flex', 
              gap: '16px', 
              marginBottom: '24px',
              justifyContent: 'center'
            }}>
              {conflictReport.statistics.severeCount > 0 && (
                <div style={{
                  padding: '12px 20px',
                  background: 'linear-gradient(135deg, #dc2626, #b91c1c)',
                  borderRadius: '12px',
                  color: 'white',
                  textAlign: 'center',
                  boxShadow: '0 4px 12px rgba(220, 38, 38, 0.3)'
                }}>
                  <div style={{ fontSize: '24px', fontWeight: 'bold' }}>{conflictReport.statistics.severeCount}</div>
                  <div style={{ fontSize: '14px' }}>严重冲突</div>
                </div>
              )}
              {conflictReport.statistics.moderateCount > 0 && (
                <div style={{
                  padding: '12px 20px',
                  background: 'linear-gradient(135deg, #ea580c, #c2410c)',
                  borderRadius: '12px',
                  color: 'white',
                  textAlign: 'center',
                  boxShadow: '0 4px 12px rgba(234, 88, 12, 0.3)'
                }}>
                  <div style={{ fontSize: '24px', fontWeight: 'bold' }}>{conflictReport.statistics.moderateCount}</div>
                  <div style={{ fontSize: '14px' }}>中度冲突</div>
                </div>
              )}
              {conflictReport.statistics.mildCount > 0 && (
                <div style={{
                  padding: '12px 20px',
                  background: 'linear-gradient(135deg, #ca8a04, #a16207)',
                  borderRadius: '12px',
                  color: 'white',
                  textAlign: 'center',
                  boxShadow: '0 4px 12px rgba(202, 138, 4, 0.3)'
                }}>
                  <div style={{ fontSize: '24px', fontWeight: 'bold' }}>{conflictReport.statistics.mildCount}</div>
                  <div style={{ fontSize: '14px' }}>轻微注意</div>
                </div>
              )}
            </div>

            {/* 冲突列表 */}
            {conflictReport.conflicts.map((conflict, index) => (
              <div 
                key={index}
                className={`conflict-item conflict-level-${conflict.severity?.toLowerCase() || 'mild'}`}
                style={{ marginBottom: '16px' }}
              >
                <span className={`conflict-badge ${conflict.severity?.toLowerCase() || 'mild'}`}>
                  {conflict.severity === 'SEVERE' && '🔴 严重冲突'}
                  {conflict.severity === 'MODERATE' && '🟡 中等冲突'}
                  {conflict.severity === 'MILD' && '🔵 轻微注意'}
                  {(!conflict.severity || conflict.severity === 'NONE') && '🟢 安全'}
                </span>
                <div className="drug-connection">
                  <div className="drug-node">{conflict.drugA}</div>
                  <span className="drug-connector">⚡</span>
                  <div className="drug-node">{conflict.drugB}</div>
                </div>
                <div className="conflict-explanation">
                  {conflict.conflictExplanation && (
                    <p className="conflict-explanation-text">
                      {conflict.conflictExplanation}
                    </p>
                  )}
                  {conflict.riskWarning && (
                    <p className="conflict-explanation-text" style={{ 
                      color: conflict.severity === 'SEVERE' ? '#dc2626' : 
                             conflict.severity === 'MODERATE' ? '#ea580c' : '#856404',
                      fontWeight: 'bold',
                      marginTop: '8px'
                    }}>
                      ⚠️ {conflict.riskWarning}
                    </p>
                  )}
                  {conflict.alternatives && conflict.alternatives.length > 0 && (
                    <div style={{ marginTop: '12px' }}>
                      <p style={{ fontSize: '14px', fontWeight: 'bold', marginBottom: '8px' }}>💡 建议:</p>
                      {conflict.alternatives.map((alt, altIndex) => (
                        <p key={altIndex} style={{ fontSize: '14px', color: '#666', marginLeft: '12px' }}>
                          • {alt}
                        </p>
                      ))}
                    </div>
                  )}
                </div>
              </div>
            ))}

            {/* 总体建议 */}
            {conflictReport.generalAdvice && (
              <div className="warning-box" style={{ marginTop: '24px', background: '#e0f2fe' }}>
                <h4 className="warning-title" style={{ color: '#0369a1' }}>
                  💊 总体用药建议
                </h4>
                <p className="warning-text" style={{ color: '#075985' }}>
                  {conflictReport.generalAdvice}
                </p>
              </div>
            )}

            <div style={{ display: 'flex', gap: '16px', marginTop: '32px' }}>
              <button 
                className="btn btn-primary btn-large" 
                style={{ flex: 1 }}
                onClick={handleCheckConflicts}
              >
                🔄 重新检测
              </button>
              {conflictReport && conflictReport.conflicts && conflictReport.conflicts.length > 0 && (
                <>
                  <button 
                    className="btn btn-primary btn-large" 
                    style={{ flex: 1 }}
                    onClick={() => handleGenerateReport('screenshot')}
                  >
                    📷 截图报告
                  </button>
                  <button 
                    className="btn btn-primary btn-large" 
                    style={{ flex: 1 }}
                    onClick={() => handleGenerateReport('copy')}
                  >
                    📋 复制文本
                  </button>
                </>
              )}
            </div>
          </div>
        ) : conflictReport && conflictReport.conflicts && conflictReport.conflicts.length === 0 ? (
          <div className="safe-display">
            <span className="shield-icon">🛡️</span>
            <h3 className="safe-title">未发现明显冲突</h3>
            <p className="safe-subtitle">您的用药方案在AI分析后未发现明显冲突</p>
            <p style={{ fontSize: '15px', color: '#666', marginTop: '12px' }}>
              ✅ 检测了 {drugList.length} 种药品，未发现问题
            </p>
          </div>
        ) : (!conflictReport && !isCheckingConflicts && !conflictError && drugList.length > 0) || conflictNeedsRecheck ? (
          <div className="conflict-section">
            <div style={{ textAlign: 'center', padding: '32px' }}>
              {conflictNeedsRecheck ? (
                <>
                  <div style={{ fontSize: '64px', marginBottom: '16px' }}>⚠️</div>
                  <h3 style={{ fontSize: '20px', marginBottom: '12px', color: '#e65100' }}>
                    药品已更新，建议重新检测
                  </h3>
                  <p style={{ fontSize: '15px', color: '#666', marginBottom: '24px' }}>
                    您最近添加了新药品，药箱中共有 {drugList.length} 种药品
                  </p>
                </>
              ) : (
                <>
                  <div style={{ fontSize: '64px', marginBottom: '16px' }}>🔍</div>
                  <h3 style={{ fontSize: '20px', marginBottom: '12px' }}>
                    AI智能冲突检测
                  </h3>
                  <p style={{ fontSize: '15px', color: '#666', marginBottom: '24px' }}>
                    基于DeepSeek大模型，分析您的 {drugList.length} 种药品之间可能存在的相互作用
                  </p>
                </>
              )}
              <button 
                className="btn btn-primary btn-large"
                onClick={handleCheckConflicts}
                style={{ minHeight: '56px', fontSize: '18px' }}
              >
                {conflictNeedsRecheck ? '🔬 重新检测冲突' : ' 开始检测'}
              </button>
            </div>
          </div>
        ) : null}

      </div>
    );
  };

  const renderCalendarTab = () => (
    <div className="card">
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '20px' }}>
        <h2 className="card-title" style={{ marginBottom: 0 }}>
          <span className="card-title-icon"></span>
          {calendarViewMode === 'today' ? '今日用药时间轴' : '一周用药记录'}
        </h2>
        <div style={{ display: 'flex', gap: '8px', alignItems: 'center' }}>
          {/* AI周报显示/隐藏按钮 - 仅在周视图显示 */}
          {calendarViewMode === 'week' && (
            <button
              className="btn"
              onClick={() => {
                setShowWeeklyReport(!showWeeklyReport);
                if (selectedWeekDay) setSelectedWeekDay(null); // 打开AI周报时关闭日详情
              }}
              style={{ 
                minHeight: '40px', 
                fontSize: '16px',
                background: showWeeklyReport ? '#e91e63' : '#ff5722',
                color: 'white',
                border: 'none',
                fontWeight: 'bold',
                boxShadow: '0 4px 12px rgba(233, 30, 99, 0.3)',
                transition: 'all 0.3s ease'
              }}
            >
              {showWeeklyReport ? '📊 隐藏AI周报' : '📊 显示AI周报'}
            </button>
          )}
          <button
            className={`btn ${calendarViewMode === 'today' ? 'btn-primary' : 'btn-secondary'}`}
            onClick={() => handleCalendarViewChange('today')}
          >
            今日
          </button>
          <button
            className={`btn ${calendarViewMode === 'week' ? 'btn-primary' : 'btn-secondary'}`}
            onClick={() => handleCalendarViewChange('week')}
          >
            一周
          </button>
        </div>
      </div>

      {calendarViewMode === 'today' ? renderTodayCalendar() : renderWeekCalendar()}

      {/* AI周报摘要 - 仅在周视图显示 */}
      {calendarViewMode === 'week' && showWeeklyReport && (
        <div style={{ marginTop: '32px', borderTop: '2px solid #e8f4fd', paddingTop: '24px' }}>
          <WeeklyReport compact />
          {/* 截图按钮 - 参考冲突检测模块 */}
          <div style={{ 
            display: 'flex', 
            gap: '16px', 
            marginTop: '20px'
          }}>
            <button
              className="btn btn-primary"
              onClick={async () => {
                // 找到WeeklyReport组件的reportRef并截图
                const reportContent = document.querySelector('.weekly-report-content');
                if (!reportContent) return;
                
                try {
                  showToast('正在生成截图...', 'info');
                  const canvas = await html2canvas(reportContent, {
                    backgroundColor: '#ffffff',
                    scale: 2,
                    useCORS: true,
                    logging: false
                  });
                  
                  const link = document.createElement('a');
                  const dateStr = new Date().toLocaleDateString('zh-CN').replace(/\//g, '-');
                  link.download = `用药周报_${dateStr}.png`;
                  link.href = canvas.toDataURL('image/png');
                  link.click();
                  showToast('截图已保存！', 'success');
                } catch (error) {
                  console.error('截图失败:', error);
                  showToast('截图失败，请稍后重试', 'error');
                }
              }}
              style={{
                flex: 1,
                background: '#2196F3',
                color: 'white',
                border: 'none',
                padding: '16px 32px',
                fontSize: '18px',
                fontWeight: 'bold',
                borderRadius: '12px',
                cursor: 'pointer',
                boxShadow: '0 6px 16px rgba(33, 150, 243, 0.4)',
                transition: 'all 0.3s ease',
                minHeight: '52px'
              }}
            >
               📷 截图报告
            </button>
            <button
              className="btn btn-secondary"
              onClick={async () => {
                // 获取AI总结文本并复制
                try {
                  const { data } = await authFetch(`/api/weekly-report/latest`);
                  
                  if (data.code === 200 && data.data?.fullReportText) {
                    await navigator.clipboard.writeText(data.data.fullReportText);
                    showToast('报告已复制到剪贴板！', 'success');
                  } else {
                    showToast('复制失败', 'error');
                  }
                } catch (error) {
                  console.error('复制失败:', error);
                  showToast('复制失败，请稍后重试', 'error');
                }
              }}
              style={{
                flex: 1,
                background: '#FF9800',
                color: 'white',
                border: 'none',
                padding: '16px 32px',
                fontSize: '18px',
                fontWeight: 'bold',
                borderRadius: '12px',
                cursor: 'pointer',
                boxShadow: '0 6px 16px rgba(255, 152, 0, 0.4)',
                transition: 'all 0.3s ease',
                minHeight: '52px'
              }}
            >
               📋 复制文本
            </button>
          </div>
        </div>
      )}
    </div>
  );

  const renderTodayCalendar = () => {
    // 一条轴装两件事：药箱生成的服药计划 + 老人自己定的定时提醒（见 todayTimeline）
    const timeline = todayTimeline(calendarPlans, todayReminders);

    if (isLoadingCalendar && timeline.length === 0) {
      return (
        <div style={{ textAlign: 'center', padding: '48px', color: 'var(--text-light)' }}>
          <div className="loading-spinner-container" style={{ margin: '0 auto 20px' }}>
            <div className="loading-spinner"></div>
          </div>
          <p style={{ fontSize: '18px' }}>正在从家庭药箱生成用药计划...</p>
        </div>
      );
    }

    // 两份都空才算"今天没事"：只有服药计划空、定时提醒有，那也得把时间轴画出来
    if (timeline.length === 0) {
      return (
        <div style={{ textAlign: 'center', padding: '48px', color: 'var(--text-light)' }}>
          <div style={{ fontSize: '48px', marginBottom: '16px' }}>📋</div>
          <p style={{ fontSize: '22px', marginBottom: '12px' }}>今天暂时没有要吃的药</p>
          <p style={{ fontSize: '16px', marginTop: '12px' }}>可以在"药箱管理"里添加药品，或者对我说一句「一小时后提醒我吃药」</p>
          <button
            className="btn btn-primary btn-large"
            style={{ marginTop: '24px' }}
            onClick={() => setActiveTab('drugs')}
          >
            🏠 去添加药品
          </button>
        </div>
      );
    }

    return (
      <div className="timeline-container">
        <div className="timeline-line"></div>
        {timeline.map((row) => (
          <div
            key={row.id}
            className={`timeline-item ${row.taken ? 'taken' : row.lateTaken ? 'late_taken' : row.missed ? 'missed' : 'pending'}`}
          >
            <div className="timeline-header">
              <div className="timeline-time">
                {row.time}
                <span className="timeline-period">（{row.period}）</span>
              </div>
            </div>

            {row.kind === 'reminder' ? (
              <>
                <p className="timeline-drug">
                  🔔 {row.drug}
                  {row.daily ? <span className="timeline-period">（{repeatLabel(row)}）</span> : ''}
                </p>
                <div className="timeline-status">
                  {row.taken ? (
                    <span className="status-taken">✓ 已完成</span>
                  ) : (
                    <>
                      {/* 超时那一档（后端 stage=notify_family，即 T+15 之后）写「未完成」而不是「待提醒」：
                          字面上"待提醒"像是系统还没叫他，可他其实已经错过一次了（少爷 2026-09-23 定）。
                          用药那侧同一件事叫「漏服」，提醒这侧叫「未完成」——「复诊」「喝水」不是药，
                          说成漏服会让他以为自己漏吃了什么 */}
                      <span className={row.overdue ? 'status-missed' : 'status-pending'}>
                        {row.overdue ? '⏳ 未完成' : '🔔 待提醒'}
                      </span>
                      {row.recordable ? (
                        /* 和到点窗点了「我完成了」走同一条接口、同一个处理函数：
                            两处各写一遍的话，一边记一边不记，老人会以为系统把他做的弄丢了 */
                        <button
                          className="btn btn-success btn-ripple"
                          onClick={() => handleDueDoneReminder(row)}
                          style={{ minHeight: '52px' }}
                          disabled={dueBusyKey === row.key || !row.reminderId}
                        >
                          <span className="btn-text">✓ 我完成了</span>
                        </button>
                      ) : row.medicationKind && row.overdue ? (
                        /* 吃药的提醒<b>过了这顿</b>：这一行不再给按钮（后端 markDone 同样会拒）——
                            那一刻这顿已经走了补服那条路，归家属确认。
                            这里也不写"几点之后能记"：窗口已经关了，报一个时刻
                            他会以为等到那个点还能记 */
                        <p className="timeline-wait">{PAST_DOSE_REPLY}</p>
                      ) : (
                        /* 还没到 T-10：按钮直接不给点（后端语音那条路同样拦着，见 DoseTimeline）。
                            这里刻意不画一个灰按钮了事 —— 老人按了没反应会以为系统坏了，越按越急；
                            给一行字告诉他"几点之后就能记"，比死按钮强 */
                        <p className="timeline-wait">
                          {row.recordableFrom} 后就能记了
                        </p>
                      )}
                    </>
                  )}
                </div>
              </>
            ) : (
              <>
                <p className="timeline-drug">💊 {row.drug}{row.boxDrugName ? `（${row.boxDrugName}）` : ''}</p>
                {row.dosage && (
                  <p className="timeline-dosage" style={{ fontSize: '14px', color: 'var(--text-light)', marginLeft: '8px' }}>
                    用量：{row.dosage}
                  </p>
                )}
                <div className="timeline-status">
                  {row.taken ? (
                    <>
                      <span className="status-taken">✓ 已吃</span>
                      <button
                        className="btn btn-secondary btn-undo"
                        onClick={() => undoMarkAsTaken(row.id)}
                        style={{ marginTop: '12px' }}
                      >
                        ↩️ 撤销
                      </button>
                    </>
                  ) : row.lateTaken ? (
                    <>
                      {/* 家属已经替他把这笔记上了 —— 只读，不给任何按钮 */}
                      <span className="status-late">✓ 已补服</span>
                      <span className="status-late-sub">（家属确认）</span>
                    </>
                  ) : row.missed ? (
                    <>
                      <span className="status-missed">⏰ 漏服</span>
                      <div className="reminder-suggestion">
                        <p className="reminder-suggestion-text">
                          {/* 换上的这句是少爷 2026-09-24 的定稿（原来是「⏱️ 现在可以补服，但下次请按时服药哦」）——
                              原句在**邀请他去补服**，而这一顿已经不许他自己记了：
                              一句话许诺、按钮却按不动，比不写还让他慌 */}
                          {PAST_DOSE_REPLY}
                        </p>
                      </div>
                      {/* 漏服这一行**不再画「我吃了」按钮**（少爷 2026-09-24 定稿：
                          "日历漏服行不画这个按钮"）。
                          演进：这一行原先是"有字没按钮"（2026-09-23 补上一颗按钮，
                          好让刚吃过药的老人能告诉系统一声）；2026-09-24 起了 T+15 闸门之后，
                          后端 executeConfirmAction 会拒，那颗按钮实测变成**点不动的灰按钮**——
                          灰按钮比没有按钮更坏：老人按了没反应，会以为系统坏了，越按越急。
                          所以照提醒行那一档的做法，只留一行字（上面那句定稿话术）。
                          ⚠️ 后端那条闸门照旧（MedicationReminderJudge / recordableDoseNow）：
                          这里拿掉的只是"看得见的那颗按钮"，老人端过了这顿仍然记不进去。 */}
                    </>
                  ) : (
                    <>
                      <span className="status-pending">🔔 待吃</span>
                      {/* 到点前 10 分钟之前一律不可点（判据与后端 DoseTimeline.recordableNow 同一组数字）：
                          不禁的话，老人早上就能把晚上那顿的「我吃了」点掉，
                          家属那边看到的是"他吃了"，而药还在盒子里 */}
                      <button
                        className={`btn btn-success btn-ripple taken-confirmed ${takenButtons[row.id] ? 'confirmed' : ''}`}
                        onClick={(e) => markAsTaken(row.id, e)}
                        style={{ minHeight: '52px' }}
                        disabled={!row.planId || !row.recordable}
                        title={row.planId ? '' : '该计划为自动生成，暂无法标记'}
                      >
                        <span className="btn-text">✓ 我吃了</span>
                      </button>
                      {!row.recordable && row.recordableFrom ? (
                        <p className="timeline-wait">{row.recordableFrom} 后就能记了</p>
                      ) : null}
                    </>
                  )}
                </div>
              </>
            )}
          </div>
        ))}
      </div>
    );
  };

  // 周视图辅助：把任意日期归一成 YYYY-MM-DD 字符串（本地时区）
  const toDateKey = (d) => {
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${y}-${m}-${day}`;
  };

  // 周视图辅助：归一化后端 status
  // MedicationPlan.status 写的是 "completed"/"cancelled"；
  // MedicationLog.status 写的是 "taken"/"skipped"；
  // 周视图走的是前者，这里统一映射到 UI 关心的语义。
  const normalizeWeekStatus = (raw) => {
    const s = (raw || '').toLowerCase();
    if (s === 'taken' || s === 'completed') return 'taken';
    if (s === 'skipped' || s === 'cancelled') return 'skipped';
    if (s === 'missed' || s === 'deleted') return 'missed';
    // 补服：老人晚吃了、家属确认了 —— 不是按时，也不该一直显示成漏服
    if (s === 'late_taken') return 'late_taken';
    return 'pending';
  };

  // 周视图辅助：根据 day.date 与今天的相对位置返回 'past' | 'today' | 'future'
  const getDayPhase = (dateStr) => {
    const todayKey = toDateKey(new Date());
    if (dateStr === todayKey) return 'today';
    return dateStr < todayKey ? 'past' : 'future';
  };

  // 周视图辅助：状态点颜色映射
  const getStatusDotClass = (rawStatus) => {
    const s = normalizeWeekStatus(rawStatus);
    if (s === 'taken') return 'dot-taken';
    if (s === 'missed') return 'dot-missed';
    if (s === 'late_taken') return 'dot-late';
    if (s === 'skipped') return 'dot-skipped';
    return 'dot-pending';
  };

  // 周视图辅助：**提醒线**的状态点。
  // 后端的提醒结果码只有三个（done/missed/pending，见 ReminderRecordItemDTO），
  // 与日历线那套码不是一回事，所以单列一个映射 —— 拿 normalizeWeekStatus 去套
  // 会把 "done" 当成未知码落到「待吃」上，明明是完成的那次却画成灰点。
  const getReminderDotClass = (status) => {
    if (status === 'done') return 'dot-taken';
    if (status === 'missed') return 'dot-missed';
    return 'dot-pending';
  };

  const renderWeekCalendar = () => {
    // 首次加载且没数据：保留 loading
    if (isLoadingCalendar && (!weeklyMedicationData || weeklyMedicationData.dailyRecords.length === 0)) {
      return (
        <div style={{ textAlign: 'center', padding: '48px', color: 'var(--text-light)' }}>
          <div className="loading-spinner-container" style={{ margin: '0 auto 20px' }}>
            <div className="loading-spinner"></div>
          </div>
          <p style={{ fontSize: '18px' }}>正在加载一周用药记录...</p>
        </div>
      );
    }

    // 没有任何 7 天数据：空态
    if (!weeklyMedicationData || weeklyMedicationData.dailyRecords.length === 0) {
      return (
        <div style={{ textAlign: 'center', padding: '48px', color: 'var(--text-light)' }}>
          <div style={{ fontSize: '48px', marginBottom: '16px' }}>📋</div>
          <p style={{ fontSize: '22px', marginBottom: '12px' }}>一周内暂无用药记录</p>
          <p style={{ fontSize: '16px', marginTop: '12px' }}>请先在"药箱管理"中添加需要服用的药品</p>
          <button
            className="btn btn-primary btn-large"
            style={{ marginTop: '24px' }}
            onClick={() => setActiveTab('drugs')}
          >
            🏠 去添加药品
          </button>
        </div>
      );
    }

    // 取选中的那一天（两条线各取各的）
    const selectedDay = selectedWeekDay
      ? weeklyMedicationData.dailyRecords.find(d => d.date === selectedWeekDay)
      : null;
    const selectedReminderDay = selectedWeekDay
      ? (weeklyMedicationData.dailyReminders || []).find(d => d.date === selectedWeekDay)
      : null;

    // 两组完成率**一律用后端算好的数**（少爷 2026-09-25 方案 §六 C）。
    // 从前这两个数是前端数数组长度数出来的：软删掉的顿照样占着分母（实测 active=7 / deleted=3
    // 时界面显示「共 10 项」），而且"下次再多一条线一定再错一次"。
    // 后端算的分母只含"结算过"的那几顿 / 那几次，所以这个率不会随一天里的时刻自己变。
    const calendarStats = weeklyMedicationData.calendarStats || {};
    const reminderStats = weeklyMedicationData.reminderStats || {};
    const weekTotal = calendarStats.totalCount || 0;
    const weekTaken = calendarStats.doneCount || 0;
    const weekRate = Math.round(calendarStats.completionRate || 0);
    const reminderTotal = reminderStats.totalCount || 0;
    const reminderDone = reminderStats.doneCount || 0;
    const reminderRate = Math.round(reminderStats.completionRate || 0);
    const reminderDays = weeklyMedicationData.dailyReminders || [];

    return (
      <div className="week-view">
        {/* 一周总览：两条线各一个环（少爷 2026-09-25 方案 §六 A）——
            提醒线不只是"老人自己的嘱托"，医生开的「一包混搭药」进不了药箱、只能走它，
            所以它跟日历线**并排**摆，不分轻重、更不能并掉。 */}
        <div style={{ display: 'flex', gap: '16px', flexWrap: 'wrap', marginBottom: '20px' }}>
          <div className="week-summary" style={{ flex: '1 1 300px', marginBottom: 0 }}>
            <div className="week-summary__ring">
              <svg viewBox="0 0 36 36" className="week-summary__svg">
                <path
                  className="week-summary__ring-bg"
                  d="M18 2.0845 a 15.9155 15.9155 0 0 1 0 31.831 a 15.9155 15.9155 0 0 1 0 -31.831"
                />
                <path
                  className="week-summary__ring-fill"
                  strokeDasharray={`${weekRate}, 100`}
                  d="M18 2.0845 a 15.9155 15.9155 0 0 1 0 31.831 a 15.9155 15.9155 0 0 1 0 -31.831"
                />
              </svg>
              <span className="week-summary__percent">{weekRate}%</span>
            </div>
            <div className="week-summary__info">
              <div className="week-summary__label">📅 用药日历</div>
              <div className="week-summary__detail">
                已服 <strong>{weekTaken}</strong> 顿 / 共 <strong>{weekTotal}</strong> 顿
              </div>
            </div>
          </div>

          <div className="week-summary" style={{ flex: '1 1 300px', marginBottom: 0 }}>
            <div className="week-summary__ring">
              <svg viewBox="0 0 36 36" className="week-summary__svg">
                <path
                  className="week-summary__ring-bg"
                  d="M18 2.0845 a 15.9155 15.9155 0 0 1 0 31.831 a 15.9155 15.9155 0 0 1 0 -31.831"
                />
                <path
                  className="week-summary__ring-fill"
                  strokeDasharray={`${reminderRate}, 100`}
                  d="M18 2.0845 a 15.9155 15.9155 0 0 1 0 31.831 a 15.9155 15.9155 0 0 1 0 -31.831"
                />
              </svg>
              <span className="week-summary__percent">{reminderRate}%</span>
            </div>
            <div className="week-summary__info">
              <div className="week-summary__label">⏰ 用药提醒</div>
              <div className="week-summary__detail">
                完成 <strong>{reminderDone}</strong> 次 / 共 <strong>{reminderTotal}</strong> 次
              </div>
            </div>
          </div>
        </div>

        <div className="week-section-label" style={{ fontWeight: 600, marginBottom: '10px' }}>
          📅 用药日历
        </div>

        {/* 7 格日历 */}
        <div className="week-grid" role="grid">
          {weeklyMedicationData.dailyRecords.map((day) => {
            const phase = getDayPhase(day.date);
            const isToday = phase === 'today';
            const isSelected = selectedWeekDay === day.date;
            const items = day.items || [];
            // 每格的 x/y 用**后端下发的当日统计**（与周总览同一把尺子）。
            // 上一版是前端按「软删不计」自己数出来的，于是总览说一套、7 格加起来又一套。
            const countedItems = items.filter(i => i.deleted !== true);
            const itemCount = countedItems.length;
            const dayStats = day.stats || {};
            const total = dayStats.totalCount || 0;
            const taken = dayStats.doneCount || 0;
            const weekday = ['日', '一', '二', '三', '四', '五', '六'][new Date(day.date).getDay()];
            const dayNum = new Date(day.date).getDate();
            // 状态点：最多 5 个，超出折叠为 +N
            // 与数字同口径（软删不计）——否则会出现「—  / 无」旁边还画着几个点的自相矛盾
            const dots = countedItems.slice(0, 5);
            const overflow = countedItems.length - dots.length;
            const allTaken = total > 0 && taken === total;

            return (
              <button
                key={day.date}
                type="button"
                aria-pressed={isSelected}
                aria-label={`${formatDate(day.date)}，共 ${itemCount} 项，已按时 ${taken} 顿`}
                className={[
                  'week-day-cell',
                  isToday ? 'is-today' : '',
                  isSelected ? 'is-selected' : '',
                  phase === 'past' ? 'is-past' : '',
                  phase === 'future' ? 'is-future' : '',
                  itemCount === 0 ? 'is-empty' : ''
                ].filter(Boolean).join(' ')}
                onClick={() => {
                  handleWeekDayToggle(day.date);
                  if (showWeeklyReport) setShowWeeklyReport(false); // 打开日详情时关闭AI周报
                }}
              >
                <div className="week-day-cell__weekday">周{weekday}</div>
                <div className="week-day-cell__num">{dayNum}</div>
                {/* 还没到点的那些不写进分子分母（后端就是这么算的），这格于是显示「待吃」——
                    写「0/0」会让老人以为今天没有药 */}
                <div className={`week-day-cell__completion ${allTaken ? 'is-all-taken' : ''}`}>
                  {itemCount === 0 ? '—' : total === 0 ? '待吃' : `${taken}/${total}`}
                </div>
                <div className="week-day-cell__dots" aria-hidden="true">
                  {itemCount === 0 ? <span className="week-day-cell__empty">无</span> : (
                    <>
                      {dots.map((item, idx) => (
                        <span key={`${item.planId}_${idx}`} className={`week-dot ${getStatusDotClass(item.status)}`} />
                      ))}
                      {overflow > 0 && <span className="week-dot-overflow">+{overflow}</span>}
                    </>
                  )}
                </div>
                <div className="week-day-cell__count">{itemCount === 0 ? '无计划' : `${itemCount} 项`}</div>
              </button>
            );
          })}
        </div>

        {/* 【用药提醒】第二行日期条（少爷 2026-09-25 方案 §六 A）。
            从前一周记录里**根本没有这一行**，而医生开的「一包混搭药」进不了药箱、
            只能靠提醒记 —— 那部分就成了这张表上的一个洞。 */}
        <div className="week-section-label" style={{ fontWeight: 600, margin: '20px 0 10px' }}>
          ⏰ 用药提醒
        </div>
        <div className="week-grid" role="grid">
          {reminderDays.map((day) => {
            const items = day.items || [];
            const dayStats = day.stats || {};
            const settled = dayStats.totalCount || 0;
            const doneCount = dayStats.doneCount || 0;
            const phase = getDayPhase(day.date);
            const isToday = phase === 'today';
            const isSelected = selectedWeekDay === day.date;
            const weekday = ['日', '一', '二', '三', '四', '五', '六'][new Date(day.date).getDay()];
            const dayNum = new Date(day.date).getDate();
            const dots = items.slice(0, 5);
            const overflow = items.length - dots.length;
            const allDone = settled > 0 && doneCount === settled;

            return (
              <button
                key={`reminder_${day.date}`}
                type="button"
                aria-pressed={isSelected}
                aria-label={`${formatDate(day.date)}，提醒 ${items.length} 次，完成 ${doneCount} 次`}
                className={[
                  'week-day-cell',
                  isToday ? 'is-today' : '',
                  isSelected ? 'is-selected' : '',
                  phase === 'past' ? 'is-past' : '',
                  phase === 'future' ? 'is-future' : '',
                  items.length === 0 ? 'is-empty' : ''
                ].filter(Boolean).join(' ')}
                onClick={() => {
                  handleWeekDayToggle(day.date);
                  if (showWeeklyReport) setShowWeeklyReport(false);
                }}
              >
                <div className="week-day-cell__weekday">周{weekday}</div>
                <div className="week-day-cell__num">{dayNum}</div>
                {/* 还没到点的那几次不进分子分母，「进行中」这个说法与后端下发的
                    statusLabel 是同一个词，别再另造一个 */}
                <div className={`week-day-cell__completion ${allDone ? 'is-all-taken' : ''}`}>
                  {items.length === 0 ? '—' : settled === 0 ? '进行中' : `${doneCount}/${settled}`}
                </div>
                <div className="week-day-cell__dots" aria-hidden="true">
                  {items.length === 0 ? <span className="week-day-cell__empty">无</span> : (
                    <>
                      {dots.map((item, idx) => (
                        <span
                          key={`${item.reminderId}_${idx}`}
                          className={`week-dot ${getReminderDotClass(item.status)}`}
                        />
                      ))}
                      {overflow > 0 && <span className="week-dot-overflow">+{overflow}</span>}
                    </>
                  )}
                </div>
                <div className="week-day-cell__count">{items.length === 0 ? '无提醒' : `${items.length} 次`}</div>
              </button>
            );
          })}
        </div>

        {/* 就地下钻的日详情 */}
        {selectedDay && (
          <div className="week-day-detail" role="region" aria-label={`${formatDate(selectedDay.date)}用药详情`}>
            <div className="week-day-detail__header">
              <div className="week-day-detail__title">
                <span className="week-day-detail__date">{formatDate(selectedDay.date)}</span>
                <span className="week-day-detail__phase">
                  {getDayPhase(selectedDay.date) === 'today' && '今天'}
                  {getDayPhase(selectedDay.date) === 'past' && '已过'}
                  {getDayPhase(selectedDay.date) === 'future' && '未来'}
                </span>
              </div>
              <button
                type="button"
                className="week-day-detail__close"
                aria-label="收起"
                onClick={() => setSelectedWeekDay(null)}
              >
                收起 ✕
              </button>
            </div>

            {selectedDay.items.length === 0 ? (
              <p className="week-day-detail__empty">这一天没有用药计划</p>
            ) : (
              <div className="timeline-container">
                <div className="timeline-line"></div>
                {selectedDay.items.map((item, index) => {
                  const phase = getDayPhase(selectedDay.date);
                  const ns = normalizeWeekStatus(item.status);
                  const isTaken = ns === 'taken';
                  const isMissed = ns === 'missed';
                  const isLateTaken = ns === 'late_taken';
                  const isSkipped = ns === 'skipped';
                  // 软删除的药：补打/撤销一律禁用
                  const isDeleted = item.deleted === true;
                  // 今天这一格也要看时刻，不能只禁"未来那几天"：
                  // 早上打开一周视图、点开今天，晚上那顿的药同样摆着一个能按的"我吃了"——
                  // 这与时间轴上那个按钮是同一笔账，两个入口只拦一个等于没拦（少爷 2026-09-23）
                  const at = minutesOfClock(getTimeBySlot(item.timeSlot));
                  const nowMin = nowInMinutes();
                  // 窗口是一段，两头都要卡（少爷 2026-09-24 加的上界）：
                  // 只卡下界的话，晚上打开这一格，早上那顿早已过了的还能点"我吃了"——
                  // 那就是老人自己补服，正是这一轮要拿掉的东西
                  const tooEarly = phase === 'today' && at != null
                    && nowMin < at - RECORDABLE_BEFORE_MINUTES;
                  const tooLate = phase === 'today' && at != null
                    && nowMin >= at + OVERDUE_AFTER_MINUTES;
                  // ⚠️ 过去日期一律不给记（少爷 2026-09-25，缺陷 2）：
                  // 后端早就挡着（实测对 9-24 的漏服行 `PUT /plan/{id}/action` 回
                  // 400「这顿药已经过了时候啦，请和家属确定」），前端却还摆一个「⏰ 补打」按钮 ——
                  // 那是让老人点下去再被拒。**干脆不渲染按钮**（比"禁用"更干净：
                  // 一个灰着不动的按钮一样会让他反复去点），只留一句定稿话术。
                  // 只有「今天」才可能给按钮；今天内部再按窗口两头卡（tooEarly / tooLate）。
                  const confirmDisabled = !item.planId || isDeleted || tooEarly || tooLate;
                  const confirmLabel = '✓ 我吃了';
                  const showConfirm = !isTaken && !isSkipped && phase === 'today';
                  const confirmTitle = isDeleted
                    ? '该药品已从药箱移除，无法记录'
                    : tooEarly
                      ? `${clockFromMinutes(at - RECORDABLE_BEFORE_MINUTES)} 后才能记录`
                      : tooLate
                        ? '这一顿已过了记录时间，由家属确认补服'
                        : '我吃了';

                  return (
                    <div
                      key={`${item.planId}_${index}`}
                      className={`timeline-item ${isTaken ? 'taken' : isLateTaken ? 'late_taken' : isMissed ? 'missed' : isSkipped ? 'skipped' : 'pending'}`}
                      style={item.deleted ? { opacity: 0.7 } : {}}
                    >
                      <div className="timeline-header">
                        <div className="timeline-time">
                          {getTimeBySlot(item.timeSlot)}
                          <span className="timeline-period">（{item.timeSlotLabel}）</span>
                        </div>
                        {item.deleted && (
                          <span style={{ fontSize: '12px', color: '#999', marginLeft: '8px' }}>（已删除）</span>
                        )}
                      </div>
                      <p className="timeline-drug">💊 {item.drugName}{item.boxDrugName ? `（${item.boxDrugName}）` : ''}</p>
                      {item.dosageAtTime && (
                        <p className="timeline-dosage" style={{ fontSize: '14px', color: 'var(--text-light)', marginLeft: '8px' }}>
                          用量：{item.dosageAtTime}
                        </p>
                      )}
                      <div className="timeline-status">
                        {isLateTaken ? (
                          <>
                            {/* 家属已经替他把这笔记上了 —— 只读。
                                刻意**不给撤销按钮**：补服是终态，撤销是一条新链路
                                （谁有权限撤、撤完库存还不还、这个标记怎么消失），
                                而要解决的是一个几乎不会发生的误触。 */}
                            <span className="status-late">✓ 已补服</span>
                            <span className="status-late-sub">（家属确认）</span>
                          </>
                        ) : isTaken ? (
                          <>
                            <span className="status-taken">✓ 已吃</span>
                            <button
                              className="btn btn-secondary btn-undo"
                              style={{ marginTop: '12px' }}
                              onClick={() => handleWeekItemUndo(selectedDay.date, item)}
                              disabled={!item.planId}
                              title="撤销这次服药记录"
                            >
                              ↩️ 撤销
                            </button>
                          </>
                        ) : isSkipped ? (
                          <span className="status-missed">➖ 已跳过</span>
                        ) : (
                          <>
                            <span className={isMissed ? 'status-missed' : 'status-pending'}>
                              {isMissed ? '⏰ 漏服' : '🔔 待吃'}
                            </span>
                            {showConfirm && (
                              <button
                                className="btn btn-success btn-ripple"
                                style={{ minHeight: '52px' }}
                                onClick={() => handleWeekItemConfirm(selectedDay.date, item)}
                                disabled={confirmDisabled}
                                title={confirmTitle}
                              >
                                <span className="btn-text">{confirmLabel}</span>
                              </button>
                            )}
                            {isDeleted && (
                              <span className="week-day-detail__hint week-day-detail__hint--danger">
                                该药品已从药箱移除
                              </span>
                            )}
                            {tooEarly && (
                              <span className="week-day-detail__hint">
                                {clockFromMinutes(at - RECORDABLE_BEFORE_MINUTES)} 后才能记录
                              </span>
                            )}
                            {tooLate && (
                              <span className="week-day-detail__hint">
                                已过记录时间，由家属确认补服
                              </span>
                            )}
                            {/* 过去日期统一一句定稿话术（与今天过窗那句一字不差）：
                                不再许诺"可补打" —— 后端不受理，前端也不该引他去点 */}
                            {!isDeleted && phase === 'past' && (
                              <span className="week-day-detail__hint">已过记录时间，由家属确认补服</span>
                            )}
                          </>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {/* 这一天的提醒：接在日历那几顿后面（方案 §六 A「点开某一天：先用药日历那几顿，
                再用药提醒那几条」）。提醒**只读、不摆按钮** —— 提醒线的完成只由老人自己点
                （或到点超时判漏），这里摆个按钮等于给他第二条销账的路。
                状态词直接用后端下发的 statusLabel，前端不另造一套说法。 */}
            {selectedReminderDay && (selectedReminderDay.items || []).length > 0 && (
              <div style={{ marginTop: '20px' }}>
                <div className="week-day-detail__title" style={{ marginBottom: '10px' }}>⏰ 用药提醒</div>
                {selectedReminderDay.items.map((item, index) => (
                  <div
                    key={`${item.reminderId}_${index}`}
                    className={`timeline-item ${item.status === 'done' ? 'taken' : item.status === 'missed' ? 'missed' : 'pending'}`}
                    style={{ marginBottom: '10px' }}
                  >
                    <div className="timeline-header">
                      <div className="timeline-time">
                        {item.dueTime}
                        <span className="timeline-period">（提醒）</span>
                      </div>
                    </div>
                    <p className="timeline-drug">
                      ⏰ {item.content}{item.drugName ? `（${item.drugName}）` : ''}
                    </p>
                    <div className="timeline-status">
                      <span
                        className={
                          item.status === 'done'
                            ? 'status-taken'
                            : item.status === 'missed'
                              ? 'status-missed'
                              : 'status-pending'
                        }
                      >
                        {item.statusLabel}
                      </span>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        )}
      </div>
    );
  };

  const formatDate = (dateStr) => {
    const date = new Date(dateStr);
    const today = new Date();
    today.setHours(0, 0, 0, 0);
    const yesterday = new Date(today);
    yesterday.setDate(yesterday.getDate() - 1);

    if (date.toDateString() === today.toDateString()) {
      return '今天';
    } else if (date.toDateString() === yesterday.toDateString()) {
      return '昨天';
    } else {
      return `${date.getMonth() + 1}月${date.getDate()}日 ${['日', '一', '二', '三', '四', '五', '六'][date.getDay()]}`;
    }
  };

  const handleSearchDrugs = async (keyword) => {
    setSearchQuery(keyword);
    
    // 如果搜索框为空，显示完整列表
    if (!keyword.trim()) {
      setFilteredDrugList([]);
      return;
    }
    
    try {
      setIsSearching(true);
      const { response, data } = await authFetch(`/api/v1/box/search?keyword=${encodeURIComponent(keyword)}&status=active`);
      
      
      if (response.ok && data.code === 200) {
        // 转换后端数据格式为前端需要的格式
        const drugs = data.data.map(item => ({
          boxItemId: item.boxItemId,
          drugId: item.drugId,
          name: item.drugName,
          spec: item.specification,
          dosage: item.dosage,
          frequency: item.frequency,
          startDate: item.startDate,
          endDate: item.endDate,
          expiryDate: item.expiryDate,
          totalQuantity: item.totalQuantity,
          remaining: item.remainingQuantity || item.totalQuantity,
          note: item.note,
          status: item.status,
          createdAt: item.createdAt
        }));
        setFilteredDrugList(drugs);
      } else {
        console.error('搜索失败:', data.message);
        setFilteredDrugList([]);
      }
    } catch (err) {
      console.error('搜索异常:', err);
      setFilteredDrugList([]);
    } finally {
      setIsSearching(false);
    }
  };

  const renderDrugsTab = () => {
    return (
      <DrugManagementTab
        drugList={drugList}
        searchQuery={searchQuery}
        isSearching={isSearching}
        filteredDrugList={filteredDrugList}
        calendarPlans={calendarPlans}
        onSearch={handleSearchDrugs}
        onAddDrug={() => setShowAddDrugModal(true)}
        onOpenDrugDetail={handleOpenDrugDetail}
        onOpenAddToPlanModal={handleOpenAddToPlanModal}
        onDiscardDrug={handleDiscardDrugFromCard}
        onDeleteDrug={handleDeleteDrug}
        onReloadDrugList={() => loadMedicineBoxList(user?.userId)}
        user={user}
      />
    );
  };

  // 开发者监控页（/system）：独立成页、不进老人端 8 个页签、也不需要先登录。
  // 必须在这个位置提前返回 —— App 下面第一关就是 AuthGate，
  // 放在它后面等于要求开发者先拿一个老人账号登进来，那这页就没法在出事时用了。
  if (SYS_MONITOR_PATH.test(window.location.pathname)) {
    return <SystemMonitor />;
  }

  return (
    <>
      {/* 百度TTS音频播放器 */}
      <audio ref={audioRef} style={{ display: 'none' }} />
      <audio ref={followUpAudioRef} style={{ display: 'none' }} />

      <div className="watermark-bg"></div>
      {!isLoggedIn ? (
        <AuthGate
          mode={loginMode}
          showRegister={showRegister}
          registerSuccess={registerSuccess}
          onLogin={handleLogin}
          onRegister={handleRegister}
          onShowRegister={() => {
            setRegisterSuccess('');
            setShowRegister(true);
          }}
          onSwitchToGuardian={() => {
            setRegisterSuccess('');
            setLoginMode('guardian');
          }}
          onSwitchToElder={() => {
            setRegisterSuccess('');
            setLoginMode('elder');
          }}
        />
      ) : loginMode === 'guardian' ? (
        <GuardianApp
          user={user}
          onLogout={() => {
            setUser(null);
            setIsLoggedIn(false);
            setLoginMode('elder');
          }}
        />
      ) : user?.role === 'family' ? (
        <GuardianApp user={user} onLogout={() => { setUser(null); setIsLoggedIn(false); clearAuth(); }} />
      ) : (
        <div className="app-container">
          {renderHeader()}

          <div className="main-content">
            <div className="nav-tabs">
              <button className={`nav-tab ${activeTab === 'home' ? 'active' : ''}`} onClick={() => setActiveTab('home')}>
                🏠 首页
              </button>
              <button className={`nav-tab ${activeTab === 'upload' ? 'active' : ''}`} onClick={() => setActiveTab('upload')}>
                📷 识别药品
              </button>
              <button className={`nav-tab ${activeTab === 'explanation' ? 'active' : ''}`} onClick={() => setActiveTab('explanation')}>
                📖 用药说明
              </button>
              <button className={`nav-tab ${activeTab === 'conflict' ? 'active' : ''}`} onClick={() => setActiveTab('conflict')}>
                ⚠️ 冲突检测
              </button>
              <button className={`nav-tab ${activeTab === 'calendar' ? 'active' : ''}`} onClick={() => setActiveTab('calendar')}>
                📅 用药日历
              </button>
              {/* 健康记录紧挨着用药日历：日历答"我该吃什么药"，这页答"我吃完药身体怎么样"，
                  两件事挨着看，老人顺着往右点就行 */}
              <button className={`nav-tab ${activeTab === 'health' ? 'active' : ''}`} onClick={() => setActiveTab('health')}>
                🩺 健康记录
              </button>
              <button className={`nav-tab ${activeTab === 'drugs' ? 'active' : ''}`} onClick={() => setActiveTab('drugs')}>
                🏠 药箱管理
              </button>
              <button className={`nav-tab ${activeTab === 'emergency' ? 'active' : ''}`} onClick={() => setActiveTab('emergency')}>
                🚨 紧急助手
              </button>
            </div>

            <div key={activeTab} className="tab-page">
            {activeTab === 'home' && renderHomeTab()}
            {activeTab === 'upload' && renderUploadTab()}
            {activeTab === 'recognition' && renderRecognitionTab()}
            {activeTab === 'explanation' && renderExplanationTab()}
            {activeTab === 'conflict' && renderConflictTab()}
            {activeTab === 'calendar' && renderCalendarTab()}
            {activeTab === 'health' && <HealthRecordTab />}
            {activeTab === 'drugs' && renderDrugsTab()}
            {activeTab === 'emergency' && <EmergencyTab emergencyContacts={emergencyContacts} elderId={user?.id} />}
            </div>
          </div>

        </div>
      )}

      {/* 老人端通知面板 */}
      {user?.role !== 'family' && user?.id && (
        <ElderNotificationPanel
          isOpen={showNotificationPanel}
          onClose={() => setShowNotificationPanel(false)}
          onUnreadCountChange={setNotificationUnreadCount}
          onContactAdded={() => loadEmergencyContacts(user.id)}
          wsConnected={wsConnected}
        />
      )}

      {/* 语音指令结果面板：贴在麦克风正上方，老人刚松手视线还停在按钮上 */}
      <VoiceCommandPanel
        result={voiceResult}
        heard={voiceHeard}
        busy={voicePhase === 'thinking' || voicePhase === 'speaking'}
        onConfirm={handleVoiceConfirm}
        onDismiss={dismissVoicePanel}
        onAskRag={askRagFromVoice}
      />

      {/* 语音交互入口 - 浮动麦克风按钮 */}
      {isLoggedIn && user?.role !== 'family' && (
        <FloatingMicButton
          onTranscript={handleVoiceUtterance}
          onRecognitionFailed={handleRecognitionFailed}
          onInterrupt={interruptVoice}
          phase={voicePhase === 'thinking' ? 'thinking'
            : voicePhase === 'speaking' ? 'speaking'
            : voicePhase === 'confirming' ? 'confirming'
            : 'idle'}
        />
      )}

      {showProfileModal && (
        <ProfileModal
          onComplete={handleProfileComplete}
          onClose={() => setShowProfileModal(false)}
          userId={user?.userId}
        />
      )}

      {showCelebration && (
        <div className="celebration-overlay">
          <div className="celebration-card">
            <span className="celebration-icon">🎉</span>
            <p className="celebration-text">真棒！</p>
          </div>
        </div>
      )}

      {/* 撤销确认弹窗 */}
      {showUndoConfirmModal && (
        <div className="modal-overlay" onClick={() => setShowUndoConfirmModal(false)}>
          <div className="modal-content undo-modal" onClick={e => e.stopPropagation()}>
            <div className="modal-header">
              <h3 className="modal-title">⚠️ 确认撤销</h3>
              <button className="modal-close-btn" onClick={() => setShowUndoConfirmModal(false)}>
                ✕
              </button>
            </div>
            <div className="modal-body">
              <p style={{ textAlign: 'center', fontSize: '16px', color: 'var(--text-primary)', lineHeight: '1.8' }}>
                确定要撤销吗？这将标记为未服药状态，并恢复药箱中的剩余数量。
              </p>
            </div>
            <div className="modal-footer">
              <button className="btn btn-secondary" onClick={() => setShowUndoConfirmModal(false)}>
                取消
              </button>
              <button className="btn btn-danger" onClick={confirmUndo}>
                确定撤销
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 药品选择弹窗 */}
      {showDrugList && (
        <div className="modal-overlay" onClick={() => setShowDrugList(false)}>
          <div className="modal-content drug-list-modal" onClick={e => e.stopPropagation()}>
            <div className="modal-header">
              <h3 className="modal-title">📦 选择药品</h3>
              <button className="modal-close-btn" onClick={() => setShowDrugList(false)}>
                ✕
              </button>
            </div>
            
            <div className="modal-body">
              {drugList.length > 0 ? (
                <div className="drug-list-container">
                  {drugList.map((drug, index) => (
                    <div 
                      key={index}
                      className={`drug-list-item ${isFetchingDrug ? 'disabled' : ''}`}
                      onClick={() => {
                        if (!isFetchingDrug) {
                          // 先关闭弹窗，然后获取药品信息
                          setShowDrugList(false);
                          setIsFetchingDrug(true);
                          // 使用统一的药品信息获取函数
                          fetchDrugDetail(drug.name, drug, {
                            showLoading: false,
                            onComplete: () => {
                              setIsFetchingDrug(false);
                            }
                          });
                        }
                      }}
                    >
                      <div className="drug-item-icon">💊</div>
                      <div className="drug-item-info">
                        <p className="drug-item-name">{drug.name}</p>
                        <p className="drug-item-spec">{drug.spec}</p>
                      </div>
                      <div className="drug-item-arrow">→</div>
                    </div>
                  ))}
                </div>
              ) : (
                <div className="empty-drug-list">
                  <div className="empty-drug-icon">📭</div>
                  <p className="empty-drug-text">您的药箱是空的</p>
                  <p className="empty-drug-hint">请先添加药品到药箱，或直接上传图片识别新药品</p>
                </div>
              )}
            </div>
            
            <div className="modal-footer">
              <button 
                className="btn btn-primary btn-large"
                onClick={() => {
                  setShowDrugList(false);
                  setActiveTab('upload');
                }}
              >
                📷 上传图片识别
              </button>
              {drugList.length > 0 && (
                <button 
                  className="btn btn-secondary btn-large"
                  onClick={() => setShowDrugList(false)}
                >
                  取消
                </button>
              )}
            </div>
          </div>
        </div>
      )}

      {showProfileEdit && (
        <ProfileEdit
          user={user}
          onSave={handleProfileUpdate}
          onClose={() => setShowProfileEdit(false)}
        />
      )}

      {showAddContact && (
        <EmergencyContacts
          contacts={emergencyContacts}
          onAdd={handleAddContact}
          onDelete={handleDeleteContact}
          onClose={() => setShowAddContact(false)}
          userId={user?.id}
        />
      )}

      {showMyGuardians && (
        <MyGuardiansModal
          onClose={() => setShowMyGuardians(false)}
        />
      )}

      {showAddDrugModal && (
        <AddDrugModal
          onClose={() => setShowAddDrugModal(false)}
          onAdd={handleAddDrug}
          userId={user?.userId}
        />
      )}

      {showConfirmDrugModal && pendingDrugInfo && (
        <ConfirmDrugModal
          onClose={() => setShowConfirmDrugModal(false)}
          onConfirm={confirmAddToMedicineBox}
          drugInfo={pendingDrugInfo}
          userId={user?.userId}
        />
      )}

      {/* 批量识别药品确认弹窗 - 逐个确认 */}
      {showBatchConfirmModal && recognizedDrugs.length > 0 && batchDrugIndex < recognizedDrugs.length && (
        <div style={{
          position: 'fixed',
          top: 0,
          left: 0,
          right: 0,
          bottom: 0,
          background: 'rgba(0, 0, 0, 0.6)',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
          zIndex: 1000,
          padding: '20px',
          backdropFilter: 'blur(4px)'
        }}>
          <div 
            ref={batchConfirmModalRef}
            style={{
            background: 'white',
            borderRadius: '32px',
            padding: '48px',
            width: '100%',
            maxWidth: '600px',
            maxHeight: '90vh',
            overflowY: 'auto',
            boxShadow: '0 20px 60px rgba(0, 0, 0, 0.3)',
            position: 'relative'
          }}>
            {/* 关闭按钮 */}
            <button
              style={{
                position: 'absolute',
                top: '20px',
                right: '20px',
                width: '48px',
                height: '48px',
                borderRadius: '50%',
                border: 'none',
                background: '#F5F5F5',
                fontSize: '24px',
                cursor: 'pointer',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                transition: 'all 0.3s ease'
              }}
              onClick={() => {
                setShowBatchConfirmModal(false);
                setBatchConfirmedDrugs([]);
                setBatchDrugIndex(0);
              }}
              onMouseEnter={(e) => e.target.style.background = '#E0E0E0'}
              onMouseLeave={(e) => e.target.style.background = '#F5F5F5'}
            >
              ✕
            </button>

            {/* 进度提示 */}
            <div style={{ textAlign: 'center', marginBottom: '24px' }}>
              <div style={{
                display: 'inline-block',
                padding: '8px 20px',
                background: 'linear-gradient(135deg, #4A90E2 0%, #357ABD 100%)',
                color: 'white',
                borderRadius: '20px',
                fontSize: '16px',
                fontWeight: 'bold'
              }}>
                {(() => {
                  // 计算当前步骤：找到当前药品在选中列表中的位置
                  const selectedDrugIds = Array.from(batchSelectedForAdd);
                  const currentIndexInSelected = selectedDrugIds.indexOf(recognizedDrugs[batchDrugIndex]?.id);
                  const currentStep = currentIndexInSelected >= 0 ? currentIndexInSelected + 1 : batchDrugIndex + 1;
                  const totalSteps = selectedDrugIds.length;
                  return `步骤 ${currentStep} / ${totalSteps}`;
                })()}
              </div>
            </div>

            {/* 标题 */}
            <div style={{ textAlign: 'center', marginBottom: '40px' }}>
              <div style={{ fontSize: '64px', marginBottom: '16px' }}>💊</div>
              <h2 style={{
                fontSize: '32px',
                fontWeight: '800',
                color: '#4A90E2',
                marginBottom: '8px'
              }}>
                确认药品信息
              </h2>
              <p style={{ fontSize: '18px', color: '#6B6B6B' }}>
                请完善以下药品的用药信息
              </p>
            </div>

            {/* 当前药品信息 */}
            <div style={{
              padding: '24px',
              background: 'linear-gradient(135deg, #E3F2FD 0%, #F1F8E9 100%)',
              borderRadius: '16px',
              border: '2px solid #4A90E2',
              marginBottom: '32px'
            }}>
              <h3 style={{ fontSize: '24px', fontWeight: 'bold', marginBottom: '16px', color: '#3D3D3D' }}>
                {recognizedDrugs[batchDrugIndex].name}
              </h3>
              <p style={{ fontSize: '16px', color: '#6B6B6B', marginBottom: '8px' }}>
                <strong>规格：</strong>{recognizedDrugs[batchDrugIndex].spec || '未指定'}
              </p>
              <p style={{ fontSize: '16px', color: '#6B6B6B' }}>
                <strong>匹配度：</strong><span style={{ color: '#4CAF50', fontWeight: 'bold' }}>{recognizedDrugs[batchDrugIndex].matchScore}%</span>
              </p>
            </div>

            {/* 表单 - 使用key强制重新渲染 */}
            <form 
              key={`drug-form-${recognizedDrugs[batchDrugIndex]?.id || batchDrugIndex}`}
              onSubmit={(e) => {
              e.preventDefault();
              
              // 获取表单数据（「每次用量 / 用药频率 / 起止服药日期」都不在这张表上了，
              // 它们统一在「加入用药日历」弹窗里填，见下方 confirmedDrug 的注释）
              const formData = new FormData(e.target);
              const expiryDate = formData.get('expiryDate');
              const totalQuantity = formData.get('totalQuantity') || '30';
              
              // 验证必填项
              if (!expiryDate) {
                showToast('请填写所有必填项', 'warning');
                return;
              }
              
              // 保存当前药品信息
              const confirmedDrug = {
                drugId: recognizedDrugs[batchDrugIndex].id,
                name: recognizedDrugs[batchDrugIndex].name,
                spec: recognizedDrugs[batchDrugIndex].spec,
                // 不带 dosage / frequency / startDate / endDate：这一步只是"把药记进药箱"，
                // 「怎么吃、从哪天吃到哪天」等他在药箱里点「加入用药日历」时再说
                // （2026-09-24 少爷口径）
                expiryDate: expiryDate,
                totalQuantity: parseFloat(totalQuantity),
                status: 'active'
              };
              
              
              // 检查是否是最后一个选中的药品
              const selectedDrugIds = Array.from(batchSelectedForAdd);
              
              const currentIndex = selectedDrugIds.indexOf(recognizedDrugs[batchDrugIndex].id);
              
              const isLastDrug = currentIndex >= selectedDrugIds.length - 1;
              
              if (!isLastDrug) {
                // 不是最后一个，添加到列表并切换到下一个
                setBatchConfirmedDrugs(prev => [...prev, confirmedDrug]);
                
                // 找到下一个选中药品的索引
                const nextDrugId = selectedDrugIds[currentIndex + 1];
                const nextIndex = recognizedDrugs.findIndex(d => d.id === nextDrugId);
                setBatchDrugIndex(nextIndex);
                // 延迟滚动到顶部，确保DOM已更新
                setTimeout(() => {
                  if (batchConfirmModalRef.current) {
                    batchConfirmModalRef.current.scrollTop = 0;
                  }
                }, 100);
              } else {
                // 是最后一个药品，将所有药品一起添加
                
                // 重要：直接构建完整的药品列表，不依赖异步状态
                const finalDrugList = [...batchConfirmedDrugs, confirmedDrug];
                
                // 关闭弹窗
                setShowBatchConfirmModal(false);
                
                // 清空临时状态
                setBatchConfirmedDrugs([]);
                setBatchDrugIndex(0);
                
                // 使用 setTimeout 确保弹窗关闭后再执行批量添加
                setTimeout(() => {
                  // 直接传递完整的药品列表给批量添加函数
                  handleBatchAddAllDrugsWithList(finalDrugList);
                }, 100);
              }
            }}>
              {/* 「每次用量 / 用药频率 / 起止服药日期」都已从这一步撤掉
                  （2026-09-24 少爷口径）：拍照识别出来的只是「家里多了这么一盒药」，
                  怎么吃、从哪天吃到哪天，都是老人在药箱里点「加入用药日历」时才回答的事。 */}

              {/* 有效期 */}
              <div style={{ marginBottom: '28px' }}>
                <label style={{
                  fontSize: '20px',
                  fontWeight: '600',
                  marginBottom: '12px',
                  display: 'block',
                  color: '#3D3D3D'
                }}>
                  📅 有效期 <span style={{ color: '#E74C3C' }}>*</span>
                </label>
                <input
                  type="date"
                  name="expiryDate"
                  required
                  defaultValue={new Date(Date.now() + 365 * 24 * 60 * 60 * 1000).toISOString().split('T')[0]}
                  style={{
                    width: '100%',
                    padding: '20px 24px',
                    fontSize: '20px',
                    border: '3px solid #F0EBE3',
                    borderRadius: '20px',
                    outline: 'none',
                    background: '#FAF7F2',
                    fontFamily: 'inherit'
                  }}
                />
              </div>

              {/* 总数量 */}
              <div style={{ marginBottom: '36px' }}>
                <label style={{
                  fontSize: '20px',
                  fontWeight: '600',
                  marginBottom: '12px',
                  display: 'block',
                  color: '#3D3D3D'
                }}>
                  🔢 总数量 <span style={{ color: '#E74C3C' }}>*</span>
                </label>
                <input
                  type="number"
                  name="totalQuantity"
                  defaultValue="30"
                  min="1"
                  step="0.1"
                  style={{
                    width: '100%',
                    padding: '20px 24px',
                    fontSize: '20px',
                    border: '3px solid #F0EBE3',
                    borderRadius: '20px',
                    outline: 'none',
                    background: '#FAF7F2',
                    fontFamily: 'inherit',
                    // 完全隐藏并禁用数字输入框的滚动调整条
                    MozAppearance: 'textfield',
                    WebkitAppearance: 'none',
                    appearance: 'none'
                  }}
                />
              </div>

              {/* 按钮组 */}
              <div style={{
                display: 'flex',
                gap: '20px',
                justifyContent: 'center'
              }}>
                <button
                  type="button"
                  onClick={() => {
                    setShowBatchConfirmModal(false);
                    setBatchConfirmedDrugs([]);
                    setBatchDrugIndex(0);
                  }}
                  style={{
                    flex: 1,
                    padding: '24px 40px',
                    fontSize: '22px',
                    fontWeight: '700',
                    border: '3px solid #F0EBE3',
                    borderRadius: '20px',
                    background: 'white',
                    color: '#6B6B6B',
                    cursor: 'pointer',
                    transition: 'all 0.3s ease'
                  }}
                >
                  取消
                </button>
                <button
                  type="submit"
                  style={{
                    flex: 1,
                    padding: '24px 40px',
                    fontSize: '22px',
                    fontWeight: '700',
                    border: 'none',
                    borderRadius: '20px',
                    background: 'linear-gradient(135deg, #4A90E2 0%, #357ABD 100%)',
                    color: 'white',
                    cursor: 'pointer',
                    transition: 'all 0.3s ease',
                    boxShadow: '0 8px 24px rgba(74, 144, 226, 0.3)'
                  }}
                >
                  {(() => {
                    // 计算当前药品在选中列表中的位置
                    const selectedDrugIds = Array.from(batchSelectedForAdd);
                    const currentIndexInSelected = selectedDrugIds.indexOf(recognizedDrugs[batchDrugIndex]?.id);
                    const isLastDrug = currentIndexInSelected >= selectedDrugIds.length - 1;
                    return isLastDrug ? '✅ 全部添加' : '✅ 下一步';
                  })()}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* 冲突报告卡片弹窗 - 放在顶层确保居中显示 */}
      {showConflictReport && conflictReport && (
        <div className="modal-overlay" onClick={() => setShowConflictReport(false)}>
          <div className="modal-content" ref={conflictReportRef} onClick={e => e.stopPropagation()} style={{ maxWidth: '600px', maxHeight: '80vh', overflowY: 'auto' }}>
            <div className="modal-header">
              <h3 className="modal-title">📋 用药冲突检测报告</h3>
              <button className="modal-close-btn" onClick={() => setShowConflictReport(false)}>✕</button>
            </div>
            <div className="modal-body">
              <div style={{ marginBottom: '20px' }}>
                <p style={{ fontSize: '14px', color: '#666' }}>
                  检测时间: {formatDateTime(conflictReport.checkTime)}
                </p>
                <p style={{ fontSize: '14px', color: '#666' }}>
                  检测药品数: {conflictReport.drugsChecked?.length || 0} 种
                </p>
              </div>
              
              {/* 统计信息 */}
              <div style={{ 
                display: 'flex', 
                gap: '12px', 
                marginBottom: '20px',
                flexWrap: 'wrap'
              }}>
                <div style={{
                  padding: '8px 16px',
                  background: '#fee2e2',
                  borderRadius: '8px',
                  color: '#dc2626',
                  fontSize: '14px'
                }}>
                  🔴 严重: {conflictReport.statistics.severeCount}
                </div>
                <div style={{
                  padding: '8px 16px',
                  background: '#ffedd5',
                  borderRadius: '8px',
                  color: '#ea580c',
                  fontSize: '14px'
                }}>
                  🟡 中度: {conflictReport.statistics.moderateCount}
                </div>
                <div style={{
                  padding: '8px 16px',
                  background: '#fef9c3',
                  borderRadius: '8px',
                  color: '#ca8a04',
                  fontSize: '14px'
                }}>
                  🔵 轻微: {conflictReport.statistics.mildCount}
                </div>
              </div>

              {/* 冲突列表 */}
              {conflictReport.conflicts.map((conflict, index) => (
                <div key={index} style={{
                  padding: '16px',
                  background: conflict.severity === 'SEVERE' ? '#fee2e2' :
                             conflict.severity === 'MODERATE' ? '#ffedd5' : '#fef9c3',
                  borderRadius: '12px',
                  marginBottom: '12px'
                }}>
                  <div style={{ fontWeight: 'bold', marginBottom: '8px' }}>
                    {conflict.severity === 'SEVERE' && '🔴 严重冲突'}
                    {conflict.severity === 'MODERATE' && '🟡 中等冲突'}
                    {conflict.severity === 'MILD' && '🔵 轻微注意'}
                  </div>
                  <p style={{ fontSize: '14px', marginBottom: '4px' }}>
                    <strong>{conflict.drugA}</strong> ⚡ <strong>{conflict.drugB}</strong>
                  </p>
                  {conflict.conflictExplanation && (
                    <p style={{ fontSize: '13px', color: '#666', marginTop: '8px' }}>
                      {conflict.conflictExplanation}
                    </p>
                  )}
                  {conflict.riskWarning && (
                    <p style={{ 
                      fontSize: '13px', 
                      color: '#dc2626', 
                      fontWeight: 'bold',
                      marginTop: '8px' 
                    }}>
                      ⚠️ {conflict.riskWarning}
                    </p>
                  )}
                </div>
              ))}

              {/* 总体建议 */}
              {conflictReport.generalAdvice && (
                <div style={{
                  padding: '16px',
                  background: '#e0f2fe',
                  borderRadius: '12px',
                  marginTop: '20px'
                }}>
                  <h4 style={{ fontSize: '16px', marginBottom: '8px', color: '#0369a1' }}>
                    💊 总体建议
                  </h4>
                  <p style={{ fontSize: '14px', color: '#075985' }}>
                    {conflictReport.generalAdvice}
                  </p>
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {particles.length > 0 && (
        <div className="particle-container">
          {particles.map(p => (
            <div
              key={p.id}
              className="particle"
              style={{
                left: p.x,
                top: p.y,
                background: p.color,
                '--tx': `${p.tx}px`,
                '--ty': `${p.ty}px`
              }}
            />
          ))}
        </div>
      )}

      {/* 新药入箱冲突检测结果弹窗 - 高危动作强制提示 */}
      {showConflictAlert && conflictAlertResult && (
        <div className="modal-overlay" onClick={() => setShowConflictAlert(false)}>
          <div className="modal-content" onClick={(e) => e.stopPropagation()} style={{ maxWidth: '520px' }}>
            <div className="modal-header" style={{ background: 'linear-gradient(135deg, #fff3e0 0%, #ffe0b2 100%)', borderRadius: '24px 24px 0 0' }}>
              <div style={{ textAlign: 'center', width: '100%', padding: '20px 0 10px' }}>
                <div style={{ fontSize: '56px', marginBottom: '8px' }}>⚠️</div>
                <h3 className="modal-title" style={{ color: '#e65100', fontSize: '24px' }}>
                  已为您检测冲突
                </h3>
              </div>
              <button className="modal-close-btn" onClick={() => setShowConflictAlert(false)} style={{ position: 'absolute', top: '16px', right: '16px' }}>✕</button>
            </div>
            <div className="modal-body" style={{ padding: '24px' }}>
              {/* 冲突统计 */}
              <div style={{ 
                background: 'linear-gradient(135deg, #ffebee 0%, #ffcdd2 100%)',
                borderRadius: '16px',
                padding: '20px',
                marginBottom: '20px',
                textAlign: 'center'
              }}>
                <div style={{ fontSize: '48px', fontWeight: 'bold', color: '#c62828' }}>
                  {conflictAlertResult.conflicts?.length || 0}
                </div>
                <div style={{ fontSize: '16px', color: '#c62828', fontWeight: '600' }}>
                  条警告
                </div>
              </div>
              
              {/* 统计信息 */}
              <div style={{ 
                display: 'flex', 
                gap: '10px', 
                marginBottom: '20px',
                flexWrap: 'wrap'
              }}>
                <div style={{
                  flex: 1,
                  minWidth: '80px',
                  padding: '10px 12px',
                  background: '#ffcdd2',
                  borderRadius: '10px',
                  color: '#b71c1c',
                  fontSize: '13px',
                  textAlign: 'center'
                }}>
                  🔴 严重: {conflictAlertResult.statistics?.severeCount || 0}
                </div>
                <div style={{
                  flex: 1,
                  minWidth: '80px',
                  padding: '10px 12px',
                  background: '#ffe0b2',
                  borderRadius: '10px',
                  color: '#e65100',
                  fontSize: '13px',
                  textAlign: 'center'
                }}>
                  🟡 中度: {conflictAlertResult.statistics?.moderateCount || 0}
                </div>
                <div style={{
                  flex: 1,
                  minWidth: '80px',
                  padding: '10px 12px',
                  background: '#fff9c4',
                  borderRadius: '10px',
                  color: '#f9a825',
                  fontSize: '13px',
                  textAlign: 'center'
                }}>
                  🔵 轻微: {conflictAlertResult.statistics?.mildCount || 0}
                </div>
              </div>

              {/* 冲突列表预览（只显示前2条） */}
              {conflictAlertResult.conflicts && conflictAlertResult.conflicts.length > 0 && (
                <div style={{ marginBottom: '20px' }}>
                  <h4 style={{ fontSize: '15px', color: '#333', marginBottom: '12px' }}>冲突详情：</h4>
                  {conflictAlertResult.conflicts.slice(0, 2).map((conflict, index) => (
                    <div key={index} style={{
                      padding: '14px',
                      background: conflict.severity === 'SEVERE' ? '#ffebee' :
                                 conflict.severity === 'MODERATE' ? '#fff3e0' : '#fffde7',
                      borderRadius: '12px',
                      marginBottom: '10px',
                      borderLeft: `4px solid ${
                        conflict.severity === 'SEVERE' ? '#f44336' :
                        conflict.severity === 'MODERATE' ? '#ff9800' : '#ffc107'
                      }`
                    }}>
                      <div style={{ fontWeight: 'bold', fontSize: '14px', marginBottom: '6px' }}>
                        {conflict.drugA} ⚡ {conflict.drugB}
                      </div>
                      {conflict.conflictExplanation && (
                        <p style={{ fontSize: '13px', color: '#666', margin: 0, lineHeight: '1.5' }}>
                          {conflict.conflictExplanation}
                        </p>
                      )}
                    </div>
                  ))}
                  {conflictAlertResult.conflicts.length > 2 && (
                    <p style={{ fontSize: '13px', color: '#999', textAlign: 'center', margin: '8px 0 0' }}>
                      还有 {conflictAlertResult.conflicts.length - 2} 条冲突未显示...
                    </p>
                  )}
                </div>
              )}
              
              {/* 操作按钮 */}
              <div style={{ display: 'flex', gap: '12px' }}>
                <button
                  onClick={() => {
                    setShowConflictAlert(false);
                    // 用户已知晓，清除弹窗结果，但保留重新检测标记
                  }}
                  style={{
                    flex: 1,
                    padding: '14px 20px',
                    fontSize: '15px',
                    fontWeight: '600',
                    border: '2px solid #e0e0e0',
                    borderRadius: '12px',
                    background: 'white',
                    color: '#666',
                    cursor: 'pointer'
                  }}
                >
                  我已知晓
                </button>
                <button
                  onClick={() => {
                    // 将冲突结果传递给冲突检测页面显示
                    if (conflictAlertResult) {
                      setConflictReport(conflictAlertResult);
                    }
                    setShowConflictAlert(false);
                    setConflictNeedsRecheck(false); // 清除重新检测标记
                    setActiveTab('conflict');
                  }}
                  style={{
                    flex: 1,
                    padding: '14px 20px',
                    fontSize: '15px',
                    fontWeight: '600',
                    border: 'none',
                    borderRadius: '12px',
                    background: 'linear-gradient(135deg, #ff9800 0%, #f57c00 100%)',
                    color: 'white',
                    cursor: 'pointer'
                  }}
                >
                  查看全部
                </button>
              </div>
            </div>
          </div>
        </div>
      )}

      {/* 过期药品弹窗 */}
      {showExpiringDrugsModal && (
        <div className="modal-overlay" onClick={handleCloseExpiringDrugsModal}>
          <div className="modal-content" onClick={(e) => e.stopPropagation()} style={{ maxWidth: '500px' }}>
            <div className="modal-header">
              <h3 className="modal-title">⚠️ 药品过期提醒</h3>
              <button className="modal-close-btn" onClick={handleCloseExpiringDrugsModal}>✕</button>
            </div>
            <div className="modal-body">
              {(() => {
                const { expiredDrugs, expiringDrugs } = expiringDrugsResult;
                return (
                  <div>
                    {expiredDrugs.length > 0 && (
                      <div style={{ marginBottom: '20px' }}>
                        <h4 style={{ color: '#e74c3c', marginBottom: '12px', fontSize: '16px' }}>
                          🔴 已过期药品（{expiredDrugs.length}种）
                        </h4>
                        {expiredDrugs.map((drug, index) => (
                          <div
                            key={index}
                            className="drug-item"
                            onClick={() => handleExpiringDrugClick(drug)}
                            style={{
                              padding: '12px',
                              borderBottom: '1px solid #eee',
                              cursor: 'pointer',
                              display: 'flex',
                              justifyContent: 'space-between',
                              alignItems: 'center'
                            }}
                          >
                            <div>
                              <span style={{ fontWeight: 'bold', color: '#333' }}>
                                {drug.name}
                                {drug.tradeName || drug.commonName ? `（${drug.tradeName || drug.commonName}）` : ''}
                              </span>
                              <span style={{ color: '#e74c3c', fontSize: '14px', marginLeft: '8px' }}>
                                已过期{Math.abs(drug.daysUntilExpiry)}天
                              </span>
                            </div>
                            <span style={{ color: '#999', fontSize: '12px' }}>点击查看详情 →</span>
                          </div>
                        ))}
                      </div>
                    )}
                    {expiringDrugs.length > 0 && (
                      <div>
                        <h4 style={{ color: '#f39c12', marginBottom: '12px', fontSize: '16px' }}>
                          🟡 即将过期药品（{expiringDrugs.length}种）
                        </h4>
                        {expiringDrugs.map((drug, index) => (
                          <div
                            key={index}
                            className="drug-item"
                            onClick={() => handleExpiringDrugClick(drug)}
                            style={{
                              padding: '12px',
                              borderBottom: '1px solid #eee',
                              cursor: 'pointer',
                              display: 'flex',
                              justifyContent: 'space-between',
                              alignItems: 'center'
                            }}
                          >
                            <div>
                              <span style={{ fontWeight: 'bold', color: '#333' }}>
                                {drug.name}
                                {drug.tradeName || drug.commonName ? `（${drug.tradeName || drug.commonName}）` : ''}
                              </span>
                              <span style={{ color: '#f39c12', fontSize: '14px', marginLeft: '8px' }}>
                                {drug.daysUntilExpiry === 0 ? '今天过期' : `还有${drug.daysUntilExpiry}天过期`}
                              </span>
                            </div>
                            <span style={{ color: '#999', fontSize: '12px' }}>点击查看详情 →</span>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                );
              })()}
            </div>
          </div>
        </div>
      )}

      {/* 添加药品时发现过期的弹窗 */}
      {showExpiredDrugModal && expiredDrugInfo && (
        <div className="modal-overlay" onClick={handleCloseExpiredDrugModal}>
          <div className="modal-content" onClick={(e) => e.stopPropagation()} style={{ maxWidth: '450px' }}>
            <div className="modal-header">
              <h3 className="modal-title" style={{ color: '#ef4444' }}>️ 药品过期提示</h3>
              <button className="modal-close-btn" onClick={handleCloseExpiredDrugModal}>✕</button>
            </div>
            <div className="modal-body" style={{ textAlign: 'center', padding: '30px 20px' }}>
              <div style={{ 
                fontSize: '64px', 
                marginBottom: '20px',
                lineHeight: '1'
              }}>
                🗑️
              </div>
              <div style={{ marginBottom: '20px' }}>
                <p style={{ 
                  fontSize: '18px', 
                  fontWeight: '600', 
                  color: '#1f2937',
                  marginBottom: '12px'
                }}>
                  药品添加失败
                </p>
                <p style={{ 
                  fontSize: '15px', 
                  color: '#6b7280',
                  lineHeight: '1.6'
                }}>
                  您添加的 <span style={{ fontWeight: '600', color: '#ef4444' }}>{expiredDrugInfo.drugName}</span> 已过期
                </p>
                <p style={{ 
                  fontSize: '14px', 
                  color: '#9ca3af',
                  marginTop: '8px'
                }}>
                  有效期：{expiredDrugInfo.expiryDate}
                </p>
              </div>
              <div style={{ 
                background: '#fef2f2', 
                borderLeft: '4px solid #ef4444',
                padding: '12px 16px',
                borderRadius: '8px',
                marginBottom: '20px'
              }}>
                <p style={{ 
                  fontSize: '14px', 
                  color: '#991b1b',
                  margin: 0
                }}>
                  该药品已自动删除，请勿使用过期药品
                </p>
              </div>
              <button 
                className="btn btn-large" 
                onClick={handleCloseExpiredDrugModal}
                style={{ 
                  width: '100%',
                  background: '#ef4444',
                  color: 'white',
                  border: 'none',
                  borderRadius: '12px',
                  padding: '14px 20px',
                  fontSize: '16px',
                  fontWeight: '600',
                  cursor: 'pointer',
                  transition: 'all 0.2s ease',
                  boxShadow: '0 2px 8px rgba(239, 68, 68, 0.3)'
                }}
                onMouseEnter={(e) => {
                  e.currentTarget.style.background = '#dc2626';
                  e.currentTarget.style.transform = 'translateY(-2px)';
                  e.currentTarget.style.boxShadow = '0 4px 12px rgba(239, 68, 68, 0.4)';
                }}
                onMouseLeave={(e) => {
                  e.currentTarget.style.background = '#ef4444';
                  e.currentTarget.style.transform = 'translateY(0)';
                  e.currentTarget.style.boxShadow = '0 2px 8px rgba(239, 68, 68, 0.3)';
                }}
              >
                我知道了
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 已过期且未丢弃药品弹窗 */}
      {showTodayExpiredModal && todayExpiredDrugs.length > 0 && (
        <div className="modal-overlay" onClick={handleCloseTodayExpiredModal}>
          <div className="modal-content" onClick={(e) => e.stopPropagation()} style={{ maxWidth: '550px' }}>
            <div className="modal-header">
              <h3 className="modal-title" style={{ color: '#ef4444' }}>⚠️ 药品过期提醒</h3>
              <button className="modal-close-btn" onClick={handleCloseTodayExpiredModal}>✕</button>
            </div>
            <div className="modal-body" style={{ padding: '24px 20px' }}>
              <div style={{ textAlign: 'center', marginBottom: '20px' }}>
                <div style={{ 
                  fontSize: '64px', 
                  marginBottom: '16px',
                  lineHeight: '1'
                }}>
                  🗑️
                </div>
                <p style={{ 
                  fontSize: '17px', 
                  fontWeight: '600', 
                  color: '#1f2937',
                  marginBottom: '8px'
                }}>
                  检测到 {todayExpiredDrugs.length} 个药品已过期
                </p>
                <p style={{ 
                  fontSize: '14px', 
                  color: '#6b7280'
                }}>
                  这些药品仍在药箱中显示，请及时处理
                </p>
              </div>
              
              {/* 过期药品列表 */}
              <div style={{ 
                background: '#fef2f2', 
                borderRadius: '12px',
                padding: '16px',
                marginBottom: '20px',
                maxHeight: '300px',
                overflowY: 'auto'
              }}>
                <p style={{ 
                  fontSize: '14px', 
                  fontWeight: '600',
                  color: '#991b1b',
                  marginBottom: '12px'
                }}>
                  📋 过期药品清单：
                </p>
                {todayExpiredDrugs.map((drug, index) => (
                  <div key={drug.boxItemId || index} style={{
                    padding: '10px 12px',
                    marginBottom: index < todayExpiredDrugs.length - 1 ? '8px' : '0',
                    background: 'white',
                    borderRadius: '8px',
                    borderLeft: '4px solid #ef4444'
                  }}>
                    <p style={{ 
                      fontSize: '15px', 
                      fontWeight: '600', 
                      color: '#1f2937',
                      margin: '0 0 4px 0'
                    }}>
                      💊 {drug.drugName || drug.name || '未知药品'}
                    </p>
                    <p style={{ 
                      fontSize: '13px', 
                      color: '#9ca3af',
                      margin: 0
                    }}>
                      有效期至：{drug.expiryDate}
                    </p>
                  </div>
                ))}
              </div>
              
              <div style={{ 
                background: '#fffbeb', 
                borderLeft: '4px solid #f59e0b',
                padding: '12px 16px',
                borderRadius: '8px'
              }}>
                <p style={{ 
                  fontSize: '14px', 
                  color: '#92400e',
                  margin: 0,
                  lineHeight: '1.6'
                }}>
                  💡 温馨提示：<br/>
                  过期药品可能失效或产生有害物质，请勿继续使用。<br/>
                  您可以在药箱中找到这些药品，点击“我已丢弃”按钮进行清理。
                </p>
              </div>
              
              <button 
                className="btn btn-large" 
                onClick={handleCloseTodayExpiredModal}
                style={{ 
                  width: '100%',
                  marginTop: '20px',
                  background: '#ef4444',
                  color: 'white',
                  border: 'none',
                  borderRadius: '12px',
                  padding: '14px 20px',
                  fontSize: '16px',
                  fontWeight: '600',
                  cursor: 'pointer',
                  transition: 'all 0.2s ease',
                  boxShadow: '0 2px 8px rgba(239, 68, 68, 0.3)'
                }}
                onMouseEnter={(e) => {
                  e.currentTarget.style.background = '#dc2626';
                  e.currentTarget.style.transform = 'translateY(-2px)';
                  e.currentTarget.style.boxShadow = '0 4px 12px rgba(239, 68, 68, 0.4)';
                }}
                onMouseLeave={(e) => {
                  e.currentTarget.style.background = '#ef4444';
                  e.currentTarget.style.transform = 'translateY(0)';
                  e.currentTarget.style.boxShadow = '0 2px 8px rgba(239, 68, 68, 0.3)';
                }}
              >
                我知道了
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 缺药预警详情弹窗 */}
      {showShortageDetail && shortageWarnings.length > 0 && (
        <div className="modal-overlay" onClick={() => setShowShortageDetail(false)}>
          <div className="modal-content" onClick={(e) => e.stopPropagation()} style={{ maxWidth: '550px' }}>
            <div className="modal-header">
              <h3 className="modal-title" style={{ color: '#e67e22' }}>⚠️ 缺药预警</h3>
              <button className="modal-close-btn" onClick={() => setShowShortageDetail(false)}>✕</button>
            </div>
            <div className="modal-body" style={{ padding: '20px' }}>
              <div style={{ textAlign: 'center', marginBottom: '16px' }}>
                <div style={{ fontSize: '40px', marginBottom: '8px' }}>
                  {shortageWarnings.some(w => w.warningLevel === 'critical') ? '🚨' : '⚠️'}
                </div>
                <p style={{ fontSize: '16px', color: '#333', fontWeight: '600' }}>
                  您有 <span style={{ color: '#e74c3c', fontSize: '20px' }}>{shortageWarnings.length}</span> 种药快吃完了
                </p>
                <p style={{ fontSize: '13px', color: '#888', marginTop: '4px' }}>
                  建议尽快补充，避免断药影响治疗
                </p>
              </div>

              {/* 预警药品列表 */}
              <div style={{ maxHeight: '300px', overflowY: 'auto' }}>
                {shortageWarnings.map((warning, index) => (
                  <div
                    key={warning.boxItemId || index}
                    style={{
                      background: warning.warningLevel === 'critical'
                        ? 'linear-gradient(135deg, #fff5f5 0%, #ffe0e0 100%)'
                        : warning.warningLevel === 'urgent'
                          ? 'linear-gradient(135deg, #fff8f0 0%, #ffe8cc 100%)'
                          : 'linear-gradient(135deg, #fffff0 0%, #fff8dc 100%)',
                      borderRadius: '10px',
                      padding: '12px 14px',
                      marginBottom: '10px',
                      borderLeft: `4px solid ${
                        warning.warningLevel === 'critical' ? '#e74c3c'
                          : warning.warningLevel === 'urgent' ? '#e67e22' : '#f39c12'
                      }`
                    }}
                  >
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                      <div>
                        <span style={{ fontWeight: '600', fontSize: '15px', color: '#333' }}>
                          {warning.drugName}
                        </span>
                        {warning.specification && (
                          <span style={{ fontSize: '12px', color: '#999', marginLeft: '6px' }}>
                            {warning.specification}
                          </span>
                        )}
                      </div>
                      <span style={{
                        fontSize: '12px',
                        padding: '2px 8px',
                        borderRadius: '10px',
                        fontWeight: '600',
                        color: 'white',
                        background: warning.warningLevel === 'critical' ? '#e74c3c'
                          : warning.warningLevel === 'urgent' ? '#e67e22' : '#f39c12'
                      }}>
                        {warning.warningLevelDesc}
                      </span>
                    </div>
                    <div style={{ marginTop: '6px', fontSize: '13px', color: '#666', display: 'flex', gap: '12px', flexWrap: 'wrap' }}>
                      <span>用量：{warning.dosage}</span>
                      <span>频率：{warning.frequency}</span>
                      <span>剩余：{warning.remainingQuantity ?? 0}份</span>
                    </div>
                    <div style={{ marginTop: '4px', fontSize: '14px', fontWeight: '600',
                      color: warning.remainingDays <= 0 ? '#e74c3c' : '#e67e22'
                    }}>
                      {/* 0 天是"向下取整"的结果，不是"已经没了"：剩 2 片、一天吃 3 片也是 0 天 */}
                      {warning.remainingDays <= 0
                        ? '今天的量都不够了，请立即补充'
                        : `预计还可服用${warning.remainingDays}天`}
                    </div>
                  </div>
                ))}
              </div>

              {/* 快捷操作按钮 */}
              <div style={{ display: 'flex', gap: '12px', marginTop: '20px' }}>
                <button
                  className="btn"
                  style={{
                    flex: 1,
                    padding: '12px',
                    fontSize: '15px',
                    fontWeight: '600',
                    background: 'linear-gradient(135deg, #4A90E2 0%, #357ABD 100%)',
                    color: 'white',
                    border: 'none',
                    borderRadius: '10px',
                    cursor: 'pointer'
                  }}
                  onClick={() => {
                    setShowShortageDetail(false);
                    setActiveTab('drugs');
                  }}
                >
                  🏪 去购药
                </button>
                <button
                  className="btn"
                  style={{
                    flex: 1,
                    padding: '12px',
                    fontSize: '15px',
                    fontWeight: '600',
                    background: 'linear-gradient(135deg, #2ecc71 0%, #27ae60 100%)',
                    color: 'white',
                    border: 'none',
                    borderRadius: '10px',
                    cursor: 'pointer'
                  }}
                  onClick={() => {
                    setShowShortageDetail(false);
                    setActiveTab('emergency');
                  }}
                >
                  🏥 在线问诊
                </button>
              </div>
            </div>
          </div>
        </div>
      )}

      {/* 药品详情弹窗 */}
      {showDrugDetailModal && selectedDrug && (
        <div className="modal-overlay" onClick={handleCloseDrugDetail}>
          <div className="modal-content drug-detail-modal" onClick={(e) => e.stopPropagation()}>
            <div className="modal-header">
              <h3 className="modal-title">💊 药品详情</h3>
              <button className="modal-close-btn" onClick={handleCloseDrugDetail}>✕</button>
            </div>

            <div className="modal-body">
              <div className="drug-detail-info">
                <div className="detail-item">
                  <label className="detail-label">药品名称</label>
                  <p className="detail-value">
                    {selectedDrug.name}
                    {(() => {
                      const otherNames = [];
                      if (selectedDrug.tradeName) otherNames.push(selectedDrug.tradeName);
                      if (selectedDrug.commonName) otherNames.push(selectedDrug.commonName);
                      return otherNames.length > 0 ? `（${otherNames.join('，')}）` : '';
                    })()}
                  </p>
                </div>
                <div className="detail-item">
                  <label className="detail-label">规格</label>
                  <p className="detail-value">{selectedDrug.spec || '-'}</p>
                </div>
                <div className="detail-item">
                  <label className="detail-label">用法用量</label>
                  <p className="detail-value">{selectedDrug.dosage || '-'}</p>
                </div>
                <div className="detail-item">
                  <label className="detail-label">用药频率</label>
                  <p className="detail-value">{selectedDrug.frequency || '-'}</p>
                </div>
                <div className="detail-item">
                  <label className="detail-label">库存数量</label>
                  <p className="detail-value">
                    {/* 数量没记清就直说，不要显示「剩余 0 / 0 片」——那是个看着正常的假数字 */}
                    {Number.isFinite(Number(selectedDrug.remaining))
                      ? `剩余 ${selectedDrug.remaining} / ${selectedDrug.totalQuantity} 片`
                      : '数量没记清'}
                  </p>
                </div>
                <div className="detail-item">
                  <label className="detail-label">有效期</label>
                  <p className="detail-value">{selectedDrug.expiryDate || '-'}</p>
                </div>
                {selectedDrug.startDate && (
                  <div className="detail-item">
                    <label className="detail-label">开始日期</label>
                    <p className="detail-value">{selectedDrug.startDate}</p>
                  </div>
                )}
                {selectedDrug.endDate && (
                  <div className="detail-item">
                    <label className="detail-label">结束日期</label>
                    <p className="detail-value">{selectedDrug.endDate}</p>
                  </div>
                )}
                {selectedDrug.note && (
                  <div className="detail-item">
                    <label className="detail-label">备注</label>
                    <p className="detail-value">{selectedDrug.note}</p>
                  </div>
                )}
              </div>
            </div>

            <div className="modal-footer" style={{
              display: 'flex',
              gap: '12px',
              justifyContent: 'center',
              padding: '20px 0 24px 0',
              borderTop: '1px solid #e5e7eb',
              marginTop: '20px'
            }}>
              {(() => {
                // 只有「确定已经过期」才收起修改/删除。
                //
                // 为什么不能写成「没有有效期就不显示」（2026-09-21 少爷发现）：
                // 语音加进药箱的药**不收有效期**——老人说不清效期时后端刻意存 NULL
                // （见 MedicineBoxServiceImpl：补个假日期会让过期药继续被排进日历，
                // 或把还能吃的药静默停掉，两样都更糟）。于是"没有有效期"恰恰是
                // 「老人说不清」的那几盒，而它们最需要家属事后补全——按钮却全被藏了。
                // 现在：有效期未知 = 可以改、可以删；只有真的过期了才交给「我已丢弃」。
                if (selectedDrug.expiryDate) {
                  const today = new Date();
                  today.setHours(0, 0, 0, 0);
                  const expiryDate = new Date(selectedDrug.expiryDate);
                  expiryDate.setHours(0, 0, 0, 0);
                  const daysUntilExpiry = Math.ceil((expiryDate - today) / (1000 * 60 * 60 * 24));

                  // 已过期药品不显示修改和删除按钮
                  if (daysUntilExpiry < 0) return null;
                }

                return (
                  <>
                    <button 
                      className="btn btn-large" 
                      onClick={() => handleEditDrug(selectedDrug)}
                      style={{ 
                        flex: '1 1 0',
                        background: '#f59e0b',
                        color: 'white',
                        border: 'none',
                        borderRadius: '12px',
                        padding: '14px 20px',
                        fontSize: '15px',
                        fontWeight: '600',
                        cursor: 'pointer',
                        transition: 'all 0.2s ease',
                        boxShadow: '0 2px 8px rgba(245, 158, 11, 0.3)'
                      }}
                      onMouseEnter={(e) => {
                        e.currentTarget.style.background = '#d97706';
                        e.currentTarget.style.transform = 'translateY(-2px)';
                        e.currentTarget.style.boxShadow = '0 4px 12px rgba(245, 158, 11, 0.4)';
                      }}
                      onMouseLeave={(e) => {
                        e.currentTarget.style.background = '#f59e0b';
                        e.currentTarget.style.transform = 'translateY(0)';
                        e.currentTarget.style.boxShadow = '0 2px 8px rgba(245, 158, 11, 0.3)';
                      }}
                    >
                      ️ 修改
                    </button>
                    <button 
                      className="btn btn-large" 
                      onClick={() => handleDeleteDrug(selectedDrug)}
                      style={{ 
                        flex: '1 1 0',
                        background: '#ef4444',
                        color: 'white',
                        border: 'none',
                        borderRadius: '12px',
                        padding: '14px 20px',
                        fontSize: '15px',
                        fontWeight: '600',
                        cursor: 'pointer',
                        transition: 'all 0.2s ease',
                        boxShadow: '0 2px 8px rgba(239, 68, 68, 0.3)'
                      }}
                      onMouseEnter={(e) => {
                        e.currentTarget.style.background = '#dc2626';
                        e.currentTarget.style.transform = 'translateY(-2px)';
                        e.currentTarget.style.boxShadow = '0 4px 12px rgba(239, 68, 68, 0.4)';
                      }}
                      onMouseLeave={(e) => {
                        e.currentTarget.style.background = '#ef4444';
                        e.currentTarget.style.transform = 'translateY(0)';
                        e.currentTarget.style.boxShadow = '0 2px 8px rgba(239, 68, 68, 0.3)';
                      }}
                    >
                      🗑️ 删除
                    </button>
                  </>
                );
              })()}
            </div>
          </div>
        </div>
      )}

      {/* 编辑药品弹窗 */}
      {showEditDrugModal && selectedDrug && (
        <EditDrugModal
          onClose={() => {
            setShowEditDrugModal(false);
            setSelectedDrug(null);
          }}
          onSave={handleSaveEditDrug}
          drug={selectedDrug}
          userId={user?.userId}
        />
      )}

      {/* 确认删除弹窗 */}
      {showConfirmDelete && pendingDeleteDrug && (
        <ConfirmDeleteModal
          drugName={pendingDeleteDrug.name}
          onConfirm={handleConfirmDelete}
          onCancel={handleCancelDelete}
        />
      )}

      {/* 添加到用药日历弹窗 */}
      {showAddToPlanModal && selectedDrugForPlan && (
        <AddToPlanModal
          drug={selectedDrugForPlan}
          onClose={handleCloseAddToPlanModal}
          onSubmit={handleSubmitAddToPlan}
        />
      )}

      {/* 到点该做的事：老人端只有这一个到点窗。
          药箱里的药和「配好的一包」这类定时提醒排在同一份清单里，各销各的账——
          分成两个窗时，屏幕上会叠两层遮罩，而两段播报又会互相掐断（音频出口只有一个）。
          显示什么由 allDueItems 现算，不另存一份"窗里现在有什么"，
          否则老人点掉一项之后，那一行还会赖在窗口里，他会以为白点了一下 */}
      {showDuePanel && allDueItems.length > 0 && (
        <ElderDueModal
          items={allDueItems}
          busyKey={dueBusyKey}
          onDonePlan={handleDueDonePlan}
          onDoneReminder={handleDueDoneReminder}
          onAckAlert={handleAckAlertRow}
          onAckAll={handleAckAllAlerts}
          onClose={handleDueClose}
        />
      )}

      {/* 隐藏的截图容器 - 用于完整截图冲突报告 */}
      {showScreenshotContainer && conflictReport && (
        <div
          ref={screenshotContainerRef}
          style={{
            position: 'absolute',
            left: '-9999px',
            top: '0',
            width: '600px',
            background: '#ffffff',
            padding: '40px',
            fontFamily: 'inherit'
          }}
        >
          {/* 标题 */}
          <div style={{ textAlign: 'center', marginBottom: '30px', borderBottom: '3px solid #e5e7eb', paddingBottom: '20px' }}>
            <h2 style={{ fontSize: '28px', margin: '0 0 10px 0', color: '#1f2937' }}> 用药冲突检测报告</h2>
          </div>

          {/* 基本信息 */}
          <div style={{ marginBottom: '24px' }}>
            <p style={{ fontSize: '14px', color: '#6b7280', marginBottom: '6px' }}>
              检测时间: {formatDateTime(conflictReport.checkTime)}
            </p>
            <p style={{ fontSize: '14px', color: '#6b7280', marginBottom: '0' }}>
              检测药品数: {conflictReport.drugsChecked?.length || 0} 种
            </p>
          </div>
          
          {/* 统计信息 */}
          <div style={{ 
            display: 'flex', 
            gap: '12px', 
            marginBottom: '24px',
            flexWrap: 'wrap'
          }}>
            <div style={{
              padding: '10px 18px',
              background: '#fee2e2',
              borderRadius: '10px',
              color: '#dc2626',
              fontSize: '15px',
              fontWeight: '600'
            }}>
               严重: {conflictReport.statistics.severeCount}
            </div>
            <div style={{
              padding: '10px 18px',
              background: '#ffedd5',
              borderRadius: '10px',
              color: '#ea580c',
              fontSize: '15px',
              fontWeight: '600'
            }}>
              🟡 中度: {conflictReport.statistics.moderateCount}
            </div>
            <div style={{
              padding: '10px 18px',
              background: '#fef9c3',
              borderRadius: '10px',
              color: '#ca8a04',
              fontSize: '15px',
              fontWeight: '600'
            }}>
               轻微: {conflictReport.statistics.mildCount}
            </div>
          </div>

          {/* 冲突列表 */}
          {conflictReport.conflicts.map((conflict, index) => (
            <div key={index} style={{
              padding: '18px',
              background: conflict.severity === 'SEVERE' ? '#fee2e2' :
                         conflict.severity === 'MODERATE' ? '#ffedd5' : '#fef9c3',
              borderRadius: '14px',
              marginBottom: '16px',
              border: `2px solid ${
                conflict.severity === 'SEVERE' ? '#fecaca' :
                conflict.severity === 'MODERATE' ? '#fed7aa' : '#fde68a'
              }`
            }}>
              <div style={{ fontWeight: 'bold', marginBottom: '10px', fontSize: '16px' }}>
                {conflict.severity === 'SEVERE' && '🔴 严重冲突'}
                {conflict.severity === 'MODERATE' && ' 中等冲突'}
                {conflict.severity === 'MILD' && '🔵 轻微注意'}
              </div>
              <p style={{ fontSize: '15px', marginBottom: '8px' }}>
                <strong>{conflict.drugA}</strong> ⚡ <strong>{conflict.drugB}</strong>
              </p>
              {conflict.conflictExplanation && (
                <p style={{ fontSize: '14px', color: '#4b5563', marginTop: '10px', lineHeight: '1.6' }}>
                  {conflict.conflictExplanation}
                </p>
              )}
              {conflict.riskWarning && (
                <p style={{ 
                  fontSize: '14px', 
                  color: '#dc2626', 
                  fontWeight: 'bold',
                  marginTop: '10px'
                }}>
                  ⚠️ {conflict.riskWarning}
                </p>
              )}
            </div>
          ))}

          {/* 总体建议 */}
          {conflictReport.generalAdvice && (
            <div style={{
              padding: '18px',
              background: '#e0f2fe',
              borderRadius: '14px',
              marginTop: '24px',
              border: '2px solid #bae6fd'
            }}>
              <h4 style={{ fontSize: '17px', marginBottom: '10px', color: '#0369a1', margin: '0 0 10px 0' }}>
                💊 总体建议
              </h4>
              <p style={{ fontSize: '14px', color: '#075985', lineHeight: '1.6', margin: 0 }}>
                {conflictReport.generalAdvice}
              </p>
            </div>
          )}
        </div>
      )}
    </>
  );
}

export default App;
