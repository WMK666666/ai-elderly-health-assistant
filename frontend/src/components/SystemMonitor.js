import React, { useCallback, useEffect, useRef, useState } from 'react';
import './SystemMonitor.css';

/**
 * 开发者监控页（/system）。
 *
 * 存在的理由：以前"系统累不累""一次问答花多少 token"只能靠猜。
 * 这一页把两件事摆出来——运行时占用（CPU/内存/线程/连接池）和 AI 用量（token/费用/耗时）。
 *
 * 三个刻意的设计：
 * 1. 独立于登录与导航（少爷选的 A）：直接开 /system，不用先登录，也不在老人端的 8 个页签里。
 * 2. 每 10 秒自动刷新，但标签页不可见时停手——切到后台还在每 10 秒打三枪，
 *    看监控的人反而在给系统加负载。
 * 3. 刷新失败不清空上一屏：宁可看到 30 秒前的数字，也不要看到一片空白。
 */

const REFRESH_MS = 10000;

/**
 * 访问令牌存在哪（2026-10-26 加的门）。
 *
 * 密码不写在前端判断——写死 123456 的话，F12 或者下载 js 一搜就是明文。
 * 所以页面只负责把用户输的密码 POST 上去，换回一个随机令牌；这里存的是令牌，不是密码。
 * 用 sessionStorage：关掉标签页就要重新输，适合"给开发自己看"的这一页。
 */
const TOKEN_KEY = 'monitor.token.v1';

const fmtInt = (value) => (value == null ? '—' : Number(value).toLocaleString('zh-CN'));

const fmtTokens = (value) => {
  if (value == null) return '—';
  const n = Number(value);
  if (n >= 1000000) return `${(n / 1000000).toFixed(2)}M`;
  if (n >= 10000) return `${(n / 10000).toFixed(2)}万`;
  return n.toLocaleString('zh-CN');
};

const fmtMoney = (value) => {
  if (value == null) return '—';
  const n = Number(value);
  if (n === 0) return '¥0';
  if (n < 0.0001) return '<¥0.0001';
  if (n < 1) return `¥${n.toFixed(4)}`;
  return `¥${n.toFixed(2)}`;
};

const pct = (value) => (value == null ? '—' : `${(Number(value) * 100).toFixed(1)}%`);

const fmtDuration = (seconds) => {
  if (seconds == null || seconds < 0) return '—';
  const d = Math.floor(seconds / 86400);
  const h = Math.floor((seconds % 86400) / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  if (d > 0) return `${d}天 ${h}小时`;
  if (h > 0) return `${h}小时 ${m}分`;
  return `${m}分钟`;
};

/** 明细表里只显示时分秒；跨天的行才带上日期，避免一眼看过去以为是今天的。 */
const fmtRowTime = (text, today) => {
  if (!text) return '—';
  if (today && text.startsWith(today)) return text.slice(11);
  return text.slice(5, 16);
};

const ENTRY_LABEL = {
  'voice.command': '语音指令',
  'voice.confirm': '语音确认',
  'rag.ask': '文字问答',
  'rag.stream': '文字问答（流式）',
  other: '其他',
};

const PROVIDER_LABEL = {
  deepseek: 'DeepSeek 云端',
  ollama: '本地 Ollama',
  rule: '规则层（未调模型）',
};

/**
 * 依赖状态 → 中文 + 标签配色。
 * <p>
 * 后端给的是 Spring 的四个原始状态码（UP / DOWN / OUT_OF_SERVICE / UNKNOWN）。
 * 直接把英文码摆给开发者看也行，但这一页的读者还包括"三个月后的我自己"，
 * 「停止服务」比 OUT_OF_SERVICE 少想一步。
 */
const DEP_TAG = { UP: 'ok', DOWN: 'bad', OUT_OF_SERVICE: 'warn', UNKNOWN: 'warn' };
const DEP_TEXT = { UP: '正常', DOWN: '故障', OUT_OF_SERVICE: '停止服务', UNKNOWN: '未知' };

/**
 * 一次刷新要打的六个接口。
 * <p>
 * 之所以列成表而不是在代码里连写六个 fetch：<b>哪一块挂了要能说出是哪一块</b>。
 * 六个 Promise 各自成败，一块失败不能连坐其余五块（见 load 里的 allSettled）。
 */
const BLOCKS = [
  { key: 'dependencies', label: '依赖体检', url: '/api/monitor/dependencies' },
  { key: 'failures', label: '近期异常', url: '/api/monitor/failures?minutes=30' },
  { key: 'overview', label: '系统占用', url: '/api/monitor/overview' },
  { key: 'usage', label: '用量统计', url: '/api/monitor/usage?days=7' },
  { key: 'recent', label: '最近调用', url: '/api/monitor/usage/recent?limit=15' },
  { key: 'balance', label: '费用对账', url: '/api/monitor/balance' },
];

/** 偏差率只保留一位小数：余额本身只到分，再多位就是假精度。 */
const deviationText = (balance) => {
  if (!balance || balance.deviation == null) return '—';
  const percent = balance.deviation * 100;
  return `${percent > 0 ? '+' : ''}${percent.toFixed(1)}%`;
};

/** 实扣不足 5 分钱时不给红色：那是分币精度造成的抖动，不是真偏差。 */
const deviationTone = (balance) => {
  if (!balance || !balance.reliable || balance.deviation == null) return '';
  return Math.abs(balance.deviation) > 0.3 ? 'warn' : '';
};

/**
 * 一张运行时指标卡：大数字 + 一行小字 + 可选进度条。
 * <p>
 * {@code tint} 只给「费用 / 余额」这两类卡用。它们是要拿去对账的数字，
 * 和"CPU 用了几个百分点"不是一类信息 —— 一片白卡里靠一个数字大小区分不出来。
 */
function StatCard({ label, value, sub, ratio, tone, tint }) {
  const width = ratio == null ? 0 : Math.max(0, Math.min(1, ratio)) * 100;
  return (
    <div className={`sysmon-stat ${tint || ''}`}>
      <div className="sysmon-stat-label">{label}</div>
      <div className={`sysmon-stat-value ${tone || ''}`}>{value}</div>
      {/* 没有比例可画的卡（请求数、费用）不放空轨道：一条灰线会被当成"指标为 0" */}
      {ratio != null && (
        <div className="sysmon-bar">
          <i style={{ width: `${width}%` }} className={`sysmon-bar-fill ${tone || ''}`} />
        </div>
      )}
      {sub && <div className="sysmon-stat-sub">{sub}</div>}
    </div>
  );
}

function DataTable({ head, children, empty }) {
  return (
    <div className="sysmon-table-wrap">
      <table className="sysmon-table">
        <thead>
          <tr>
            {head.map((title) => (
              <th key={title}>{title}</th>
            ))}
          </tr>
        </thead>
        <tbody>{children}</tbody>
      </table>
      {empty && <div className="sysmon-empty">{empty}</div>}
    </div>
  );
}

export default function SystemMonitor() {
  // 密码门：没有令牌就先只显示一个输入框，一枪数据都不打
  const [token, setToken] = useState(() => {
    try {
      return sessionStorage.getItem(TOKEN_KEY) || '';
    } catch (e) {
      return '';
    }
  });
  const [password, setPassword] = useState('');
  const [authError, setAuthError] = useState('');
  const [authBusy, setAuthBusy] = useState(false);

  const [overview, setOverview] = useState(null);
  const [usage, setUsage] = useState(null);
  const [recent, setRecent] = useState([]);
  const [balance, setBalance] = useState(null);
  const [deps, setDeps] = useState(null);
  const [failures, setFailures] = useState(null);
  const [updatedAt, setUpdatedAt] = useState(null);
  const [error, setError] = useState('');
  /** 哪几块没取到数（key → 原因）。空的 object 表示这次全成功。 */
  const [faults, setFaults] = useState({});
  const [paused, setPaused] = useState(false);
  const [loading, setLoading] = useState(false);
  const inFlight = useRef(false);
  const pausedRef = useRef(false);

  useEffect(() => {
    pausedRef.current = paused;
  }, [paused]);

  /** 每次请求现读令牌：换了令牌不用重新创建回调。 */
  const authHeaders = useCallback(() => {
    let value = '';
    try {
      value = sessionStorage.getItem(TOKEN_KEY) || '';
    } catch (e) {
      value = '';
    }
    return { 'X-Monitor-Token': value };
  }, []);

  /** 令牌失效（后端重启 / 过期）时退回密码框。 */
  const dropToken = useCallback(() => {
    try {
      sessionStorage.removeItem(TOKEN_KEY);
    } catch (e) {
      // 隐私模式下 sessionStorage 可能不可用，忽略即可
    }
    setToken('');
    setError('');
  }, []);

  const handleAuth = async () => {
    if (authBusy) return;
    if (!password) {
      setAuthError('请输入访问密码');
      return;
    }
    setAuthBusy(true);
    setAuthError('');
    try {
      const response = await fetch('/api/monitor/auth', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ password }),
      });
      const json = await response.json().catch(() => ({}));
      const newToken = json?.data?.token;
      if (response.ok && json?.code === 200 && newToken) {
        try {
          sessionStorage.setItem(TOKEN_KEY, newToken);
        } catch (e) {
          // 存不进去也让它进页面，只是刷新后要再输一次
        }
        setPassword('');
        setToken(newToken);
      } else {
        setAuthError(json?.message || '密码不正确');
      }
    } catch (exception) {
      setAuthError(exception.message || '网络连接失败');
    } finally {
      setAuthBusy(false);
    }
  };

  /**
   * 打一个接口，把「成功 / 失败 / 令牌过期」收敛成三种结果，不抛异常。
   * <p>
   * 不抛异常是刻意的：外层要用 allSettled 并行六个块，
   * 一旦某个 fetch 直接 reject，那一块的错误信息就只剩一句 "Failed to fetch"，
   * 分不清是 500、401 还是断网。
   */
  const fetchBlock = useCallback(async (url, headers) => {
    try {
      const response = await fetch(url, { headers });
      if (response.status === 401) {
        return { unauthorized: true };
      }
      const json = await response.json().catch(() => ({}));
      if (!response.ok || json.code !== 200) {
        return { error: json.message || `HTTP ${response.status}` };
      }
      return { data: json.data };
    } catch (exception) {
      return { error: exception.message || '网络连接失败' };
    }
  }, []);

  /** 把某一块的返回值落到对应的 state 上；空值不覆盖旧数据。 */
  const applyBlock = useCallback((key, data) => {
    if (key === 'dependencies') setDeps(data || null);
    else if (key === 'failures') setFailures(data || null);
    else if (key === 'overview') setOverview(data || null);
    else if (key === 'usage') setUsage(data || null);
    else if (key === 'recent') setRecent(data || []);
    else if (key === 'balance') setBalance(data || null);
  }, []);

  const load = useCallback(async () => {
    if (inFlight.current) return;
    inFlight.current = true;
    setLoading(true);
    try {
      const headers = authHeaders();
      /*
       * 六个块并行、各自成败（2026-10-26 少爷定的 A 项）。
       * 原来是一个 Promise.all：MySQL 一挂，overview 那条 500，整页变成四个红叉 ——
       * 恰恰在这时候，剩下的「依赖体检」才是唯一能告诉他"是 MySQL 挂了"的线索，
       * 结果它被连坐掉了。所以改成 allSettled：谁挂谁挂，其余照常显示。
       */
      const settled = await Promise.allSettled(
        BLOCKS.map((block) => fetchBlock(block.url, headers))
      );

      // 401 = 令牌过期或后端重启过：退回密码框，不要让页面挂着一堆红字
      const unauthorized = settled.some(
        (item) => item.status === 'fulfilled' && item.value.unauthorized
      );
      if (unauthorized) {
        dropToken();
        return;
      }

      const nextFaults = {};
      let served = 0;
      settled.forEach((item, index) => {
        const block = BLOCKS[index];
        if (item.status === 'rejected') {
          nextFaults[block.key] = (item.reason && item.reason.message) || '未知错误';
          return;
        }
        if (item.value.error) {
          nextFaults[block.key] = item.value.error;
          return;
        }
        applyBlock(block.key, item.value.data);
        served += 1;
      });

      setFaults(nextFaults);
      const failed = BLOCKS.filter((block) => nextFaults[block.key]);
      if (!failed.length) {
        setError('');
      } else {
        const detail = failed.map((block) => `${block.label}（${nextFaults[block.key]}）`).join('、');
        setError(
          failed.length === BLOCKS.length
            ? `全部接口失败：${detail}`
            : `部分模块刷新失败：${detail}`
        );
      }
      // 一块都没取到时不要把「更新于」往前推 —— 那会让人以为页面是新的
      if (served > 0) {
        setUpdatedAt(new Date());
      }
    } catch (exception) {
      // 保留上一屏数据，只把错误挂在横幅上
      setError(exception.message || '刷新失败');
    } finally {
      inFlight.current = false;
      setLoading(false);
    }
  }, [applyBlock, authHeaders, dropToken, fetchBlock]);

  useEffect(() => {
    // 没有令牌就别打接口：打了也是四个 401
    if (!token) return undefined;
    load();
    const timer = setInterval(() => {
      // 标签页在后台就不打接口：看监控的人不该成为负载来源
      if (!pausedRef.current && !document.hidden) {
        load();
      }
    }, REFRESH_MS);
    const onVisible = () => {
      if (!document.hidden && !pausedRef.current) {
        load();
      }
    };
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [load, token]);

  const cpu = overview?.cpu || {};
  const memory = overview?.memory || {};
  const threads = overview?.threads || {};
  const db = overview?.db || {};
  const today = usage?.today || {};
  const hours = usage?.hours || [];
  const days = usage?.days || [];
  const pricing = usage?.pricing || {};

  const heapRatio = memory.heapRatio;
  const cpuTone = cpu.processLoad != null && cpu.processLoad > 0.7 ? 'warn' : '';
  const heapTone = heapRatio != null && heapRatio > 0.85 ? 'warn' : '';
  const dbRatio = db.max ? (db.active || 0) / db.max : null;
  const dbWaiting = db.waiting || 0;

  const maxHourTokens = Math.max(1, ...hours.map((item) => item.totalTokens || 0));
  const maxDayTokens = Math.max(1, ...days.map((item) => item.totalTokens || 0));

  const depItems = deps?.items || [];
  const failTotals = failures?.totals || {};
  const failSeries = failures?.series || [];
  const fail5xx = Number(failTotals.server5xx || 0);
  const fail429 = Number(failTotals.rateLimited || 0);
  const failSlow = Number(failTotals.slow || 0);
  const failMaxPerMinute = Math.max(
    1,
    ...failSeries.map((point) => (point.server5xx || 0) + (point.rateLimited || 0))
  );

  // 密码门：一枪数据都没打，页面上只有这一个输入框
  if (!token) {
    return (
      <div className="sysmon-root">
        <div className="sysmon-gate">
          <h1>系统监控</h1>
          <p>这一页需要访问密码</p>
          {authError && <div className="sysmon-gate-error">{authError}</div>}
          <input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            onKeyDown={(e) => e.key === 'Enter' && handleAuth()}
            placeholder="访问密码"
            autoComplete="current-password"
            autoFocus
          />
          <button type="button" onClick={handleAuth} disabled={authBusy}>
            {authBusy ? '验证中…' : '进入'}
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className="sysmon-root">
      <div className="sysmon-inner">
        <header className="sysmon-head">
          <div>
            <h1>系统监控</h1>
            <p>安芯守护 · 运行时占用与 AI 消耗（数据保留 7 天）</p>
          </div>
          <div className="sysmon-actions">
            <span className={`sysmon-pill ${paused ? 'off' : 'on'}`}>
              {paused ? '已暂停自动刷新' : `每 ${REFRESH_MS / 1000} 秒自动刷新`}
            </span>
            <span className="sysmon-clock">
              {updatedAt ? `更新于 ${updatedAt.toLocaleTimeString('zh-CN', { hour12: false })}` : '加载中…'}
            </span>
            <button type="button" className="sysmon-btn" onClick={() => setPaused((v) => !v)}>
              {paused ? '继续刷新' : '暂停'}
            </button>
            <button type="button" className="sysmon-btn primary" onClick={load} disabled={loading}>
              {loading ? '刷新中' : '立即刷新'}
            </button>
          </div>
        </header>

        {error && (
          <div className="sysmon-banner">
            {error}（挂掉的那几块显示的是上一次成功取到的数据）
          </div>
        )}

        {/*
          依赖体检排在「系统占用」前面：开发者打开这一页，
          第一个问题从来不是"CPU 用了多少"，而是"是不是哪里坏了"。
        */}
        <section className="sysmon-section">
          <h2>
            依赖体检
            <span className="sysmon-h2-note">
              {deps?.checkedAt
                ? `${String(deps.checkedAt).slice(11)} 探测 · 10 秒内复用`
                : '随时刷新'}
            </span>
          </h2>
          {depItems.length === 0 ? (
            /* 一条依赖都没探到 = 体检本身没跑通（超时 / actuator 没开）。
               这时候不能给灰提示，那会被当成"还在加载" —— 用警示色明说"这次没体检成"。 */
            <div className={`sysmon-hint ${deps || faults.dependencies ? 'warn' : ''}`}>
              {faults.dependencies
                ? `依赖体检接口失败：${faults.dependencies}`
                : deps?.detail || '正在体检…'}
            </div>
          ) : (
            <>
              <div className="sysmon-deps">
                {depItems.map((item) => (
                  <div className={`sysmon-dep ${item.status === 'UP' ? '' : 'down'}`} key={item.key}>
                    <div className="sysmon-dep-head">
                      <span className="sysmon-dep-name">{item.name}</span>
                      <span className={`tag ${DEP_TAG[item.status] || 'warn'}`}>
                        {DEP_TEXT[item.status] || item.status}
                      </span>
                    </div>
                    {item.detail && <div className="sysmon-dep-detail">{item.detail}</div>}
                    <div className="sysmon-dep-impact">{item.impact || '—'}</div>
                  </div>
                ))}
              </div>
              <p className="sysmon-hint">
                数据来自 Spring 自己的健康组件，与容器的健康检查同源 —— 不另写一套 PING，
                免得出现「这一页说好、容器说不健康」。挂了会怎样那句话才是重点：这套系统里
                Redis 一挂几乎全是静默降级，老人只会觉得"今天怎么怪怪的"。
              </p>
            </>
          )}
        </section>

        <section className="sysmon-section">
          <h2>
            近期异常
            <span className="sysmon-h2-note">
              近 {failures?.windowMinutes ?? 30} 分钟 · 只计数、不记明细
            </span>
          </h2>
          <div className="sysmon-grid kpi">
            <StatCard
              label="服务端错误 5xx"
              value={fmtInt(failures ? fail5xx : null)}
              sub={failures?.lastServer5xxAt ? `最近一次 ${failures.lastServer5xxAt}` : '窗口内没有出现'}
              tone={fail5xx > 0 ? 'warn' : ''}
            />
            <StatCard
              label="被限流 429"
              value={fmtInt(failures ? fail429 : null)}
              sub="正常老人偶尔撞一次没事；一分钟几十次就是有人在刷"
              tone={fail429 > 0 ? 'warn' : ''}
            />
            <StatCard
              label={`慢请求（>${(failures?.slowThresholdMs ?? 3000) / 1000} 秒）`}
              value={fmtInt(failures ? failSlow : null)}
              sub="知识库问答本来就要几秒，这个数只当规模观察，不算故障"
            />
            <StatCard
              label="统计口径"
              value="内存计数"
              sub="重启清零 · 只留一小时 · 要查是哪条报错请看 docker logs"
            />
          </div>
          {failures && fail5xx + fail429 + failSlow > 0 ? (
            <div className="sysmon-chart">
              <div className="sysmon-chart-title">
                逐分钟（柱高 = 5xx + 限流次数；慢请求只进上面的数字，不画柱）
              </div>
              <div className="sysmon-bars">
                {failSeries.map((point, index) => {
                  const count = (point.server5xx || 0) + (point.rateLimited || 0);
                  const height = (count / failMaxPerMinute) * 100;
                  const showLabel = index % 5 === 0;
                  return (
                    <div className="sysmon-bar-col" key={point.minute}>
                      <div className="sysmon-bar-area">
                        <i
                          className={`sysmon-bar-v ${count ? 'bad' : ''}`}
                          style={{ height: `${Math.max(height, count ? 4 : 0)}%` }}
                          title={`${point.minute}　5xx ${point.server5xx} · 限流 ${point.rateLimited} · 慢 ${point.slow}`}
                        />
                      </div>
                      <span className={showLabel ? '' : 'dim'}>{showLabel ? point.minute : ''}</span>
                    </div>
                  );
                })}
              </div>
            </div>
          ) : (
            <div className="sysmon-hint">
              {faults.failures ||
                (failures
                  ? `近 ${failures.windowMinutes} 分钟没有 5xx、没有被限流、没有慢请求。`
                  : '正在取数…')}
            </div>
          )}

          {/*
            报错明细：只回答"刚才那几次到底是什么"，不回答"上个月谁炸过"。
            后端只留最近 50 条、只在内存里，所以这里不画时间轴、也不做筛选 ——
            一旦要做筛选，就该落库了，那是另一档（少爷 2026-10-26 选的轻档）。
          */}
          {(failures?.recent || []).length > 0 && (
            <div className="sysmon-recent">
              <div className="sysmon-chart-title">
                最近 {failures.recent.length} 条报错（最多留 50 条 · 重启清零 ·
                只记路径、不记查询参数）
              </div>
              <DataTable head={['时间', '接口', '异常', '消息']}>
                {failures.recent.map((row, index) => (
                  <tr key={`${row.at}-${index}`}>
                    <td className="time">{row.at}</td>
                    <td className="path">
                      {row.method} · {row.path}
                    </td>
                    <td>
                      <span className="tag bad">{row.type}</span>
                    </td>
                    <td className="msg" title={row.message || ''}>
                      {row.message || '—'}
                    </td>
                  </tr>
                ))}
              </DataTable>
            </div>
          )}
        </section>

        <section className="sysmon-section">
          <h2>系统占用</h2>
          <div className="sysmon-grid">
            <StatCard
              label="CPU（本进程）"
              value={pct(cpu.processLoad)}
              sub={`整机 ${pct(cpu.systemLoad)} · ${cpu.processors ?? '—'} 核`}
              ratio={cpu.processLoad}
              tone={cpuTone}
            />
            <StatCard
              label="堆内存"
              value={`${memory.heapUsedMb ?? '—'} / ${memory.heapMaxMb ?? '—'} MB`}
              sub={`已用 ${pct(heapRatio)} · 非堆 ${memory.nonHeapMb ?? '—'} MB`}
              ratio={heapRatio}
              tone={heapTone}
            />
            <StatCard
              label="Tomcat 工作线程"
              value={`${threads.tomcatBusy ?? '—'} / ${threads.tomcatMax ?? '—'}`}
              sub={`当前 ${threads.tomcatCurrent ?? '—'} 个 · JVM 活 ${threads.jvmLive ?? '—'}（峰值 ${threads.jvmPeak ?? '—'}）`}
              ratio={
                threads.tomcatMax ? (threads.tomcatBusy || 0) / threads.tomcatMax : null
              }
            />
            <StatCard
              label="数据库连接池"
              value={`${db.active ?? '—'} / ${db.max ?? '—'}`}
              sub={`空闲 ${db.idle ?? '—'} · 总计 ${db.total ?? '—'}${
                dbWaiting > 0 ? ` · ⚠️ 排队 ${dbWaiting}` : ''
              }`}
              ratio={dbRatio}
              tone={dbWaiting > 0 ? 'warn' : ''}
            />
            <StatCard
              label="物理内存"
              value={`${memory.physicalFreeMb ?? '—'} MB 可用`}
              sub={`共 ${memory.physicalTotalMb ?? '—'} MB`}
              ratio={
                memory.physicalTotalMb
                  ? 1 - (memory.physicalFreeMb || 0) / memory.physicalTotalMb
                  : null
              }
            />
            <StatCard
              label="已运行"
              value={fmtDuration(overview?.uptimeSeconds)}
              sub={overview?.now ? `服务器时间 ${String(overview.now).slice(11)}` : ''}
            />
          </div>
        </section>

        <section className="sysmon-section">
          <h2>
            今日消耗
            <span className="sysmon-h2-note">{usage?.date || ''}</span>
          </h2>
          <div className="sysmon-grid kpi">
            <StatCard
              label="请求数"
              value={fmtInt(today.requests)}
              sub={`其中调模型 ${fmtInt(today.modelCalls)} 次 · 规则直接答 ${fmtInt(
                (today.requests || 0) - (today.modelCalls || 0)
              )} 次`}
            />
            <StatCard
              label="输入 token"
              value={fmtTokens(today.promptTokens)}
              sub={`缓存命中 ${fmtTokens(today.cachedTokens)}（约便宜 50 倍）`}
            />
            <StatCard
              label="输出 token"
              value={fmtTokens(today.completionTokens)}
              sub={`输入 + 输出 = ${fmtTokens(today.totalTokens)}`}
            />
            <StatCard
              label="估算费用"
              value={fmtMoney(today.costCny)}
              sub={
                today.estimatedRows
                  ? `⚠️ 其中 ${today.estimatedRows} 次是字数估算`
                  : '全部为官方返回的精确 token'
              }
              tone="money"
              tint="cost"
            />
          </div>

          <div className="sysmon-chart">
            <div className="sysmon-chart-title">今天 0 点到 24 点（柱高 = 该小时 token 总量）</div>
            <div className="sysmon-bars">
              {hours.map((item) => {
                const height = ((item.totalTokens || 0) / maxHourTokens) * 100;
                return (
                  <div className="sysmon-bar-col" key={item.hour}>
                    <div className="sysmon-bar-area">
                      <i
                        className="sysmon-bar-v"
                        style={{ height: `${Math.max(height, item.totalTokens ? 3 : 0)}%` }}
                        title={`${item.hour}:00　${fmtInt(item.totalTokens)} token · ${item.requests} 次 · ${fmtMoney(
                          item.costCny
                        )}`}
                      />
                    </div>
                    <span className={item.hour % 3 === 0 ? '' : 'dim'}>
                      {item.hour % 3 === 0 ? item.hour : ''}
                    </span>
                  </div>
                );
              })}
            </div>
          </div>
        </section>

        <section className="sysmon-section">
          <h2>
            官方余额对账
            <span className="sysmon-h2-note">口径：余额的减少量 = 真实扣费（每 10 分钟采一次）</span>
          </h2>
          {!balance?.available ? (
            <div className="sysmon-hint">{balance?.reason || '正在取数…'}</div>
          ) : (
            <>
              <div className="sysmon-grid kpi">
                <StatCard
                  label={`官方实扣（近 ${balance.windowHours} 小时）`}
                  value={fmtMoney(balance.realSpend)}
                  sub={`自 ${String(balance.windowStart || '').slice(5, 16)} 起 · ${balance.snapshotCount} 个采样点`}
                  tone="money"
                  tint="balance"
                />
                <StatCard
                  label="我们估算（同一时间窗）"
                  value={fmtMoney(balance.estimatedSpend)}
                  sub="只算起点之后发生的调用，不拿整天去比半天"
                  tint="balance"
                />
                <StatCard
                  label="偏差"
                  value={deviationText(balance)}
                  sub={balance.reliable ? '实扣 ÷ 估算 − 1' : '样本太小，先不给结论'}
                  tone={deviationTone(balance)}
                  tint="balance"
                />
                <StatCard
                  label="当前余额"
                  value={`¥${Number(balance.totalBalance || 0).toFixed(2)}`}
                  sub={`充值 ¥${Number(balance.toppedUpBalance || 0).toFixed(2)} + 赠送 ¥${Number(
                    balance.grantedBalance || 0
                  ).toFixed(2)} · ${String(balance.sampledAt || '').slice(11)} 采样`}
                  tint="balance"
                />
              </div>
              <p className="sysmon-hint">
                {balance.note}
                {balance.rechargedInWindow ? ' 窗口内检测到充值，已从充值之后的余额重新起算。' : ''}
              </p>
            </>
          )}
        </section>

        <section className="sysmon-section two-col">
          <div>
            <h2>按入口</h2>
            <DataTable head={['入口', '次数', '输入', '输出', '费用']} empty={!usage?.entries?.length ? '今天还没有调用' : ''}>
              {(usage?.entries || []).map((item) => (
                <tr key={item.entry}>
                  <td>
                    <span className="sysmon-cell-main">{ENTRY_LABEL[item.entry] || item.entry}</span>
                    <span className="sysmon-code block">{item.entry}</span>
                  </td>
                  <td className="num">{fmtInt(item.requests)}</td>
                  <td className="num">{fmtTokens(item.promptTokens)}</td>
                  <td className="num">{fmtTokens(item.completionTokens)}</td>
                  <td className="num money">{fmtMoney(item.costCny)}</td>
                </tr>
              ))}
            </DataTable>
          </div>
          <div>
            <h2>按通道</h2>
            <DataTable head={['通道', '次数', '合计', '费用']} empty={!usage?.providers?.length ? '今天还没有调用' : ''}>
              {(usage?.providers || []).map((item) => (
                <tr key={item.provider}>
                  <td>{PROVIDER_LABEL[item.provider] || item.provider}</td>
                  <td className="num">{fmtInt(item.requests)}</td>
                  <td className="num">{fmtTokens(item.totalTokens)}</td>
                  <td className="num money">{fmtMoney(item.costCny)}</td>
                </tr>
              ))}
            </DataTable>
          </div>
        </section>

        <section className="sysmon-section">
          <h2>最近 7 天</h2>
          <div className="sysmon-days">
            {days.map((item) => (
              <div className="sysmon-day" key={item.date}>
                <span className="sysmon-day-label">{item.date.slice(5)}</span>
                <div className="sysmon-day-track">
                  <i style={{ width: `${((item.totalTokens || 0) / maxDayTokens) * 100}%` }} />
                </div>
                <span className="sysmon-day-num">{fmtTokens(item.totalTokens)}</span>
                <span className="sysmon-day-cost">{fmtMoney(item.costCny)}</span>
              </div>
            ))}
          </div>
        </section>

        <section className="sysmon-section">
          <h2>最近调用</h2>
          <DataTable
            head={['时间', '入口', '通道', '输入(命中)', '输出', '合计', '耗时', '状态', '费用']}
            empty={!recent.length ? '还没有记录' : ''}
          >
            {recent.map((row) => (
              <tr key={row.id} className={row.success ? '' : 'fail'}>
                <td className="time">{fmtRowTime(row.createdAt, usage?.date)}</td>
                <td>{ENTRY_LABEL[row.entry] || row.entry}</td>
                <td>{PROVIDER_LABEL[row.provider] || row.provider || '—'}</td>
                <td className="num">
                  {fmtInt(row.promptTokens)}
                  {row.cachedTokens > 0 && <span className="sysmon-code">hit {fmtInt(row.cachedTokens)}</span>}
                </td>
                <td className="num">{fmtInt(row.completionTokens)}</td>
                <td className="num">{fmtInt(row.totalTokens)}</td>
                <td className="num">{row.latencyMs}ms</td>
                <td>
                  {!row.success && <span className="tag bad">失败</span>}
                  {row.success && row.estimated && <span className="tag warn">估算</span>}
                  {row.success && !row.estimated && <span className="tag ok">正常</span>}
                  {row.peak && <span className="tag peak">高峰价</span>}
                </td>
                <td className="num money">{fmtMoney(row.costCny)}</td>
              </tr>
            ))}
          </DataTable>
        </section>

        <footer className="sysmon-foot">
          <div>
            计价口径：DeepSeek <b>{pricing.model || 'deepseek-flash'}</b>，人民币 / 每百万 tokens ——
            输入缓存命中 ¥{pricing.inputCacheHitIdle}（空闲）/ ¥{pricing.inputCacheHitPeak}（高峰），
            输入未命中 ¥{pricing.inputCacheMissIdle} / ¥{pricing.inputCacheMissPeak}，
            输出 ¥{pricing.outputIdle} / ¥{pricing.outputPeak}。
          </div>
          <div>
            高峰：{pricing.peakHours || '周一至周五 09:00-12:00、14:00-18:00'}。
            价格取自 {pricing.quotedOn || '—'} 官网，{pricing.note || ''}。
            <a href={pricing.sourceUrl} target="_blank" rel="noreferrer noopener">
              核对官方价格
            </a>
          </div>
        </footer>
      </div>
    </div>
  );
}
