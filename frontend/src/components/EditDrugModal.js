import React, { useState } from 'react';
import { useToast } from './Toast';
import { getToken } from '../utils/elderApi';
import { frequencyOptionsWith } from '../utils/drugFrequency';

/**
 * 这个输入框里有没有一个能发出去的数字。
 * <p>
 * 为什么要单独判：数量和 0 在 JS 里都是「假值」，一句 `if (value)` 会把
 * 「剩余 0 片」当成没填 —— 老人刚刚吃完的那盒药，保存一次备注就复活了。
 * 空串才是「没填」，0 是「填了，就是 0」。
 */
const isFilledNumber = (value) =>
  value !== '' && value !== null && value !== undefined && !Number.isNaN(Number(value));

/**
 * 编辑药品弹窗组件
 */
const EditDrugModal = ({ onClose, onSave, drug, userId }) => {
  const { showToast } = useToast();

  // 初始化表单数据
  const [dosage, setDosage] = useState(drug?.dosage || '');
  const [frequency, setFrequency] = useState(drug?.frequency || '');
  // 「开始/结束服药日期」不在这里（2026-09-23 少爷口径 ①）：
  // 药箱只回答"家里有没有这盒药"（可能是备用的），服药安排统一在
  // 「加入用药日历」弹窗里填 —— 所以编辑弹窗也不给改。
  const [expiryDate, setExpiryDate] = useState(drug?.expiryDate || '');
  const [totalQuantity, setTotalQuantity] = useState(drug?.totalQuantity ?? '');
  // 用 ??（只认 null/undefined）而不是 ||：剩余量 0 是「已经吃完」这个正常状态，
  // 从前 `0 || drug.totalQuantity` 会把 0 换成总量 —— 编一条备注，那盒空的药就"满"了。
  const [remainingQuantity, setRemainingQuantity] = useState(drug?.remaining ?? '');
  const [note, setNote] = useState(drug?.note || '');
  const [status, ] = useState(drug?.status || 'active');
  const [isSubmitting, setIsSubmitting] = useState(false);

  const handleSubmit = async (e) => {
    e.preventDefault();

    // 不设必填校验：这张弹窗只要求「改一项就能存」。
    // 从前用量 / 频率 / 有效期三项是硬校验，而语音加的药本来就不收有效期
    // （后端刻意存 NULL，见 MedicineBoxServiceImpl），于是那类药点开就被拦住 ——
    // 老人想改个备注或补个有效期，唯一的出路变成了先删掉再重加，等于把他的记录清一次。
    // 现在空着的字段不发（后端部分更新：只写非空字段），既不会冲掉已有的值，也不拦人。
    setIsSubmitting(true);

    try {
      // 构造请求体（只包含非空字段）
      const requestBody = {};
      if (dosage.trim()) requestBody.dosage = dosage.trim();
      if (frequency) requestBody.frequency = frequency;
      if (expiryDate) requestBody.expiryDate = expiryDate;
      // 数字字段不能写 `if (totalQuantity)`：0 是合法值（这盒已经吃完 / 还剩 0），
      // 会被当假值悄悄丢掉；只剩 '0' 这种字符串才侥幸能过。
      if (isFilledNumber(totalQuantity)) requestBody.totalQuantity = parseInt(totalQuantity, 10);
      if (isFilledNumber(remainingQuantity)) requestBody.remainingQuantity = parseInt(remainingQuantity, 10);
      if (note.trim()) requestBody.note = note.trim();
      if (status) requestBody.status = status;


      const response = await fetch(`/api/v1/box/${drug.boxItemId}`, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
          'Authorization': `Bearer ${getToken()}`,
        },
        body: JSON.stringify(requestBody),
      });

      const data = await response.json();


      if (response.ok && data.code === 200) {
        // 回填给列表的状态也要和刚发出去的一致：空着的字段保持原值（后端没改它），
        // 0 要当成 0 传下去（`totalQuantity ? … : drug.totalQuantity` 会把 0 换成旧值，
        // 于是"刚改完还剩 0"在列表里显示成原来那个数，直到下次刷新才变）。
        onSave({
          ...drug,
          dosage: dosage.trim() || drug.dosage,
          frequency: frequency || drug.frequency,
          expiryDate: expiryDate || null,
          totalQuantity: isFilledNumber(totalQuantity)
            ? parseInt(totalQuantity, 10) : drug.totalQuantity,
          remaining: isFilledNumber(remainingQuantity)
            ? parseInt(remainingQuantity, 10) : drug.remaining,
          note: note.trim() || null,
          status: status
        });
        onClose();
      } else {
        showToast(data.message || '修改失败，请重试', 'error');
      }
    } catch (err) {
      console.error('修改药品异常:', err);
      showToast('网络连接失败，请稍后重试', 'error');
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
      background: 'rgba(0, 0, 0, 0.5)',
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'center',
      zIndex: 1000,
    }}>
      <div style={{
        background: 'white',
        padding: '40px 48px',
        borderRadius: '32px',
        boxShadow: '0 16px 64px rgba(0, 0, 0, 0.2)',
        width: '90%',
        maxWidth: '560px',
        maxHeight: '85vh',
        overflow: 'auto',
      }}>
        <div style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          marginBottom: '32px'
        }}>
          <h2 style={{
            fontSize: '28px',
            fontWeight: '800',
            color: '#4A90E2',
            margin: 0
          }}>
            ️ 修改药品
          </h2>
          <button
            onClick={onClose}
            style={{
              fontSize: '32px',
              background: 'none',
              border: 'none',
              cursor: 'pointer',
              color: '#6B6B6B',
              lineHeight: 1,
              padding: '0 8px'
            }}
          >
            ×
          </button>
        </div>

        {/* 药品基本信息（只读） */}
        <div style={{
          marginBottom: '28px',
          padding: '20px',
          background: 'linear-gradient(135deg, #E3F2FD 0%, #F1F8E9 100%)',
          borderRadius: '16px',
          border: '2px solid #4A90E2'
        }}>
          <p style={{ fontSize: '18px', color: '#3D3D3D', marginBottom: '8px' }}>
            <strong>药品名称：</strong>{drug?.name}
          </p>
          <p style={{ fontSize: '18px', color: '#3D3D3D', marginBottom: '8px' }}>
            <strong>药品规格：</strong>{drug?.spec}
          </p>
        </div>

        <form onSubmit={handleSubmit}>
          {/* 每次用量 */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              fontSize: '20px',
              fontWeight: '600',
              marginBottom: '12px',
              display: 'block',
              color: '#3D3D3D'
            }}>
               每次用量（选填）
            </label>
            <input
              type="text"
              value={dosage}
              onChange={(e) => setDosage(e.target.value)}
              placeholder="例如：1片、5ml、半片"
              style={{
                width: '100%',
                padding: '16px 20px',
                fontSize: '18px',
                border: '3px solid #F0EBE3',
                borderRadius: '16px',
                outline: 'none',
                transition: 'all 0.3s ease',
                background: '#FAF7F2',
                fontFamily: 'inherit'
              }}
              onFocus={(e) => {
                e.target.style.borderColor = '#4A90E2';
                e.target.style.boxShadow = '0 0 0 6px rgba(74, 144, 226, 0.12)';
                e.target.style.background = 'white';
              }}
              onBlur={(e) => {
                e.target.style.borderColor = '#F0EBE3';
                e.target.style.boxShadow = 'none';
                e.target.style.background = '#FAF7F2';
              }}
            />
          </div>

          {/* 用药频率 */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              fontSize: '20px',
              fontWeight: '600',
              marginBottom: '12px',
              display: 'block',
              color: '#3D3D3D'
            }}>
               用药频率（选填）
            </label>
            <select
              value={frequency}
              onChange={(e) => setFrequency(e.target.value)}
              style={{
                width: '100%',
                padding: '16px 20px',
                fontSize: '18px',
                border: '3px solid #F0EBE3',
                borderRadius: '16px',
                outline: 'none',
                transition: 'all 0.3s ease',
                background: frequency ? '#FAF7F2' : 'white',
                fontFamily: 'inherit',
                cursor: 'pointer',
                appearance: 'none',
                backgroundImage: `url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='24' height='24' viewBox='0 0 24 24'%3E%3Cpath fill='%236B6B6B' d='M7 10l5 5 5-5z'/%3E%3C/svg%3E")`,
                backgroundRepeat: 'no-repeat',
                backgroundPosition: 'right 20px center'
              }}
              onFocus={(e) => {
                e.target.style.borderColor = '#4A90E2';
                e.target.style.boxShadow = '0 0 0 6px rgba(74, 144, 226, 0.12)';
              }}
              onBlur={(e) => {
                e.target.style.borderColor = '#F0EBE3';
                e.target.style.boxShadow = 'none';
              }}
            >
              <option value="">-- 请选择用药频率 --</option>
              {frequencyOptionsWith(frequency).map((freq) => (
                <option key={freq} value={freq}>{freq}</option>
              ))}
            </select>
          </div>

          {/* 有效期 */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              fontSize: '20px',
              fontWeight: '600',
              marginBottom: '12px',
              display: 'block',
              color: '#3D3D3D'
            }}>
               有效期（选填）
            </label>
            <input
              type="date"
              value={expiryDate}
              onChange={(e) => setExpiryDate(e.target.value)}
              style={{
                width: '100%',
                padding: '16px 20px',
                fontSize: '18px',
                border: '3px solid #F0EBE3',
                borderRadius: '16px',
                outline: 'none',
                transition: 'all 0.3s ease',
                background: '#FAF7F2',
                fontFamily: 'inherit'
              }}
              onFocus={(e) => {
                e.target.style.borderColor = '#4A90E2';
                e.target.style.boxShadow = '0 0 0 6px rgba(74, 144, 226, 0.12)';
                e.target.style.background = 'white';
              }}
              onBlur={(e) => {
                e.target.style.borderColor = '#F0EBE3';
                e.target.style.boxShadow = 'none';
                e.target.style.background = '#FAF7F2';
              }}
            />
          </div>

          {/* 总数量 */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              fontSize: '20px',
              fontWeight: '600',
              marginBottom: '12px',
              display: 'block',
              color: '#3D3D3D'
            }}>
               总数量
            </label>
            <input
              type="number"
              value={totalQuantity}
              onChange={(e) => setTotalQuantity(e.target.value)}
              placeholder="例如：30"
              min="0"
              style={{
                width: '100%',
                padding: '16px 20px',
                fontSize: '18px',
                border: '3px solid #F0EBE3',
                borderRadius: '16px',
                outline: 'none',
                transition: 'all 0.3s ease',
                background: '#FAF7F2',
                fontFamily: 'inherit'
              }}
              onFocus={(e) => {
                e.target.style.borderColor = '#4A90E2';
                e.target.style.boxShadow = '0 0 0 6px rgba(74, 144, 226, 0.12)';
                e.target.style.background = 'white';
              }}
              onBlur={(e) => {
                e.target.style.borderColor = '#F0EBE3';
                e.target.style.boxShadow = 'none';
                e.target.style.background = '#FAF7F2';
              }}
            />
          </div>

          {/* 剩余数量 */}
          <div style={{ marginBottom: '24px' }}>
            <label style={{
              fontSize: '20px',
              fontWeight: '600',
              marginBottom: '12px',
              display: 'block',
              color: '#3D3D3D'
            }}>
               剩余数量
            </label>
            <input
              type="number"
              value={remainingQuantity}
              onChange={(e) => setRemainingQuantity(e.target.value)}
              placeholder="例如：25"
              min="0"
              style={{
                width: '100%',
                padding: '16px 20px',
                fontSize: '18px',
                border: '3px solid #F0EBE3',
                borderRadius: '16px',
                outline: 'none',
                transition: 'all 0.3s ease',
                background: '#FAF7F2',
                fontFamily: 'inherit'
              }}
              onFocus={(e) => {
                e.target.style.borderColor = '#4A90E2';
                e.target.style.boxShadow = '0 0 0 6px rgba(74, 144, 226, 0.12)';
                e.target.style.background = 'white';
              }}
              onBlur={(e) => {
                e.target.style.borderColor = '#F0EBE3';
                e.target.style.boxShadow = 'none';
                e.target.style.background = '#FAF7F2';
              }}
            />
          </div>

          {/* 备注 */}
          <div style={{ marginBottom: '28px' }}>
            <label style={{
              fontSize: '20px',
              fontWeight: '600',
              marginBottom: '12px',
              display: 'block',
              color: '#3D3D3D'
            }}>
               备注（选填）
            </label>
            <textarea
              value={note}
              onChange={(e) => setNote(e.target.value)}
              placeholder="例如：饭后服用、睡前服用"
              rows="3"
              style={{
                width: '100%',
                padding: '16px 20px',
                fontSize: '18px',
                border: '3px solid #F0EBE3',
                borderRadius: '16px',
                outline: 'none',
                resize: 'none',
                transition: 'all 0.3s ease',
                background: '#FAF7F2',
                fontFamily: 'inherit'
              }}
              onFocus={(e) => {
                e.target.style.borderColor = '#4A90E2';
                e.target.style.boxShadow = '0 0 0 6px rgba(74, 144, 226, 0.12)';
                e.target.style.background = 'white';
              }}
              onBlur={(e) => {
                e.target.style.borderColor = '#F0EBE3';
                e.target.style.boxShadow = 'none';
                e.target.style.background = '#FAF7F2';
              }}
            />
          </div>

          {/* 按钮区域 */}
          <div style={{
            display: 'flex',
            gap: '16px',
          }}>
            <button
              type="button"
              onClick={onClose}
              disabled={isSubmitting}
              style={{
                flex: 1,
                padding: '16px',
                fontSize: '18px',
                fontWeight: '700',
                border: 'none',
                borderRadius: '16px',
                cursor: isSubmitting ? 'not-allowed' : 'pointer',
                background: '#F0EBE3',
                color: '#6B6B6B',
                transition: 'all 0.3s ease',
                opacity: isSubmitting ? 0.6 : 1
              }}
            >
              取消
            </button>
            <button
              type="submit"
              disabled={isSubmitting}
              style={{
                flex: 2,
                padding: '16px',
                fontSize: '18px',
                fontWeight: '700',
                border: 'none',
                borderRadius: '16px',
                cursor: isSubmitting ? 'not-allowed' : 'pointer',
                background: isSubmitting ? '#BDC3C7' : 'linear-gradient(135deg, #4A90E2 0%, #357ABD 100%)',
                color: 'white',
                transition: 'all 0.3s ease',
                opacity: isSubmitting ? 0.6 : 1
              }}
            >
              {isSubmitting ? ' 保存中...' : ' 确认修改'}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
};

export default EditDrugModal;
