import React, { useState, useEffect } from 'react';
import { useToast } from '../Toast';
import { guardianApi } from '../../utils/guardianApi';
import { getEventTypeLabel, formatTime } from '../../utils/guardianHelpers';
import './guardian.css';

function GuardianElderDetail({ elderId, onBack }) {
  const { showToast } = useToast();
  const [elder, setElder] = useState(null);
  const [events, setEvents] = useState([]);
  const [expiringDrugs, setExpiringDrugs] = useState([]);
  const [medPlan, setMedPlan] = useState(null);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState('');
  const [showUnbindConfirm, setShowUnbindConfirm] = useState(false);
  const [isUnbinding, setIsUnbinding] = useState(false);
  // 「老人已经补服」正在提交的那一行（防连点）
  const [submittingPlanId, setSubmittingPlanId] = useState(null);
  // 待二次确认的那一行 planId
  const [lateTakenTarget, setLateTakenTarget] = useState(null);

  // 「老人已经补服」—— 与通知页同一个动作，同一个确认
  const handleLateTaken = async (planId) => {
    setLateTakenTarget(null);
    setSubmittingPlanId(planId);
    try {
      const data = await guardianApi.confirmLateTaken(elderId, planId);
      if (data.code === 200) {
        showToast(data.message || '已记下：这顿药算补服，不会计入按时服药率', 'success');
        await loadMedPlan();
      } else {
        showToast(data.message || '操作失败', 'error');
      }
    } catch (e) { showToast(e.message || '网络连接失败', 'error'); }
    finally { setSubmittingPlanId(null); }
  };

  const loadElderDetail = async () => {
    try {
      const data = await guardianApi.getElderDetail(elderId);
      if (data.code === 200) setElder(data.data);
    } catch {}
  };

  const loadEvents = async () => {
    try {
      const data = await guardianApi.getElderEvents(elderId);
      if (data.code === 200) setEvents(data.data || []);
    } catch {}
  };

  const loadExpiringDrugs = async () => {
    try {
      const data = await guardianApi.getExpiringDrugs(elderId);
      if (data.code === 200) setExpiringDrugs(data.data || []);
    } catch {}
  };

  const loadMedPlan = async () => {
    try {
      const data = await guardianApi.getMedicationPlan(elderId);
      if (data.code === 200) setMedPlan(data.data);
    } catch {}
  };

  const loadAllData = async () => {
    setIsLoading(true); setError('');
    try { await Promise.all([loadElderDetail(), loadEvents(), loadExpiringDrugs(), loadMedPlan()]); }
    catch { setError('加载失败'); }
    finally { setIsLoading(false); }
  };

  useEffect(() => {
    if (elderId) loadAllData();
    // These loaders are local to this screen and always use the current elderId.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [elderId]);

  const handleResolveEvent = async (eventId) => {
    try {
      const data = await guardianApi.resolveEvent(eventId);
      if (data.code === 200) {
        setEvents(prev => prev.map(e => e.eventId === eventId ? { ...e, status: 'resolved' } : e));
        showToast('已标记为处理', 'success');
      } else {
        showToast(data.message || '操作失败', 'error');
      }
    } catch (e) { showToast(e.message || '网络连接失败', 'error'); }
  };

  const handleUnbind = async () => {
    setIsUnbinding(true);
    try {
      const data = await guardianApi.unbindElder(elderId);
      if (data.code === 200) {
        showToast('解绑成功', 'success');
        onBack(true);
      } else {
        showToast(data.message || '解绑失败', 'error');
      }
    } catch (e) { showToast(e.message || '网络连接失败', 'error'); }
    finally { setIsUnbinding(false); setShowUnbindConfirm(false); }
  };

  const getStatusStyle = (status) => {
    switch (status) {
      case 'taken': case 'completed': return { bg: 'var(--success-light)', color: 'var(--success)', label: '已服用' };
      case 'pending': return { bg: 'var(--warn-light)', color: 'var(--warn)', label: '待服用' };
      case 'missed': return { bg: 'var(--danger-light)', color: 'var(--danger)', label: '已漏服' };
      // 补服：老人晚吃了、家属确认了。不与「已服用」同色 —— 它不是按时
      case 'late_taken': return { bg: '#e8f0fe', color: '#3b6fb6', label: '已补服（家属确认）' };
      case 'skipped': return { bg: 'var(--warn-light)', color: 'var(--warn)', label: '已跳过' };
      default: return { bg: '#f5f5f5', color: '#999', label: status };
    }
  };

  /**
   * 「用药提醒」那条线的状态色。
   * ⚠️ 与上面 getStatusStyle（用药日历那条线）**不是一套码**：
   * 日历线是 taken / late_taken / missed / pending，提醒线是 done / missed / pending ——
   * 混用会把「已完成」显示成「待服用」。所以单独一个映射，别图省事合并。
   * statusLabel 后端已经给好（已完成 / 已漏掉 / 进行中），优先用它。
   */
  const getReminderStatusStyle = (status) => {
    switch (status) {
      case 'done': return { bg: 'var(--success-light)', color: 'var(--success)', label: '已完成' };
      case 'missed': return { bg: 'var(--danger-light)', color: 'var(--danger)', label: '已漏掉' };
      case 'pending': return { bg: 'var(--warn-light)', color: 'var(--warn)', label: '进行中' };
      default: return { bg: '#f5f5f5', color: '#999', label: status };
    }
  };

  if (isLoading) return <div className="g-loading"><div className="g-spinner"></div><p>加载中...</p></div>;
  if (error) return <div className="g-error"><p>{error}</p><button className="g-btn g-btn-primary" onClick={loadAllData}>重新加载</button></div>;

  // 「用药提醒」那条线（今日）—— 后端算好下发，前端只显示。
  // 老后端 / 老缓存里没有这两个键，一律兜底成空，不许直接取 .xxx 造成白屏。
  const reminderItems = (medPlan && medPlan.reminderItems) || [];
  const reminderStats = (medPlan && medPlan.reminderStats) || null;

  return (
    <div>
      <button className="g-btn g-btn-back" onClick={onBack}>&larr; 返回</button>

      {elder && (
        <div className="g-detail-card">
          <div className="g-detail-top">
            <span className="g-detail-avatar">
              <svg width="40" height="40" viewBox="0 0 24 24" fill={elder.gender === '女' ? '#E88BA8' : '#5B9BD5'}>
                <path d="M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z"/>
              </svg>
            </span>
            <div className="g-detail-info">
              <h2>{elder.realName}</h2>
              <p>{elder.age}岁 · {elder.gender}</p>
              <p>健康状态：{elder.healthStatus || '正常'}</p>
            </div>
            <button className="g-btn g-btn-danger" onClick={() => setShowUnbindConfirm(true)}>解绑</button>
          </div>
        </div>
      )}

      {showUnbindConfirm && (
        <div className="g-confirm-mask">
          <div className="g-confirm-box">
            <h3>确认解绑</h3>
            <p>确定要解除与 <strong>{elder?.realName}</strong> 的监护关系吗？解绑后将无法查看该老人信息。</p>
            <div className="g-confirm-actions">
              <button className="g-btn g-btn-text" onClick={() => setShowUnbindConfirm(false)} disabled={isUnbinding}>取消</button>
              <button className="g-btn g-btn-danger" onClick={handleUnbind} disabled={isUnbinding}>
                {isUnbinding ? '...' : '确认解绑'}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 二次确认：补服是终态，记错了改不回来 */}
      {lateTakenTarget && (
        <div className="g-confirm-mask">
          <div className="g-confirm-box">
            <h3>确认老人已经补服？</h3>
            <p>
              记下后这顿药算<strong>补服</strong>，<strong>不会计入按时服药率</strong>，记下后也不能撤销。
            </p>
            <div className="g-confirm-actions">
              <button className="g-btn g-btn-text" onClick={() => setLateTakenTarget(null)} disabled={!!submittingPlanId}>
                取消
              </button>
              <button className="g-btn g-btn-primary" onClick={() => handleLateTaken(lateTakenTarget)} disabled={!!submittingPlanId}>
                {submittingPlanId ? '...' : '确认补服'}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 今日用药计划 */}
      <div className="g-section">
        <h3 className="g-section-title">今日用药计划</h3>
        {medPlan && medPlan.totalCount > 0 ? (
          <div>
            {/* 进度概览 */}
            <div className="g-med-progress-card">
              <div className="g-med-progress-bar-wrap">
                <div className="g-med-progress-bar" style={{ width: medPlan.progressPercent + '%' }}></div>
              </div>
              <div className="g-med-progress-stats">
                <span>已完成 <strong>{medPlan.takenCount}</strong>/{medPlan.totalCount}</span>
                <span>{medPlan.progressPercent}%</span>
              </div>
              <div className="g-med-progress-detail">
                {medPlan.takenCount > 0 && <span className="g-med-stat g-med-stat-ok">已服 {medPlan.takenCount}</span>}
                {medPlan.pendingCount > 0 && <span className="g-med-stat g-med-stat-pending">待服 {medPlan.pendingCount}</span>}
                {medPlan.missedCount > 0 && <span className="g-med-stat g-med-stat-miss">漏服 {medPlan.missedCount}</span>}
                {medPlan.lateTakenCount > 0 && (
                  <span className="g-med-stat" style={{ background: '#e8f0fe', color: '#3b6fb6' }}>
                    补服 {medPlan.lateTakenCount}
                  </span>
                )}
              </div>
            </div>
            {/* 用药明细列表 */}
            <div className="g-med-plan-list">
              {medPlan.items.map((item) => {
                const st = getStatusStyle(item.status);
                return (
                  <div key={item.planId} className="g-med-plan-item">
                    <div className="g-med-plan-left">
                      <span className="g-med-plan-slot">{item.timeSlotLabel}</span>
                    </div>
                    <div className="g-med-plan-center">
                      <span className="g-med-plan-name">{item.drugName}</span>
                      <span className="g-med-plan-spec">
                        {[item.specification, item.dosageAtTime].filter(Boolean).join(' · ')}
                      </span>
                    </div>
                    <span className="g-med-plan-status" style={{ background: st.bg, color: st.color }}>
                      {st.label}
                    </span>
                    {/* 次入口：家属是看着"这一行写着漏服"才点进来的 */}
                    {item.status === 'missed' && (
                      <button
                        className="g-btn g-btn-sm g-btn-primary"
                        style={{ marginLeft: 8 }}
                        onClick={() => setLateTakenTarget(item.planId)}
                        disabled={submittingPlanId === item.planId}
                      >
                        {submittingPlanId === item.planId ? '...' : '老人已经补服'}
                      </button>
                    )}
                  </div>
                );
              })}
            </div>
          </div>
        ) : (
          <div className="g-empty-sm">今日暂无用药计划</div>
        )}
      </div>

      {/* 今日用药提醒 —— 与上面的用药日历**并排的另一条线**（少爷 2026-09-25 方案 §六 B / §七 #12）。
          医生开的一包混搭药进不了药箱、只在这条线上，不摆这一组，家属就少看一半医嘱。
          ⚠️ 这条线**只读** —— 提醒的完成只能由老人自己确认，家属端不摆任何按钮。 */}
      <div className="g-section">
        <h3 className="g-section-title">今日用药提醒</h3>
        {reminderItems.length > 0 ? (
          <div>
            {reminderStats && (
              <div className="g-med-progress-detail" style={{ marginBottom: 12 }}>
                <span className="g-med-stat" style={{ background: '#e8f0fe', color: '#3b6fb6' }}>
                  完成 {reminderStats.doneCount || 0}/{reminderStats.totalCount || 0}
                </span>
                {reminderStats.missedCount > 0 && (
                  <span className="g-med-stat g-med-stat-miss">漏掉 {reminderStats.missedCount}</span>
                )}
                {reminderStats.inProgressCount > 0 && (
                  <span className="g-med-stat g-med-stat-pending">未到点 {reminderStats.inProgressCount}</span>
                )}
              </div>
            )}
            <div className="g-med-plan-list">
              {reminderItems.map((item, idx) => {
                const st = getReminderStatusStyle(item.status);
                const title = item.drugName || item.content || '用药提醒';
                const sub = item.drugName && item.content ? item.content : '';
                return (
                  <div key={`${item.reminderId}-${item.dueTime}-${idx}`} className="g-med-plan-item">
                    <div className="g-med-plan-left">
                      <span className="g-med-plan-slot">{item.dueTime}</span>
                    </div>
                    <div className="g-med-plan-center">
                      <span className="g-med-plan-name">{title}</span>
                      {sub && <span className="g-med-plan-spec">{sub}</span>}
                    </div>
                    <span className="g-med-plan-status" style={{ background: st.bg, color: st.color }}>
                      {item.statusLabel || st.label}
                    </span>
                  </div>
                );
              })}
            </div>
          </div>
        ) : (
          <div className="g-empty-sm">今日暂无用药提醒</div>
        )}
      </div>

      <div className="g-section">
        <h3 className="g-section-title">紧急事件</h3>
        {events.length === 0 ? (
          <div className="g-empty-sm">暂无紧急事件</div>
        ) : (
          <div className="g-event-list">
            {events.map((event) => (
              <div key={event.eventId} className={`g-event-item ${event.status === 'resolved' ? 'g-event-resolved' : 'g-event-pending'}`}>
                <div className="g-event-top">
                  <span className="g-event-type">{getEventTypeLabel(event.eventType)}</span>
                  <span className={`g-event-status ${event.status === 'resolved' ? 's-ok' : 's-err'}`}>
                    {event.status === 'resolved' ? '已处理' : '待处理'}
                  </span>
                </div>
                <div className="g-event-body">
                  <p>{event.description}</p>
                  <p className="g-event-time">{formatTime(event.createdAt)}</p>
                </div>
                {event.status !== 'resolved' && (
                  <button className="g-btn g-btn-sm g-btn-primary" onClick={() => handleResolveEvent(event.eventId)} style={{marginTop:8}}>
                    标记已处理
                  </button>
                )}
              </div>
            ))}
          </div>
        )}
      </div>

      <div className="g-section">
        <h3 className="g-section-title">临期药品</h3>
        {expiringDrugs.length === 0 ? (
          <div className="g-empty-sm">暂无临期药品</div>
        ) : (
          <div className="g-drug-list">
            {expiringDrugs.map((drug) => (
              <div key={drug.drugId} className="g-drug-item">
                <div className="g-drug-top">
                  <span className="g-drug-name">{drug.drugName}</span>
                  <span className={`g-drug-tag ${drug.status === 'expired' ? 'g-tag-err' : 'g-tag-warn'}`}>
                    {drug.status === 'expired' ? '已过期' : '即将过期'}
                  </span>
                </div>
                <div className="g-drug-body">
                  <p>有效期至：{drug.expiryDate}</p>
                  <p>剩余天数：<strong>{drug.remainingDays}</strong> 天</p>
                  <p>剩余数量：{drug.remainingQuantity}</p>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}

export default GuardianElderDetail;
