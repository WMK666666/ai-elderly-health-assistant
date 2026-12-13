import React, { useState, useEffect, useCallback } from 'react';
import {
  speakLessonFromStartOrContinue,
  stopLessonReading,
  subscribeLessonReading,
  stripEmoji,
} from '../utils/lessonSpeech';

/**
 * 今日养生卡片组件（原名「今日一课」，2026-09-26 改名）
 * 显示每天 AI 生成的养生科普，填了档案的还会多一段针对他慢病的建议
 *
 * Props:
 *   lesson    - DailyLessonDTO 或 null（未加载）
 *   loading   - boolean 是否正在加载
 *   onRefresh - function 点击"换一篇"或重试时的回调
 *   onGoProfile - function 点击"完善档案"时的回调
 */
function DailyLessonCard({ lesson, loading, onRefresh, onGoProfile }) {
  const [refreshing, setRefreshing] = useState(false);
  // 「正在念」由 lessonSpeech 里那一轮朗读会话说了算，卡片不自己存一份 ——
  // 这颗按钮和老人对着麦克风说的「念一下今日养生」共用同一轮朗读，
  // 各存一份就会出现"一边在念、另一边还显示着『播报』"。
  // 除了「正在念」，还要知道此刻是不是刚念完一段、正等他说「接着」——
  // 这两种状态下按钮该显示的字不一样（一个「暂停」、一个「继续听」），
  // 所以整份快照都收下来，不只取 reading 那一个字段。
  const [reading, setReading] = useState(false);
  const [awaiting, setAwaiting] = useState(false);

  useEffect(() => subscribeLessonReading((state) => {
    setReading(state.reading);
    setAwaiting(state.awaiting);
  }), []);

  // 语音播报。朗读这段逻辑放在 utils/lessonSpeech 里，
  // 是为了让「按按钮」和「对着麦克风说一句让它念」念出来的是同一段文本、同一个嗓音。
  // 一次念一段，念完由那一轮会话负责问「接着念下一段吗」。
  //
  // 按钮要分三态，不是两态：
  //   正念着一段   → 「暂停」，按下去停在这儿；
  //   刚念完、等他答 → 「继续听」，按下去往下念一段（不是「暂停」——那会儿没有声音在响，
  //                   显示成暂停他按一下，指望往下听，结果是把这一轮掐了）；
  //   没在念       → 「播报」，从头开始念。
  const toggleSpeech = useCallback(() => {
    if (reading && !awaiting) {
      stopLessonReading();
      return;
    }
    speakLessonFromStartOrContinue(lesson);
  }, [reading, awaiting, lesson]);

  const handleRefresh = async () => {
    setRefreshing(true);
    // 换一篇 = 这篇不念了（停两个出口：浏览器那条和后端语音那条）
    stopLessonReading();
    try {
      await onRefresh();
    } finally {
      setRefreshing(false);
    }
  };

  // 加载中状态 - 骨架屏
  if (loading || (!lesson && !refreshing)) {
    return (
      <div className="daily-lesson-card daily-lesson-loading">
        <div className="daily-lesson-header">
          <span className="daily-lesson-badge">📖 今日养生</span>
        </div>
        <div className="daily-lesson-skeleton">
          <div className="skeleton-line skeleton-title"></div>
          <div className="skeleton-line skeleton-text"></div>
          <div className="skeleton-line skeleton-text"></div>
          <div className="skeleton-line skeleton-text skeleton-text-short"></div>
        </div>
        <div className="daily-lesson-footer">
          <span className="daily-lesson-loading-text">⏳ 正在为您准备今日科普...</span>
        </div>
      </div>
    );
  }

  // 无慢病史 - 引导完善档案
  if (lesson && !lesson.generated && lesson.errorMsg && (lesson.errorMsg.includes('慢性病史') || lesson.errorMsg.includes('慢病史'))) {
    return (
      <div className="daily-lesson-card daily-lesson-prompt">
        <div className="daily-lesson-header">
          <span className="daily-lesson-badge">📖 今日养生</span>
          <span className="daily-lesson-date">{lesson.lessonDate}</span>
        </div>
        <div className="daily-lesson-body">
          <div className="daily-lesson-empty">
            <span className="daily-lesson-empty-icon">📋</span>
            <p className="daily-lesson-empty-title">开启您的今日养生</p>
            <p className="daily-lesson-empty-desc">
              请先完善您的健康档案，包括<strong>慢性病史</strong>信息，我们将为您生成个性化的每日科普文章。
            </p>
            <button
              className="daily-lesson-profile-btn"
              onClick={onGoProfile}
            >
              ✏️ 去完善健康档案
            </button>
          </div>
        </div>
      </div>
    );
  }

  // 生成失败 - 显示错误和重试按钮
  if (lesson && !lesson.generated) {
    return (
      <div className="daily-lesson-card daily-lesson-error">
        <div className="daily-lesson-header">
          <span className="daily-lesson-badge">📖 今日养生</span>
          <span className="daily-lesson-date">{lesson.lessonDate}</span>
        </div>
        <div className="daily-lesson-body">
          <div className="daily-lesson-empty">
            <span className="daily-lesson-empty-icon">🤔</span>
            <p className="daily-lesson-empty-title">科普内容生成中</p>
            <p className="daily-lesson-empty-desc">
              今天的科普暂时还没准备好，点击下方按钮刷新试试。
            </p>
            <button
              className="daily-lesson-retry-btn"
              onClick={handleRefresh}
              disabled={refreshing}
            >
              {refreshing ? '⏳ 正在生成...' : '🔄 重新生成'}
            </button>
          </div>
        </div>
      </div>
    );
  }

  // 正常展示状态
  if (lesson && lesson.generated) {
    return (
      <div className="daily-lesson-card">
        <div className="daily-lesson-header">
          <span className="daily-lesson-badge">📖 今日养生</span>
          <span className="daily-lesson-date">{lesson.lessonDate}</span>
        </div>
        <div className="daily-lesson-body">
          {lesson.chronicDisease && (
            <span className="daily-lesson-disease-tag">
              🏷️ {lesson.chronicDisease}
            </span>
          )}
          {/* 显示也剥一层表情：今天及以前生成的那批课文是带表情存进库的，
              屏幕上也一并去掉，免得"新生成的干净、旧的还带"两种样子并存 */}
          <h3 className="daily-lesson-title">{stripEmoji(lesson.title)}</h3>
          <div className="daily-lesson-content">
            {lesson.content && lesson.content.split('\n')
              .map(line => stripEmoji(line)) // 显示前同样剥掉表情（同标题那条理由）
              .filter(line => line.trim()) // 过滤空行
              .map((line, i) => {
                // 检测【xxx】格式的标题行
                const titleMatch = line.match(/^【(.+?)】(.*)$/);
                if (titleMatch) {
                  return (
                    <div key={i} className="daily-lesson-section">
                      <span className="daily-lesson-section-title">【{titleMatch[1]}】</span>
                      <span className="daily-lesson-section-text">{titleMatch[2]}</span>
                    </div>
                  );
                }
                return <p key={i}>{line}</p>;
              })}
          </div>
        </div>
        <div className="daily-lesson-footer">
          <span className="daily-lesson-attribution">由 DeepSeek AI 生成</span>
          <div className="daily-lesson-footer-actions">
            <button
              className={`daily-lesson-speak-btn ${reading ? 'daily-lesson-speak-btn--active' : ''}`}
              onClick={toggleSpeech}
              title={awaiting ? '继续听下一段' : (reading ? '停止播报' : '语音播报')}
            >
              {awaiting ? '🔊 继续听' : (reading ? '🔊 暂停' : '🔊 播报')}
            </button>
            <button
              className="daily-lesson-refresh-btn"
              onClick={handleRefresh}
              disabled={refreshing}
              title="换一篇"
            >
              {refreshing ? '⏳' : '🔄'} 换一篇
            </button>
          </div>
        </div>
      </div>
    );
  }

  return null;
}

export default DailyLessonCard;
