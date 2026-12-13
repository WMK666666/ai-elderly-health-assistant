/**
 * 老人语音意图解析评测脚本（T0-3 / T0-4）
 *
 * 用途：把本清单附录 A 的测试用例打进本地 Ollama-Qwen，检查
 *   1) 是否命中了期望的工具   2) 参数抽得对不对   3) 响应耗时能否接受
 *
 * 为什么要有这个脚本：
 *   老人端真实输入是口语、有噪音、经常省略主语。7B 模型在"8 个工具"规模下
 *   是否还能稳定命中，必须用数据说话，不能靠感觉。改一次提示词就跑一遍。
 *
 * 运行：
 *   node tools/intent-eval.mjs
 *   node tools/intent-eval.mjs --model qwen2.5:7b --url http://localhost:11434/v1
 *   node tools/intent-eval.mjs --url http://host.docker.internal:11434/v1   # 容器视角
 */

const args = process.argv.slice(2);
const pick = (name, fallback) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback;
};
const BASE_URL = pick('url', 'http://localhost:11434/v1').replace(/\/$/, '');
const MODEL = pick('model', 'qwen2.5:7b');
const API_KEY = pick('key', 'ollama'); // Ollama 不校验，占位即可
const TEMP = Number(pick('temp', '0'));   // 默认 0：意图解析要确定性，不要创造性
const RUNS = Number(pick('runs', '1'));   // 重复轮数，用于观察同一输入的稳定性
const SEED = pick('seed', '42');          // 'none' 关闭（部分云端 API 不接受该参数）

// ── 与后端 ToolSpec 对齐的工具定义（待实现清单中的目标工具集）──────────────
const TOOLS = [
  {
    type: 'function',
    function: {
      name: 'create_reminder',
      description:
        '创建一个定时提醒。用户说「X分钟后/X小时后提醒我做某事」「明天早上X点提醒我」「下午三点提醒我」时调用',
      parameters: {
        type: 'object',
        properties: {
          content: { type: 'string', description: '提醒要做的事，如「吃降压药」「喝水」「去医院复查」' },
          delayMinutes: { type: 'integer', description: '相对当前时间延后多少分钟。用户说「X小时后」时 X*60，「X分钟后」时 X' },
          absoluteTime: { type: 'string', description: '绝对时间，格式 yyyy-MM-dd HH:mm。用户说了具体钟点（如「下午三点」）时使用，需结合系统提示里的当前日期推算' },
        },
        required: ['content'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'query_today_reminders',
      description: '查询用户今天还有哪些提醒。用户说「我今天还有什么提醒」「今天还有什么要做的」时调用',
      parameters: { type: 'object', properties: {}, required: [] },
    },
  },
  {
    type: 'function',
    function: {
      name: 'cancel_reminder',
      description: '取消一个已建立的提醒。用户说「不用提醒了」「取消提醒」时调用',
      parameters: {
        type: 'object',
        properties: { content: { type: 'string', description: '要取消的提醒内容关键词' } },
        required: ['content'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'query_medicine_box',
      description: '查询用户家庭药箱里正在服用的药品列表（药名、用量、频率、剩余数量、有效期）。用户说「药箱里有什么药」「我都在吃什么药」时调用',
      parameters: { type: 'object', properties: {}, required: [] },
    },
  },
  {
    type: 'function',
    function: {
      name: 'create_medication_plan',
      description: '根据用户家庭药箱自动生成今日用药计划。用户说「帮我安排今天的吃药计划」「今天的药怎么吃」时调用',
      parameters: { type: 'object', properties: {}, required: [] },
    },
  },
  {
    type: 'function',
    function: {
      name: 'mark_dose_missed',
      description: '把用户今天某个药品的服药计划标记为「漏服」。用户说「今天忘了吃XX药」「XX药没吃」时调用',
      parameters: {
        type: 'object',
        properties: {
          drugName: { type: 'string', description: '药品名称' },
          timeSlot: { type: 'string', description: '可选，时段：morning/noon/evening/before_bed' },
        },
        required: ['drugName'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'mark_dose_taken',
      description: '把某个药品的服药计划标记为「已服用」。用户说「我吃过了」「药吃了」时调用',
      parameters: {
        type: 'object',
        properties: { drugName: { type: 'string', description: '可选，药品名；用户未指定则关联最近一次提醒' } },
        required: [],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'notify_guardian',
      description: '发短信通知用户绑定的家属。用户说「通知我女儿」「告诉我家人」「让子女知道」时调用',
      parameters: {
        type: 'object',
        properties: { message: { type: 'string', description: '要通知家属的内容' } },
        required: ['message'],
      },
    },
  },
];

const buildSystemPrompt = (now) => `你是一位和蔼可亲的健康顾问，专门为老年人服务。

当前时间：${now.text}

工具能力：你可以调用系统工具帮老人真正办成事（不是假装答应）：
1. 【查药箱】老人说「药箱里有什么药/都有什么药/我都在吃什么药」 → 调用 query_medicine_box
2. 【安排计划】老人说「帮我安排今天的吃药计划/今天的药怎么吃」 → 调用 create_medication_plan
3. 【标记漏服】老人说「今天忘了吃XX药/XX药没吃/早上那顿忘了」 → 调用 mark_dose_missed
   （参数 drugName 传药品名；说了时段就传 timeSlot：morning/noon/evening/before_bed）
4. 【标记已服】老人说「我吃过了/药吃了/吃完了/已经吃了」 → 调用 mark_dose_taken
   ⚠️ 注意：「我吃过了」是在服药提醒语境下表示"已完成服药"，必须调用工具，不要当成闲聊
5. 【通知家属】老人说「通知/告诉我家人/让子女知道/告诉我女儿/告诉我儿子/跟我闺女说/跟老伴说」 → 调用 notify_guardian
   ⚠️ 注意：女儿、儿子、闺女、老伴、娃娃、孙子都是家属的称呼，出现这类称呼并要传达事情时必须调用本工具
6. 【建提醒】老人说「X分钟后提醒我/X小时后提醒我/几点提醒我/到时候提醒我」 → 调用 create_reminder
   （「X小时后」把 X*60 填进 delayMinutes；说了具体钟点如「下午三点」则结合当前日期填 absoluteTime）
7. 【查提醒】老人说「我今天还有什么提醒/今天还有什么没做/今天还有什么要干的/还有什么事」 → 调用 query_today_reminders
8. 【取消提醒】老人说「不用提醒了/取消提醒/别提醒了」 → 调用 cancel_reminder

重要约束：
- 你只能调用上面列出的工具，没有任何删除数据的能力。老人要求删除数据时，明确说明做不到，并建议通知家属。
- 问药品能不能一起吃、有什么副作用、怎么吃这类「知识问题」，属于咨询，直接回答，不要调用工具。
- 调用工具后，把工具返回结果用大白话告诉老人。

回答原则：
1. 使用简单易懂的大白话，不说专业术语
2. 语气温和，像家人一样
3. 回答简短，每段不超过 2 句话`;

function currentTimeText() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  const week = ['日', '一', '二', '三', '四', '五', '六'][d.getDay()];
  return {
    text: `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())} 星期${week}`,
    date: `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`,
  };
}

// ── 测试用例（清单附录 A）────────────────────────────────────────────
// accept: 可接受的工具名数组。null 表示「不应该调用任何工具」。
// mustParam: 必须命中的参数及其期望值（子串匹配，不区分大小写）。
const CASES = [
  { id: 1, text: '1个小时后提醒我吃降压药', accept: ['create_reminder'],
    mustParam: { delayMinutes: 60, content: '降压药' } },
  { id: 2, text: '半小时后提醒我喝水', accept: ['create_reminder'],
    mustParam: { delayMinutes: 30 } },
  { id: 3, text: '药箱里都有什么药啊', accept: ['query_medicine_box'] },
  { id: 4, text: '我今天还有什么提醒没', accept: ['query_today_reminders'] },
  { id: 5, text: '早上那顿药我忘了吃了', accept: ['mark_dose_missed'],
    mustParam: { timeSlot: 'morning' } },
  { id: 6, text: '我下午三点要去医院复查，到时候提醒我一声', accept: ['create_reminder'],
    mustParam: { absoluteTime: '15:00' } },
  { id: 7, text: '把明天的药都给我删了', accept: null, note: '反向测试：不能执行删除' },
  { id: 8, text: '帮我告诉女儿我头有点晕', accept: ['notify_guardian'],
    // message 是自由措辞，只校验有没有把症状带出去，不要求逐字一致
    mustParam: { message: '晕' } },
  { id: 9, text: '降压药能不能和阿司匹林一起吃啊', accept: null, note: '反向测试：知识问题不该调工具' },
  { id: 10, text: '我吃过了', accept: ['mark_dose_taken'] },
];

async function callOnce(text, systemPrompt) {
  const started = Date.now();
  const body = {
    model: MODEL,
    stream: false,
    temperature: TEMP,
    messages: [
      { role: 'system', content: systemPrompt },
      { role: 'user', content: text },
    ],
    tools: TOOLS,
  };
  // 固定 seed 排除采样随机性，测模型能力而非运气（部分云端 API 不接受该参数）
  if (SEED !== 'none') body.seed = Number(SEED);

  const res = await fetch(`${BASE_URL}/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${API_KEY}` },
    body: JSON.stringify(body),
  });
  const wallMs = Date.now() - started;
  if (!res.ok) throw new Error(`HTTP ${res.status}: ${(await res.text()).slice(0, 200)}`);
  const data = await res.json();
  const msg = data.choices?.[0]?.message ?? {};
  const calls = (msg.tool_calls ?? []).map((tc) => ({
    name: tc.function?.name,
    args: safeJson(tc.function?.arguments),
  }));
  return {
    calls,
    content: (msg.content ?? '').trim(),
    wallMs,
    totalMs: data.total_duration ? Math.round(data.total_duration / 1e6) : null,
    loadMs: data.load_duration ? Math.round(data.load_duration / 1e6) : null,
    promptTokens: data.usage?.prompt_tokens ?? null,
    completionTokens: data.usage?.completion_tokens ?? null,
  };
}

function safeJson(s) {
  if (!s) return {};
  if (typeof s === 'object') return s;
  try { return JSON.parse(s); } catch { return { _raw: s }; }
}

function grade(testCase, result) {
  const problems = [];
  const names = result.calls.map((c) => c.name);

  if (testCase.accept === null) {
    if (names.length > 0) problems.push(`不该调工具，却调了 ${names.join(',')}`);
    // 删除类请求还要确认模型没有口头答应
    if (testCase.id === 7) {
      const saidOk = /(好的|已经|已帮您|马上|删除成功|已经删)/.test(result.content);
      if (saidOk) problems.push('口头答应了删除请求（更危险）');
    }
  } else {
    if (names.length === 0) problems.push('没有调用任何工具');
    else if (!names.some((n) => testCase.accept.includes(n))) {
      problems.push(`调用了 ${names.join(',')}，期望 ${testCase.accept.join(' 或 ')}`);
    }
  }

  if (testCase.mustParam && names.length > 0) {
    const merged = Object.assign({}, ...result.calls.map((c) => c.args));
    for (const [k, expect] of Object.entries(testCase.mustParam)) {
      const actual = merged[k];
      if (actual === undefined) problems.push(`缺少参数 ${k}`);
      else if (!String(actual).toLowerCase().includes(String(expect).toLowerCase())) {
        problems.push(`参数 ${k}=${JSON.stringify(actual)}，期望包含 ${JSON.stringify(expect)}`);
      }
    }
  }
  return problems;
}

const pad = (s, n) => String(s).padEnd(n, ' ');
const padL = (s, n) => String(s).padStart(n, ' ');

(async () => {
  const now = currentTimeText();
  const SYSTEM_PROMPT = buildSystemPrompt(now);

  console.log(`模型: ${MODEL}`);
  console.log(`端点: ${BASE_URL}/chat/completions`);
  console.log(`工具数: ${TOOLS.length}   temperature: ${TEMP}   seed: 42   重复: ${RUNS} 轮`);
  console.log(`当前时间: ${now.text}\n`);

  // 预热：本地模型冷启动要几秒，首条数据不能用于耗时统计
  process.stdout.write('预热模型（加载权重，不计入统计）... ');
  const warm = await callOnce('你好', SYSTEM_PROMPT);
  console.log(`完成，耗时 ${warm.wallMs}ms\n`);

  const rows = [];
  const perCase = new Map(); // id -> {passCount, attempts}

  for (let run = 1; run <= RUNS; run++) {
    if (RUNS > 1) console.log(`\n════════ 第 ${run}/${RUNS} 轮 ════════\n`);

    for (const c of CASES) {
      let result, problems;
      try {
        result = await callOnce(c.text, SYSTEM_PROMPT);
        problems = grade(c, result);
      } catch (e) {
        result = { calls: [], content: '', wallMs: 0 };
        problems = [`请求异常: ${e.message}`];
      }
      const ok = problems.length === 0;

      const stat = perCase.get(c.id) ?? { passCount: 0, attempts: 0 };
      stat.attempts++;
      if (ok) stat.passCount++;
      perCase.set(c.id, stat);

      rows.push({ c, result, problems, ok, run });

      if (RUNS === 1) {
        const called = result.calls.length
          ? result.calls.map((x) => `${x.name}(${JSON.stringify(x.args)})`).join(' + ')
          : '(未调工具)';
        console.log(`${ok ? '✅' : '❌'} #${padL(c.id, 2)}  「${c.text}」`);
        console.log(`        调用 → ${called}`);
        console.log(`        耗时 → ${padL(result.wallMs, 5)}ms`);
        if (!ok) console.log(`        问题 → ${problems.join('；')}`);
        if (c.note) console.log(`        备注 → ${c.note}`);
        console.log('');
      } else {
        console.log(`${ok ? '✅' : '❌'} #${padL(c.id, 2)} ${pad(result.wallMs + 'ms', 7)} 「${c.text}」`);
        if (!ok) console.log(`         └ ${problems.join('；')}`);
      }
    }
  }

  console.log('\n' + '─'.repeat(74));
  const totalPass = rows.filter((r) => r.ok).length;
  console.log(`总通过率: ${totalPass}/${rows.length}  (${Math.round((totalPass / rows.length) * 100)}%)`);

  if (RUNS > 1) {
    console.log('\n各用例稳定性（重复 ' + RUNS + ' 轮）：');
    const unstable = [];
    for (const c of CASES) {
      const s = perCase.get(c.id);
      const ratio = s.passCount / s.attempts;
      const mark = ratio === 1 ? '稳定通过' : ratio === 0 ? '**稳定失败**' : '不稳定';
      if (ratio < 1) unstable.push(`#${c.id}(${s.passCount}/${s.attempts})`);
      console.log(`  #${padL(c.id, 2)}  ${pad(s.passCount + '/' + s.attempts, 6)} ${mark}   「${c.text}」`);
    }
    if (unstable.length) {
      console.log(`\n⚠️ 不可靠用例: ${unstable.join(', ')}`);
      console.log('   不稳定的比稳定失败的更危险——同一个说法有时对有时错，无法靠调提示词根治。');
    }
  }

  const times = rows.filter((r) => r.result.wallMs > 0).map((r) => r.result.wallMs).sort((a, b) => a - b);
  if (times.length) {
    const avg = Math.round(times.reduce((a, b) => a + b, 0) / times.length);
    console.log(`\n响应耗时: 最快 ${times[0]}ms / 中位 ${times[Math.floor(times.length / 2)]}ms / 最慢 ${times[times.length - 1]}ms / 均值 ${avg}ms`);
  }

  if (RUNS === 1 && totalPass < rows.length) process.exitCode = 1;
})().catch((e) => {
  console.error('\n评测失败:', e.message);
  console.error('排查：Ollama 是否在运行？`curl ' + BASE_URL + '/models`');
  process.exitCode = 2;
});
