import React, { useState, useEffect, useCallback } from 'react';
import { useToast } from './Toast';
import { frequencyOptionsWith } from '../utils/drugFrequency';

/**
 * 本地日期 → 「yyyy-MM-dd」。
 * <p>
 * <b>为什么不用 {@code toISOString()}</b>：那是 UTC。北京时间 0~8 点这段时间，
 * UTC 还停在昨天，老人凌晨或清早填「今天」，存进去会变成昨天 ——
 * 于是"开始服药日期"凭空早一天，间隔服药的格子跟着全错位。
 */
const toDateInput = (d) =>
  `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;

/** 「yyyy-MM-dd」往后推一个月，仍按本地日历算（setMonth 会自动收口 8/31 → 9/30） */
const plusOneMonth = (yyyyMmDd) => {
  const d = new Date(`${yyyyMmDd}T00:00:00`);
  d.setMonth(d.getMonth() + 1);
  return toDateInput(d);
};

/** 药箱里的「1片」「0.5 袋」→ 数值 + 单位；认不出来就把数值栏留空，让老人自己填 */
const parseDosage = (raw) => {
  if (!raw || !raw.trim()) {
    return { amount: '', unit: '片' };
  }
  const m = /^([0-9]+(?:\.[0-9]+)?)\s*(.*)$/.exec(raw.trim());
  if (!m) {
    // 药箱里可能是 AI 写下的「一次一片」这类整句话。硬塞进只收数字的框里，
    // 老人既改不动也删不干净 —— 干脆留空，等他填一个能算的数。
    return { amount: '', unit: '片' };
  }
  return { amount: m[1], unit: m[2] || '片' };
};

/** 剂量单位（加药页撤掉那一栏后，这里是全前端唯一一份） */
const DOSAGE_UNIT_OPTIONS = [
  '片', '粒', '丸', '颗', '胶囊', '锭',
  '瓶', '支', '盒', '袋',
  'ml', 'g', 'mg', 'μg',
  '滴', '喷', '口服液', '糖浆', '溶液',
  '贴', '膏', '软膏', '凝胶', '栓', '针'
];

/**
 * 添加到用药日历弹窗组件。
 * <p>
 * <b>这里是"打算怎么吃"的唯一入口（2026-09-24 少爷口径）</b>：
 * 药箱只回答"家里有没有这盒药"（可能只是备用、也可能答不出一次几片），
 * 「每次用量 / 用药频率 / 从哪天吃到哪天」都在这一刻填 ——
 * 详细页照旧显示，但不在"加入药箱"那一步问。
 */
function AddToPlanModal({ drug, onClose, onSubmit }) {
  const { showToast } = useToast();

  /**
   * 哪几顿 —— 预填药箱上记着的（V20）。
   * <p>
   * 「一天两次」只说了几顿，没说哪两顿（早上+晚上 / 中午+晚上都可能），所以这是他选过的事。
   * 与日期相反、和频率/用量一样，**要带出来**：老人第二次进来看到上次勾的那几顿，
   * 才敢直接提交。<b>列子里没有（老数据、或从没问过他）就还是空勾选</b>，
   * 与他之前每次进来看到的一样。
   */
  const initialSlots = (drug?.timeSlots || '').split(',').map(s => s.trim()).filter(Boolean);
  const [selectedTimeSlots, setSelectedTimeSlots] = useState(initialSlots);

  /**
   * 从哪天吃到哪天。
   * <p>
   * <b>预填规则（2026-09-24 少爷口径）</b>：药箱里已经有一个<b>还没开始的疗程</b>
   * （开始日 = 今天或以后）→ 就把药箱里那串日期带出来。
   * 理由是少爷举的那个例子：他病情加重要把疗程提前，打开弹窗看到的应该是
   * 「10月1日 吃到 10月30日」这个正在生效的安排；他改成 9/23~10/23 一提交，
   * 开始和结束就一起提前 —— 那是他<b>看着旧值主动改的</b>，不是系统替他改的。
   * <p>
   * 反过来说，若药箱里没有未开始的疗程（备用药、或上一疗程已经开完了），
   * 就固定预填「今天 / 今天+1个月」。<b>刻意不带出已过期的旧区间</b>：
   * 带出来他又不改，后端会得到一个全在过去的空区间，铺不出任何一行，
   * 他却以为自己已经安排好了。
   */
  const todayStr = toDateInput(new Date());
  const initialRange = (() => {
    const boxStart = drug?.startDate || '';
    if (boxStart && boxStart >= todayStr) {
      return { start: boxStart, end: drug?.endDate || plusOneMonth(boxStart) };
    }
    return { start: todayStr, end: plusOneMonth(todayStr) };
  })();

  const [startDate, setStartDate] = useState(initialRange.start);
  const [endDate, setEndDate] = useState(initialRange.end);

  /**
   * 每次用量 / 用药频率：预填药箱里已有的值。
   * <p>
   * 与日期相反，这两个<b>要带出来</b>：它们是"这盒药怎么吃"，是这盒药的属性；
   * 老人第二次进来看到上次填的值，才敢直接提交。日期是"这一次的疗程"，每次重定。
   */
  const initialDosage = parseDosage(drug?.dosage);
  const [dosageAmount, setDosageAmount] = useState(initialDosage.amount);
  const [dosageUnit, setDosageUnit] = useState(initialDosage.unit);
  const [frequency, setFrequency] = useState(drug?.frequency || '');

  const timeSlotOptions = [
    { value: 'morning', label: '早上', time: '08:00', icon: '🌅' },
    { value: 'noon', label: '中午', time: '12:00', icon: '☀️' },
    { value: 'evening', label: '晚上', time: '18:00', icon: '🌆' },
    { value: 'before_bed', label: '睡前', time: '21:00', icon: '🌙' }
  ];

  /**
   * 根据频率确定应该选择的时间段数量。
   * <p>
   * 频率为空时返回 {@code null} = <b>不限时段数</b>：老人没说一天几次，
   * 就按他自己勾的几顿来，系统不替他规定"一天只能吃一次"。
   */
  const getRequiredSlotCount = () => {
    if (!frequency) return null;

    const freq = frequency.toLowerCase();

    // 间隔服药（两天吃一次 / 三天吃一次）：**一天只吃一次**，只是有的天不吃。
    // 必须判在「两次 / 三次」之前 —— 这两个词里带的是<b>间隔</b>而不是一天几次。
    if (freq.includes('两天') || freq.includes('三天') || freq.includes('隔天') || freq.includes('隔日')) {
      return 1;
    }

    if (freq.includes('四次') || freq.includes('4次')) {
      return 4;
    } else if (freq.includes('三次') || freq.includes('3次')) {
      return 3;
    } else if (freq.includes('两次') || freq.includes('2次') || freq.includes('一日二')) {
      return 2;
    } else {
      return 1;
    }
  };

  const requiredSlotCount = getRequiredSlotCount();

  /** 时段数量是否合格；不限数量时只要至少勾一顿 */
  const slotCountOk =
    requiredSlotCount == null
      ? selectedTimeSlots.length >= 1
      : selectedTimeSlots.length === requiredSlotCount;

  // 切换时间段选择
  const toggleTimeSlot = (value) => {
    setSelectedTimeSlots(prev => {
      if (prev.includes(value)) {
        return prev.filter(slot => slot !== value);
      } else {
        if (requiredSlotCount != null && prev.length >= requiredSlotCount) {
          showToast(`根据您的用药频率，最多只能选择 ${requiredSlotCount} 个时段`, 'warning');
          return prev;
        }
        return [...prev, value];
      }
    });
  };

  // 提交
  const handleSubmit = () => {
    if (!startDate || !endDate) {
      showToast('请填写开始和结束服药日期', 'warning');
      return;
    }
    // 结束不能早于开始：早于开始的话「从哪天吃到哪」是空区间，
    // 后端铺不出任何一行日历，老人却以为自己已经安排好了
    if (endDate < startDate) {
      showToast('结束服药日期不能早于开始服药日期', 'warning');
      return;
    }
    if (selectedTimeSlots.length === 0) {
      showToast('请至少选择一个服药时间段', 'warning');
      return;
    }
    if (!slotCountOk) {
      showToast(`根据您的用药频率，请选择恰好 ${requiredSlotCount} 个服药时间段`, 'warning');
      return;
    }
    onSubmit(selectedTimeSlots, {
      startDate,
      endDate,
      // 没说频率就留空串，后端按"每天"处理（时段是他自己勾的，够用了）
      frequency: frequency || '',
      // 没填用量也留空：编一个"一次1片"会跟真实吃法对不上，还会被当成库存扣减的依据
      dosage: dosageAmount ? `${dosageAmount}${dosageUnit}` : ''
    });
  };

  // 根据频率自动推荐时间段
  const getRecommendedSlots = useCallback(() => {
    if (!frequency) return [];

    const freq = frequency.toLowerCase();

    // 间隔服药：一天一次、排早上。「今天该不该吃」由后端按「开始服药日期」数格子判定
    // （DrugBoxSlotParser.dueOn），前端这里只管时段 —— 跟后端 inferTimeSlots 的口径一致。
    if (freq.includes('两天') || freq.includes('三天') || freq.includes('隔天') || freq.includes('隔日')) {
      return ['morning'];
    }

    if (freq.includes('四次') || freq.includes('4次')) {
      return ['morning', 'noon', 'evening', 'before_bed'];
    } else if (freq.includes('三次') || freq.includes('3次')) {
      return ['morning', 'noon', 'evening'];
    } else if (freq.includes('两次') || freq.includes('2次') || freq.includes('一日二')) {
      return ['morning', 'evening'];
    } else if (freq.includes('一次') || freq.includes('1次') || freq.includes('每日') || freq.includes('qd')) {
      if (freq.includes('睡前') || freq.includes('晚上') || freq.includes('qn')) {
        return ['before_bed'];
      } else if (freq.includes('中午') || freq.includes('下午')) {
        return ['noon'];
      } else {
        return ['morning'];
      }
    }

    return [];
  }, [frequency]);

  /**
   * 初始化推荐选择。
   * <p>
   * 依赖里带着 {@code frequency}：老人一改频率，一天吃几次就变了，
   * 已勾的时段必须跟着重算 —— 否则「改成一天两次」之后他还只勾着早上，
   * 提交时会被"请选择恰好 2 个时段"挡住，却看不出是频率改了。
   * 这也意味着改频率会覆盖他已勾的时段，所以频率这一栏放在时段<b>上面</b>。
   */
  useEffect(() => {
    const recommendedSlots = getRecommendedSlots();
    setSelectedTimeSlots(recommendedSlots);
  }, [getRecommendedSlots]);

  return (
    <div className="modal-overlay" onClick={onClose}>
      <div
        className="modal-content"
        onClick={(e) => e.stopPropagation()}
        style={{ maxWidth: '500px', maxHeight: '90vh', overflowY: 'auto' }}
      >
        {/* 弹窗头部 */}
        <div className="modal-header">
          <h3 className="modal-title">📅 添加到用药日历</h3>
          <button className="modal-close-btn" onClick={onClose}>✕</button>
        </div>

        {/* 弹窗内容 */}
        <div className="modal-body">
          {/* 药品信息 */}
          <div style={{
            background: 'var(--bg-light)',
            padding: '16px',
            borderRadius: '12px',
            marginBottom: '24px'
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
              <span style={{ fontSize: '32px' }}>💊</span>
              <div>
                <h4 style={{ margin: 0, fontSize: '18px', fontWeight: 'bold', color: 'var(--text-dark)' }}>
                  {drug.name}
                </h4>
                <p style={{ margin: '4px 0 0 0', fontSize: '14px', color: 'var(--text-light)' }}>
                  规格：{drug.spec}
                </p>
              </div>
            </div>
          </div>

          {/* 服药起止日期（2026-09-23 从"加药进药箱"搬到这里） */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              display: 'block',
              fontSize: '16px',
              fontWeight: 'bold',
              marginBottom: '12px',
              color: 'var(--text-dark)'
            }}>
              从哪天开始、吃到哪天：
            </label>

            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px' }}>
              <div>
                <div style={{ fontSize: '14px', color: 'var(--text-light)', marginBottom: '6px' }}>
                  开始服药日期
                </div>
                <input
                  type="date"
                  value={startDate}
                  onChange={(e) => setStartDate(e.target.value)}
                  style={{
                    width: '100%',
                    padding: '14px 16px',
                    fontSize: '16px',
                    border: '2px solid #e0e0e0',
                    borderRadius: '12px',
                    outline: 'none',
                    background: 'white',
                    fontFamily: 'inherit',
                    boxSizing: 'border-box'
                  }}
                />
              </div>

              <div>
                <div style={{ fontSize: '14px', color: 'var(--text-light)', marginBottom: '6px' }}>
                  结束服药日期
                </div>
                <input
                  type="date"
                  value={endDate}
                  min={startDate}
                  onChange={(e) => setEndDate(e.target.value)}
                  style={{
                    width: '100%',
                    padding: '14px 16px',
                    fontSize: '16px',
                    border: '2px solid #e0e0e0',
                    borderRadius: '12px',
                    outline: 'none',
                    background: 'white',
                    fontFamily: 'inherit',
                    boxSizing: 'border-box'
                  }}
                />
              </div>
            </div>

            <div style={{ fontSize: '14px', color: 'var(--text-light)', marginTop: '8px' }}>
              默认从今天开始，吃一个月；到期就不再提醒了，可以改。
            </div>
          </div>

          {/* 每次用量 + 用药频率（2026-09-24 从"加药进药箱"搬到这里） */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              display: 'block',
              fontSize: '16px',
              fontWeight: 'bold',
              marginBottom: '12px',
              color: 'var(--text-dark)'
            }}>
              怎么吃：
            </label>

            {/* 每次用量 */}
            <div style={{ fontSize: '14px', color: 'var(--text-light)', marginBottom: '6px' }}>
              每次用量（选填）
            </div>
            <div style={{ display: 'flex', gap: '12px', alignItems: 'center', marginBottom: '16px' }}>
              <input
                type="text"
                value={dosageAmount}
                onChange={(e) => {
                  const value = e.target.value;
                  // 只允许数字和小数点：这一栏的值要能算，库存扣减按它扣
                  if (/^[0-9]*\.?[0-9]*$/.test(value)) {
                    setDosageAmount(value);
                  }
                }}
                placeholder="如：1"
                style={{
                  flex: 1,
                  padding: '14px 16px',
                  fontSize: '16px',
                  border: '2px solid #e0e0e0',
                  borderRadius: '12px',
                  outline: 'none',
                  background: 'white',
                  fontFamily: 'inherit',
                  boxSizing: 'border-box'
                }}
              />
              <span style={{ fontSize: '18px', color: '#6B6B6B' }}>×</span>
              <select
                value={dosageUnit}
                onChange={(e) => setDosageUnit(e.target.value)}
                style={{
                  flex: 1,
                  padding: '14px 16px',
                  fontSize: '16px',
                  border: '2px solid #e0e0e0',
                  borderRadius: '12px',
                  outline: 'none',
                  background: 'white',
                  fontFamily: 'inherit',
                  boxSizing: 'border-box',
                  cursor: 'pointer'
                }}
              >
                {DOSAGE_UNIT_OPTIONS.map(unit => (
                  <option key={unit} value={unit}>{unit}</option>
                ))}
              </select>
            </div>

            {/* 用药频率 */}
            <div style={{ fontSize: '14px', color: 'var(--text-light)', marginBottom: '6px' }}>
              用药频率（选填）
            </div>
            <select
              value={frequency}
              onChange={(e) => setFrequency(e.target.value)}
              style={{
                width: '100%',
                padding: '14px 16px',
                fontSize: '16px',
                border: '2px solid #e0e0e0',
                borderRadius: '12px',
                outline: 'none',
                background: 'white',
                fontFamily: 'inherit',
                boxSizing: 'border-box',
                cursor: 'pointer'
              }}
            >
              <option value="">-- 没说 / 每天 --</option>
              {frequencyOptionsWith(frequency).map((freq) => (
                <option key={freq} value={freq}>{freq}</option>
              ))}
            </select>
          </div>

          {/* 时间段选择 */}
          <div>
            <label style={{
              display: 'block',
              fontSize: '16px',
              fontWeight: 'bold',
              marginBottom: '12px',
              color: 'var(--text-dark)'
            }}>
              {requiredSlotCount == null
                ? '选择服药时间段（可多选）：'
                : `选择服药时间段（请选择 ${requiredSlotCount} 个时段）：`}
            </label>

            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px' }}>
              {timeSlotOptions.map(option => {
                const isSelected = selectedTimeSlots.includes(option.value);
                const isDisabled = !isSelected && requiredSlotCount != null
                  && selectedTimeSlots.length >= requiredSlotCount;

                return (
                  <div
                    key={option.value}
                    onClick={() => !isDisabled && toggleTimeSlot(option.value)}
                    style={{
                      border: `2px solid ${isSelected ? 'var(--tech-blue)' : (isDisabled ? '#f0f0f0' : '#e0e0e0')}`,
                      borderRadius: '12px',
                      padding: '16px',
                      cursor: isDisabled ? 'not-allowed' : 'pointer',
                      transition: 'all 0.2s ease',
                      background: isSelected ? '#e8f4fd' : (isDisabled ? '#fafafa' : 'white'),
                      textAlign: 'center',
                      userSelect: 'none',
                      opacity: isDisabled ? 0.5 : 1,
                      position: 'relative'
                    }}
                  >
                    <div style={{ fontSize: '24px', marginBottom: '4px' }}>{option.icon}</div>
                    <div style={{
                      fontSize: '16px',
                      fontWeight: isSelected ? 'bold' : 'normal',
                      color: isSelected ? 'var(--tech-blue)' : 'var(--text-dark)'
                    }}>
                      {option.label}
                    </div>
                    <div style={{ fontSize: '14px', color: 'var(--text-light)', marginTop: '2px' }}>
                      {option.time}
                    </div>
                    {isSelected && (
                      <div style={{
                        position: 'absolute',
                        top: '6px',
                        right: '6px',
                        width: '20px',
                        height: '20px',
                        background: 'var(--tech-blue)',
                        borderRadius: '50%',
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'center',
                        color: 'white',
                        fontSize: '12px'
                      }}>✓</div>
                    )}
                  </div>
                );
              })}
            </div>
          </div>

          {/* 已选提示 */}
          <div style={{
            marginTop: '16px',
            padding: '12px',
            background: slotCountOk ? '#e8f5e9' : '#fff3e0',
            borderRadius: '8px',
            fontSize: '14px',
            color: slotCountOk ? '#2e7d32' : '#e65100'
          }}>
            {slotCountOk ? (
              <>✓ 已选择 {selectedTimeSlots.length} 个时段：{selectedTimeSlots.map(slot =>
                timeSlotOptions.find(opt => opt.value === slot)?.label
              ).join('、')}</>
            ) : (
              <>⚠ 请选择恰好 {requiredSlotCount} 个时段（已选 {selectedTimeSlots.length}/{requiredSlotCount}）</>
            )}
          </div>
        </div>

        {/* 弹窗底部按钮 */}
        <div className="modal-footer" style={{ display: 'flex', gap: '12px', justifyContent: 'flex-end' }}>
          <button
            className="btn btn-secondary btn-large"
            onClick={onClose}
            style={{ flex: 1 }}
          >
            取消
          </button>
          <button
            className="btn btn-primary btn-large"
            onClick={handleSubmit}
            disabled={!slotCountOk}
            style={{ flex: 1 }}
          >
            {requiredSlotCount == null
              ? `确认添加 (${selectedTimeSlots.length})`
              : `确认添加 (${selectedTimeSlots.length}/${requiredSlotCount})`}
          </button>
        </div>
      </div>
    </div>
  );
}

export default AddToPlanModal;
