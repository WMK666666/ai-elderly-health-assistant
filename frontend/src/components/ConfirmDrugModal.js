import React, { useState, useEffect } from 'react';
import { useToast } from './Toast';

/**
 * 确认药品信息弹窗组件
 * 用于在用药说明页面添加药品时，让用户确认或修改药品信息
 */
function ConfirmDrugModal({ onClose, onConfirm, drugInfo, userId }) {
  const { showToast } = useToast();

  // 计算默认有效期（1年后）
  const getDefaultExpiryDate = () => {
    const oneYearLater = new Date();
    oneYearLater.setFullYear(oneYearLater.getFullYear() + 1);
    return oneYearLater.toISOString().split('T')[0];
  };

  // 表单状态：只剩"家里有没有这盒药"该问的两项。
  // 「每次用量 / 服药频率 / 起止服药日期」2026-09-24 起都不在这里填（少爷口径）——
  // 它们属于「加入用药日历」那一刻（AddToPlanModal）。
  const [expiryDate, setExpiryDate] = useState(getDefaultExpiryDate());
  const [totalQuantity, setTotalQuantity] = useState('30');
  const [isSubmitting, setIsSubmitting] = useState(false);

  // 初始化表单数据：只预填「药品库/识别结果带过来的总量」。
  //
  // 原先这里还会把「今天 ~ 3 个月后」塞进 startDate/endDate 一起提交 ——
  // 2026-09-24 起不再这么做（少爷口径）：药箱里记的可能是一盒还没打算吃的备用药，
  // 替它编一个"从今天吃到三个月后"，等于系统替老人决定了什么时候开始吃药。
  // 频率（drugInfo.frequency / drugInfo.usage）与用量也不再预填：这两栏已经不在这张表上。
  useEffect(() => {
    const oneYearLater = new Date();
    oneYearLater.setFullYear(oneYearLater.getFullYear() + 1);
    setExpiryDate(oneYearLater.toISOString().split('T')[0]);

    if (drugInfo && drugInfo.totalQuantity) {
      setTotalQuantity(drugInfo.totalQuantity.toString());
    }
  }, [drugInfo]);

  // 处理确认
  const handleConfirm = async () => {
    // 验证必填字段
    if (!totalQuantity) {
      showToast('请输入药品总数量', 'warning');
      return;
    }

    setIsSubmitting(true);

    try {
      // 构造药品数据
      const drugData = {
        drugId: drugInfo.drugId,
        name: drugInfo.name || drugInfo.genericName,  // 修复：始终传递药品名称
        spec: drugInfo.specification || drugInfo.spec,
        manufacturer: drugInfo.manufacturer,
        // 不带 dosage / frequency / startDate / endDate：这一步只把药记进药箱，
        // 「怎么吃、从哪天吃到哪天」在「加入用药日历」里填（2026-09-24 少爷口径）。
        // ★ 原先这里还在硬传「今天 ~ 3 个月后」的 startDate/endDate，是上一轮撤表单时漏掉的一半：
        //   表格上不显示了、数据却照旧写进药箱 —— 老人会在毫不知情的情况下"从今天开始吃药"。
        expiryDate: expiryDate,
        totalQuantity: parseInt(totalQuantity),
        note: drugInfo.note
      };

      // 调用确认回调
      await onConfirm(drugData);
      
      // 关闭弹窗
      onClose();
    } catch (error) {
      console.error('添加药品失败:', error);
      showToast('添加失败，请稍后重试', 'error');
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div style={{
      position: 'fixed',
      top: 0,
      left: 0,
      right: 0,
      bottom: 0,
      backgroundColor: 'rgba(0, 0, 0, 0.5)',
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'center',
      zIndex: 1000
    }}>
      <div style={{
        backgroundColor: 'white',
        borderRadius: '24px',
        padding: '32px',
        width: '90%',
        maxWidth: '600px',
        maxHeight: '90vh',
        overflowY: 'auto',
        boxShadow: '0 20px 60px rgba(0, 0, 0, 0.3)'
      }}>
        {/* 标题 */}
        <div style={{
          textAlign: 'center',
          marginBottom: '24px'
        }}>
          <h2 style={{
            fontSize: '28px',
            fontWeight: 'bold',
            color: '#2C3E50',
            margin: '0 0 8px 0'
          }}>
            📦 确认添加到药箱
          </h2>
          <p style={{
            fontSize: '18px',
            color: '#7F8C8D',
            margin: 0
          }}>
            请确认或修改以下药品信息
          </p>
        </div>

        {/* 药品名称 */}
        {drugInfo && (
          <div style={{
            backgroundColor: '#F8F9FA',
            padding: '16px',
            borderRadius: '12px',
            marginBottom: '24px'
          }}>
            <div style={{ fontSize: '16px', color: '#7F8C8D', marginBottom: '8px' }}>
              药品名称
            </div>
            <div style={{ fontSize: '24px', fontWeight: 'bold', color: '#2C3E50' }}>
              {drugInfo.name || drugInfo.genericName}
            </div>
            {drugInfo.specification && (
              <div style={{ fontSize: '16px', color: '#7F8C8D', marginTop: '4px' }}>
                规格：{drugInfo.specification}
              </div>
            )}
          </div>
        )}

        {/* 表单内容 */}
        <div style={{ marginBottom: '24px' }}>
          {/* 「每次用量 / 服药频率」2026-09-24 已从这一步撤掉（少爷口径）：
              这里只回答"家里多了这么一盒药"，「怎么吃、从哪天吃到哪天」
              由老人在药箱里点「加入用药日历」时填。 */}
          {/* 药品总数量 */}
          <label style={{
            display: 'block',
            fontSize: '18px',
            fontWeight: 'bold',
            color: '#2C3E50',
            marginBottom: '12px'
          }}>
            📦 药品总数量
          </label>
          <input
            type="text"
            value={totalQuantity}
            onChange={(e) => {
              const value = e.target.value;
              if (/^\d*\.?\d{0,1}$/.test(value) || value === '') {
                setTotalQuantity(value);
              }
            }}
            placeholder="请输入药品总数量"
            style={{
              width: '100%',
              padding: '16px 20px',
              fontSize: '18px',
              border: '2px solid #E0E0E0',
              borderRadius: '12px',
              outline: 'none',
              background: '#FAFAFA',
              fontFamily: 'inherit',
              marginBottom: '24px'
            }}
          />

          {/* 「用药时间（开始/结束日期）」已整体搬到「加入用药日历」弹窗
              （2026-09-23 口径），2026-09-24 把这里残留的输入框一并撤掉：
              药箱只回答"家里有没有这盒药"，可能只是一盒备用药。 */}
          {/* 有效期 */}
          <label style={{
            display: 'block',
            fontSize: '18px',
            fontWeight: 'bold',
            color: '#2C3E50',
            marginBottom: '12px'
          }}>
            ⏰ 药品有效期
          </label>
          <input
            type="date"
            value={expiryDate}
            onChange={(e) => setExpiryDate(e.target.value)}
            style={{
              width: '100%',
              padding: '16px 20px',
              fontSize: '18px',
              border: '2px solid #E0E0E0',
              borderRadius: '12px',
              outline: 'none',
              background: '#FAFAFA',
              fontFamily: 'inherit'
            }}
          />
        </div>

        {/* 按钮组 */}
        <div style={{ display: 'flex', gap: '16px', marginTop: '32px' }}>
          <button
            onClick={onClose}
            disabled={isSubmitting}
            style={{
              flex: 1,
              padding: '16px 24px',
              fontSize: '18px',
              fontWeight: 'bold',
              border: '2px solid #E0E0E0',
              borderRadius: '12px',
              backgroundColor: 'white',
              color: '#7F8C8D',
              cursor: isSubmitting ? 'not-allowed' : 'pointer',
              opacity: isSubmitting ? 0.6 : 1
            }}
          >
            取消
          </button>
          <button
            onClick={handleConfirm}
            disabled={isSubmitting}
            style={{
              flex: 1,
              padding: '16px 24px',
              fontSize: '18px',
              fontWeight: 'bold',
              border: 'none',
              borderRadius: '12px',
              backgroundColor: isSubmitting ? '#BDC3C7' : '#27AE60',
              color: 'white',
              cursor: isSubmitting ? 'not-allowed' : 'pointer'
            }}
          >
            {isSubmitting ? '添加中...' : '确认添加'}
          </button>
        </div>
      </div>
    </div>
  );
}

export default ConfirmDrugModal;
