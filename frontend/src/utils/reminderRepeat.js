/**
 * 「这条提醒隔多久响一次」的前端单一口径。
 *
 * 为什么要有它：后端 {@code ElderReminderDTO} 给的是 {@code daily}（会重复）
 * 加 {@code intervalDays}（1=每天，≥2=每 N 天）。到点窗、今日时间轴、
 * 点完「我已完成」那句话都要念这个数——各写一遍就会出现"角标写每天、
 * 回话却说三天后再提醒您"这种自相矛盾的说法，而老人无从判断哪一句是真的。
 *
 * 判据刻意简单：**只有一个真源** {@code intervalDays}。它为空/小于 2 时一律按每天，
 * 与后端 {@code ElderReminder.RepeatType#stepDays} 的兜底一致（脏值退回 1 天）。
 */

/** 这条提醒是不是会重复（每天或每 N 天）。缺字段的老数据按不重复处理 */
export const isRepeating = (item) => Boolean(item && item.daily);

/** 每 N 天：每天返回 1 */
export const repeatIntervalDays = (item) => {
  if (!isRepeating(item)) return 0;
  const n = Number(item.intervalDays);
  return Number.isFinite(n) && n >= 2 ? Math.floor(n) : 1;
};

/** 角标上写的那个词：「每天」/「每 3 天」 */
export const repeatLabel = (item) => {
  const n = repeatIntervalDays(item);
  if (n <= 1) return '每天';
  return `每${n}天`;
};

/** 念给老人听时的说法：「，每天」/「，每 3 天」；不重复的返回空串 */
export const repeatSpeechTail = (item) => {
  if (!isRepeating(item)) return '';
  const n = repeatIntervalDays(item);
  return n > 1 ? `，每${n}天` : '，每天';
};

/**
 * 点完「我已完成」之后那句"下一次什么时候响"。
 * <p>
 * 原来固定说「明天这个时候还会提醒您」——对「每 3 天」的提醒是明着说错，
 * 他第二天白等一天，会以为系统又坏了。
 */
export const repeatNextHint = (item) => {
  if (!isRepeating(item)) return '好，已经记下了。';
  if (item.lastOccurrence) return '好，已经记下了。以后就不提醒了。';
  const n = repeatIntervalDays(item);
  return n > 1
    ? `好，已经记下了。${n}天后的这个时候还会提醒您。`
    : '好，已经记下了。明天这个时候还会提醒您。';
};
