# 安芯守护

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](./LICENSE)
[![Java](https://img.shields.io/badge/Java-17-orange.svg)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-2.7.18-6DB33F.svg)](https://spring.io/projects/spring-boot)
[![React](https://img.shields.io/badge/React-18.2-61DAFB.svg)](https://react.dev/)
[![Tests](https://img.shields.io/badge/tests-1318%20passing-brightgreen.svg)](#)
[![CI](https://github.com/WMK666666/ai-elderly-health-assistant/actions/workflows/ci.yml/badge.svg)](https://github.com/WMK666666/ai-elderly-health-assistant/actions/workflows/ci.yml)
[![Docker Compose](https://img.shields.io/badge/Docker%20Compose-4%20services-2496ED.svg)](#快速开始)

老人对着麦克风说一句话，系统听懂、复述、等他点头、再把事办成。

面向**独居 / 空巢老人**的用药安全与健康管理应用：老人端以**语音**为主入口（打字是备选），
家属端做远程监护与周报接收。系统分**老人端**与**家属端**双端，角色登录后自动分流。

## 项目简介

一句话说清这个系统在做什么：**让不识字、不会打字、记性也不好的老人，光靠说话就能把吃药这件事管起来，
并且让远在外地的子女看得见。**

三条主线：

1. **AI 语音管家（Function Calling）** —— 老人按住麦克风说一句「我吃过降压药了」，
   AI 不是回一句话，而是**真的去改数据**：记服药、建提醒、往药箱加药、把过期的扔掉。
   会改数据的动作一律**先复述再执行**（写操作二次确认），药名听岔了**先反问再动手**。
   目前共 **20 个工具**，覆盖「查 / 加 / 改 / 停 / 记 / 提醒 / 通知 / 带路 / 念课文」九类。
2. **RAG 用药知识库** —— 回答基于检索资料生成，**可溯源**、降幻觉；检索时自动带上**这位老人自己的**
   药箱与健康档案（过敏史 / 慢病史 / 肝肾功能），问题问的是「我」能不能吃，答的就是「我」的答案。
   三级离线降级（向量 → 关键词 → 本地直出），断网也答得出来。
3. **两条时间线各管各的** —— 医生开的药按**绝对时刻**提醒（`elder_reminder`，一行 = 一个疗程）；
   日常吃药按**日期 + 时段**排日历（`medication_plan`，0 点照抄昨天）。两条线各自记账、互不串味。

技术上的取舍都写在代码注释里，其中最要紧的一条：**急救链路刻意不开放模型降级** ——
本地 7B 模型对「胸痛怎么办」即兴发挥，远比一批人工审核过的离线应答危险。

## 技术栈

### 前端
- React 18 + react-scripts 5.0.1（CRA），`http-proxy-middleware` 代理转发
- 老人端：大字体、高对比、**语音优先**（按住说话）、离线可用（Service Worker）
- 家属端：移动端风格（max-width 480px，底部 Tab 导航）
- 语音两条出口：浏览器 `speechSynthesis` + 后端百度 TTS，**前者 1.2 秒内没出声就自动切后者**
  （没装中文语音包的机器上，`speak()` 不报错也不出声，只能靠超时反推）

### 后端
- Spring Boot 2.7.18 + MyBatis-Plus 3.5.5，MySQL 8.0 + Redis
- Spring Security + JWT（BCrypt 密码加密，无状态鉴权）
- Flyway 版本化迁移（**V1 ~ V25**，30 张表，无需手动执行 SQL）
- Hutool；阿里云 OSS（药品图片，可选）；百度 OCR（药盒识别）
- 百度 TTS / ASR（语音播报与语音输入，未配 Key 自动降级 Web Speech API）
- DeepSeek（问答生成 / 冲突分析 / 意图解析 / Function Calling）
- SiliconFlow `bge-m3`（RAG 向量化，1024 维；未配 Key 自动降级内置哈希向量）

### AI 链路设计（这块是本项目的重点）

- **意图解析三段降级**：规则层（正则，零网络依赖，接住最高频那几句）→ DeepSeek（主力）→
  Ollama `qwen2.5:7b`（离线兜底）。通道顺序由 `ai.intent.chain` 配置，默认 `rule,deepseek,ollama`。
  ⚠️ **急救链路 `SAFETY_CRITICAL_CHAIN` 刻意不开放降级**。
- **写操作二次确认**：建提醒 / 加药 / 改药箱 / 记服药 … 一律先复述给老人，点「好」才落库。
  待确认件存 Redis（**一次性 + 5 分钟 TTL，取出即删**）；老人**改口说别的，旧待确认件立即作废**。
- **多轮追问槽位**：一句话说不全（缺药名 / 缺时间 / 缺哪一顿）就**逐项追问**；
  听不清**不当成换话题**，半成品原样留着重问（`retries ≤ 2`）。
- **「我知道了」≠「我吃了」**：销账的铁证是**动作词**，含糊应一声不记账。
- **档案进回答**：问「能不能吃」类问题时，档案里的过敏史 / 慢病史 / 肝肾功会一并进 prompt；
  **过敏史那一栏是空的 ⇒ 如实说答不了**（不检索、不调模型），并请家人补档案。
  ⚠️ 判据只认 `null` / 纯空白 —— 「无药物过敏史」是**确认过没有**，照答不拒。
- **规则层硬拦**：形如「能不能吃 / 能不能喝 / 能不能一起」的问句，在模型之前就被规则层截住走问答链路 ——
  **模型说不听的事，规则层收口**。
- **SafetyGuard**：prompt 注入、索要危险剂量等一律**拒绝且不调用 LLM**，全链路兜底统一免责声明。

## AI 能办的事（20 个工具）

这是本项目区别于「问答机器人」的地方：老人说的话会被翻译成对系统的**真实操作**。

| 类别 | 工具 | 老人会怎么说话 |
|---|---|---|
| 查 | `query_medicine_box` | 「我药箱里还有什么药」 |
| 查 | `query_today_reminders` | 「我今天还有什么没吃」 |
| 查 | `query_medication_plan` | 「我早上要吃几样」 |
| 药箱 | `add_medicine_box` | 「新买了一盒阿司匹林，帮我记上」 |
| 药箱 | `update_medicine_box` | 「这盒改成一天两次」 |
| 药箱 | `adjust_medicine_quantity` | 「我数了降压药还剩 25 片」 |
| 药箱 | `finish_medicine_box` | 「这盒吃完了」 |
| 药箱 | `discard_expired_medicine` | 「这盒过期了，扔了吧」 |
| 药箱 | `stop_medicine` | 「这个药以后不吃了」 |
| 计划 | `create_medication_plan` | 「降压药安排每天早上一片」 |
| 计划 | `create_drug_course` | 「医生开了两周的阿莫西林，一天三次」 |
| 提醒 | `create_reminder` | 「下午三点提醒我量血压」 |
| 提醒 | `cancel_reminder` | 「把下午三点那个提醒取消掉」 |
| 记账 | `mark_dose_taken` | 「我吃过药了」 |
| 记账 | `acknowledge_alerts` | 「我知道了」（把到点提醒销掉） |
| 健康 | `record_vital_sign` | 「我血压 150 95」（说一句就记下来，没报全就追问） |
| 健康 | `query_vital_signs` | 「我这周血压怎么样」 |
| 通知 | `notify_guardian` | 「通知我女儿，我今天头晕」 |
| 带路 | `open_module` | 「带我去药箱」——7 个页面白名单内跳转 |
| 念读 | `daily_lesson_action` | 「念一下今日养生」/「接着念」/「不听了」 |

> 名单是**唯一真源**（`ToolSpec`）：工具的触发话术、给模型的 description、界面上给老人看的引导
> 都由同一处生成，避免"文案三处各写一遍、漏改一处就静默失效"。

## 快速开始

### 环境要求

- Node.js >= 18
- JDK 17
- MySQL >= 8.0
- Maven >= 3.6

### 1. 克隆项目

```bash
git clone https://gitee.com/wang-mingkaioio/ai-elderly-health-assistant.git
cd ai-elderly-health-assistant
```

### 2. 数据库初始化（Flyway 自动迁移，推荐）

项目已集成 **Flyway**，**无需手动执行任何 SQL**：

1. 确保 MySQL 已启动，在 `application-local.properties` 里配好密码（见下一步）
2. 直接启动后端，Flyway 会自动：库不存在则建库 `elderly_medication` → 按版本顺序执行
   `db/migration/` 下的迁移脚本 → 记录到 `flyway_schema_history`，**升级时自动跑增量**

迁移脚本一览（V1 ~ V25）：

| 版本 | 说明 |
|------|------|
| V1 | 建表：19 张核心表（用户 / 药品 / 药箱 / 计划 / 家属端等）+ 外键 |
| V2 | 基础数据（测试账号、药品库、关键词、别名） |
| V3 | 生产支撑表（通知发件箱 / 异步任务 / 刷新会话） |
| V4 | 药箱数量字段升级为 `DECIMAL` |
| V5 | RAG 知识切片表 `knowledge_chunk` |
| V6 | 知识来源标注列 `source_ref`（回答可溯源） |
| V7 | RAG 回答反馈表（👍/👎 闭环） |
| V8 | 短信通知 `phone` 列扩容（AES 密文 44 字符 > 原 varchar(20) 的存量 bug） |
| V9 | 反馈表补 `updated_at`（MyBatis-Plus 自动填充） |
| V10 | 老人定时提醒表 `elder_reminder`（任意时刻提醒，不塞进时段制计划） |
| V11 | `elder_reminder` 主键补自增（建表时漏了 → INSERT 静默失败） |
| V12 | 对话记录表补 `updated_at` |
| V13 | 药箱剂量 / 频次列放宽为可空（老人只会说"一天一片"，说不出频次） |
| V14 | 计划剂量 / 时刻列放宽为可空 |
| V15 | 提醒支持重复（**一行 = 一个疗程**，不预生成 N 行） |
| V16 | 药箱补「这盒上显示的药名」列 |
| V17 | 回填上述列的历史数据 |
| V18 | 提醒支持「过 N 分钟再说」的间隔重复 |
| V19 | 提醒的通知 / 播报开关 |
| V20 | 药箱时段（早 / 中 / 晚 / 睡前） |
| V21 | 补服标记（`late_taken`）+ 通知引用 |
| V22 | 提醒发生记录 `elder_reminder_occurrence`（提醒线每次到点落一次账） |
| V23 | 老人自测体征记录 `elder_vital_record`（血压 / 血糖，一天一行） |
| V24 | AI 调用用量日志 `ai_usage_log`（token / 缓存命中 / 费用 / 成败，监控页数据源） |
| V25 | 官方余额快照 `ai_balance_snapshot`（用真实扣费对账估算值） |

> **老库平滑升级**：已用旧脚本初始化过的库，首次启动会自动 baseline 到 V1 再跑增量，不会重复建表。
>
> **手动脚本（已废弃，仅供排查）**：`init_database.sql` / `init_drug_data.sql` / `init_guardian_tables.sql` /
> `init_weekly_report_table.sql` 及 `init_database.bat|sh` 仍保留，但**新环境请直接用 Flyway**。

### 3. 后端配置

```bash
cp backend/src/main/resources/application-local.properties.example \
   backend/src/main/resources/application-local.properties
```

编辑 `application-local.properties`（该文件已被 `.gitignore` 忽略）：

```properties
# MySQL 密码（必填）
spring.datasource.password=你的MySQL密码

# 阿里云 OSS（可选，留空即禁用）
aliyun.oss.access-key-id=
aliyun.oss.access-key-secret=

# 百度 OCR（药盒识别）
baidu.ocr.app-id=your_baidu_ocr_app_id
baidu.ocr.api-key=your_baidu_ocr_api_key
baidu.ocr.secret-key=your_baidu_ocr_secret_key

# 百度 TTS（语音播报）
baidu.tts.appId=your_baidu_tts_app_id
baidu.tts.apiKey=your_baidu_tts_api_key
baidu.tts.secretKey=your_baidu_tts_secret_key

# DeepSeek（问答生成 / 冲突分析 / 意图解析 / 工具调用）
deepseek.api-key=sk-your_deepseek_api_key_here

# SiliconFlow bge-m3（RAG 语义检索，可选但强烈推荐）
# 不填则用内置降级向量（512 维，精度受限）；填了才"懂语义"（如"这药和降压药一起吃行不行"）
ai.embedding.api-key=sk-your_siliconflow_api_key_here

# 百度 ASR（语音输入，可选）
# 不填则自动降级浏览器 Web Speech API（仅 Chrome）；填了跨浏览器可用
# 注：容器部署下这两项由环境变量 BAIDU_ASR_API_KEY / BAIDU_ASR_SECRET_KEY 注入，
#     留空则自动复用 TTS 的 Key
baidu.asr.api-key=
baidu.asr.secret-key=
```

> OSS 的 key 留空时系统自动禁用 OSS，不影响其他功能。

### 4. 启动后端

```bash
cd backend
mvn spring-boot:run
```

后端启动后访问 http://localhost:8080 。

### 5. 启动前端

```bash
cd frontend
npm install
npm start
```

前端启动后访问 http://localhost:3000 。

> 遇到代理问题：删掉 `node_modules` 和 `package-lock.json` 后重新 `npm install`。

### 6. 测试账号

初始化后可用以下账号登录（密码统一 `123456`）：

| 用户名 | 角色 | 姓名 | 备注 |
|--------|------|------|------|
| `laowang` | 老人 | 王阿姨 | 有家庭药箱与用药计划；档案填了「无药物过敏史」 |
| `laoli` | 老人 | 李大爷 | 冠心病 / 脑梗后遗症用药；**青霉素过敏** |
| `zhangsan` | 家属 | 张三 | 绑定王阿姨 |
| `zhaosi` | 家属 | 赵四 | 绑定李大爷 |
| `xiaomei` | 家属 | 小美 | 磺胺过敏史 |

> 另有若干以真实姓名建的联调账号（如 `王哥来了`，档案记着**芒果过敏**），
> 用于验证「档案真的进了回答」这类场景。
>
> 登录后按角色自动分流：老人 → 老人端首页，家属 → 家属端移动端页面。

### 7. Docker 一键部署（推荐）

`docker-compose.yml` 一条命令拉起 MySQL + Redis + 后端 + 前端四个服务。

**第一步：准备环境变量**

```bash
cp .env.example .env
```

| 变量 | 说明 |
|------|------|
| `MYSQL_ROOT_PASSWORD` | MySQL root 密码（建议长随机串） |
| `MYSQL_APP_PASSWORD` | 应用账号 `medication_app` 的密码 |
| `REDIS_PASSWORD` | Redis 密码 |
| `JWT_SECRET` | JWT 签名密钥（**至少 32 字符**） |
| `JWT_ACCESS_EXPIRATION` / `JWT_REFRESH_EXPIRATION` | 访问令牌 / 刷新令牌有效期（毫秒，默认 `1800000` / `2592000000`） |
| `JWT_REFRESH_COOKIE_SECURE` | 刷新 Cookie 是否仅走 HTTPS（默认 `true`；纯 HTTP 本地调试时设为 `false`） |
| `PHONE_ENCRYPT_KEY` | 手机号加密密钥，**长度必须是 16/24/32 字节**（AES 要求）；配错时通知日志不落手机号，不会写入明文 |
| `APP_CORS_ALLOWED_ORIGINS` | 允许的前端来源，如 `http://localhost` |
| `DEEPSEEK_API_KEY` | DeepSeek Key（AI 回答生成，可选） |
| `SILICONFLOW_API_KEY` | bge-m3 语义检索用（可选）。留空时向量检索降级为 512 维本地哈希，项目仍可正常运行 |
| `BAIDU_OCR_API_KEY` / `BAIDU_OCR_SECRET_KEY` | 百度 OCR（拍照识药）；留空则该功能不可用 |
| `BAIDU_TTS_API_KEY` / `BAIDU_TTS_SECRET_KEY` | 百度语音合成（播报）；留空降级浏览器自带语音 |
| `ALIYUN_OSS_BUCKET` / `ALIYUN_OSS_ENDPOINT` / `ALIYUN_OSS_REGION` | 阿里云 OSS 客户端配置，**当前代码中尚未接入业务调用**（药盒照片上传走容器本地卷 `uploads-data`），属预留能力。只有填了 `ALIYUN_OSS_ACCESS_KEY_ID` 与 `ALIYUN_OSS_ACCESS_KEY_SECRET` 才会创建 OSS 客户端 |
| `MONITOR_PASSWORD` / `ADMIN_TOKEN` | 运维入口口令：前者控制 `/system` 监控页，后者控制知识库入库接口；留空则对应入口关闭 |
| `BAIDU_ASR_API_KEY` / `BAIDU_ASR_SECRET_KEY` | 百度语音识别 Key（可选；**留空自动复用 TTS 的 Key**） |

**第二步：启动**

```bash
docker compose up -d --build
```

**第三步：访问**

- 前端：http://localhost（默认 `HTTP_PORT=80`，可在 `.env` 改）
- 接口：经前端 nginx 反代，路径形如 http://localhost/api/users/login
  （后端 8080 只在 compose 内部网络上 `expose`，**没有映射到宿主机**，直接在浏览器开 8080 会连不上）

**说明：**

- 表结构与基础数据由后端启动时的 Flyway 自动完成，无需手动 SQL
- 数据持久化在 volumes（`mysql-data` / `redis-data` / `uploads-data`），删容器不丢数据
- 停止：`docker compose down`；彻底清理（含数据）：`docker compose down -v`
- 开发热更：`docker compose -f docker-compose.dev.yml up`
- HTTPS 部署：参考 `docker-compose.https.yml`（需配证书）
- ⚠️ **改了代码要重建镜像才算部署**：`docker compose build backend frontend && docker compose up -d`

## 项目文档

| 文档 | 内容 |
|------|------|
| [安芯守护系统项目综合文档.md](./docs/安芯守护系统项目综合文档.md) | 项目全景：背景 / 架构 / 功能 / 数据模型 |
| [ARCHITECTURE.md](./docs/ARCHITECTURE.md) | 架构说明 |
| [API.md](./docs/API.md) | 接口清单 |
| [RAG实现讲解.md](./docs/RAG实现讲解.md) | RAG 原理 + 本项目实现逐段讲解 + 面试 Q&A（入门） |
| [RAG实现讲解2-进阶.md](./docs/RAG实现讲解2-进阶.md) | 循环依赖解耦 / 接入法 / 检索质量兜底 / 引用体系 / 流式（进阶） |
| [RAG演示话术.md](./docs/RAG演示话术.md) | 演示 3 个场景（可溯源问答 / 药箱个性化 / 降级兜底）+ 答辩备答 |
| [FunctionCalling与回答质量评测.md](./docs/FunctionCalling与回答质量评测.md) | 工具调用实现 / 评测集 / 👍👎 反馈闭环 / 注入防护 |
| [AI功能配套文件.md](./docs/AI功能配套文件.md) | AI 能力配套说明 |
| [视频演示稿.md](./docs/视频演示稿.md) | 演示视频口播稿 |
| [SECURITY.md](./SECURITY.md) | 安全策略与漏洞报告流程 |

## 功能截图

> 全部截图取自当前 `main` 分支的实际运行界面（Docker Compose 四容器启动后真机截取，非设计稿）。

系统架构 —— 老人端 / 家属端 / 后端 / MySQL / Redis / 外部 AI 与语音服务的整体关系：

![系统架构](docs/images/architecture.png)

### 老人端

登录后首页 —— 常用功能、SOS 紧急求助、今日养生科普：

![老人端首页](docs/images/elder-home.png)

用药日历 —— 按日期 + 时段排的日常用药，一眼看清这一顿吃没吃：

![用药日历](docs/images/elder-calendar.png)

家庭药箱 —— 搜索 / 新增 / 多选，药品状态一目了然：

![家庭药箱](docs/images/elder-box.png)

拍照识药 —— 拍药盒 / 说明书，OCR 认字后自动填药品信息：

![拍照识药](docs/images/elder-ocr.png)

用药冲突检测 —— 药品之间、药品与食物、药品与本人过敏史 / 慢病的相互作用提示：

![用药冲突检测](docs/images/elder-conflict.png)

用药问问 —— RAG 用药知识问答：引用可溯源、药箱个性化、大字条目化、荧光笔高亮：

![用药问问](docs/images/elder-rag.png)

健康记录 —— 血压 / 血糖等体征的趋势与录入（支持一句话口述记数据）：

![健康记录](docs/images/elder-health.png)

AI 紧急助手 —— 红色呼叫家人一键直达，紧急情况分类标签引导：

![AI 紧急助手](docs/images/elder-ai.png)

### 家属端（移动端风格）

仪表盘 —— 关联老人、紧急事件、临期药品三项核心指标：

![家属端仪表盘](docs/images/guardian-dashboard.png)

老人详情 —— 今日用药计划、紧急事件、临期药品分块展示，一屏掌握：

![老人详情](docs/images/guardian-elder-detail.png)

### 运维监控

系统监控（`/system`）—— AI 调用量、token 消耗、成功失败率、堆内存与线程池健康度：

![系统监控](docs/images/system-monitor.png)

## 功能特性

### 老人端

#### 一、AI 语音管家（按住说话就能办事）

老人按住右下角麦克风说一句话，系统判断这是「让 AI 办事」还是「问 AI 问题」。

- **20 个工具真办事**（见上文表格）：查药箱 / 建计划 / 建疗程 / 加药 / 改药箱 / 改数量 / 吃完 /
  扔过期 / 以后不吃 / 建提醒 / 取消提醒 / 记服药 / 销提醒 / 记体征 / 查体征 / 通知家属 / 带路跳页 / 念养生课文
- **会改数据的一律先复述**：点「好」才执行；**改口说别的，旧待确认件立即作废**（它只回答紧挨着的那一句）
- **药名听岔先反问**：同一件药的另一个名字（俗名 / 商品名）**不反问**；真听岔了才问
  「您说的是不是「XXX」？」，且**纠正后仍保留老人自己的说法**
- **多轮追问**：一句话缺药名 / 缺时间 / 缺哪一顿，就**逐项追问**；
  听不清**不当成"换话题"**，半成品原样留着重问（最多重问 2 次）
- **「我知道了」≠「我吃了」**：销账只认动作词，含糊应一声不记账
- **AI 带路**：说「带我看看我的药箱」，AI 在 **7 个页面白名单**内跳转，
  且**每句都先问一句「要我带您过去看看吗」**才跳（跳页也算改状态，走确认）
- **全链路降级可用**：Ollama 不可达 / DeepSeek 未配 / 模型全挂 / 断网 / 麦克风被拒，
  五个场景都有明确出口

#### 二、两条时间线（提醒线 + 日历线）

老人吃两种药：医生临时开的、和日常长期吃的。这两件事**记账方式根本不同**，所以分成两条线：

- **提醒线 `elder_reminder`**（医生开的药、临时提醒）：
  - 按**绝对时刻**提醒，每分钟扫描一次
  - **重复 = 一行一个疗程**（不预先生成 N 行）；到期自动滚动，过期只清算一次性提醒
  - 到点**前端弹窗 + 语音播报**，老人说「我知道了」即销账
  - 每次到点落一次账（`elder_reminder_occurrence`），家属端看到的"到底提没提醒过"以它为准
- **日历线 `medication_plan`**（日常吃药）：
  - 按**日期 + 时段**（早 / 中 / 晚 / 睡前）排，**0 点照抄昨天**（不按频率重推）
  - 服药确认 / 跳过 / 撤销，幂等操作
  - 漏服、补服（`late_taken`）分别记账
- **两条线各管各的**：提醒线不进用药统计与家属周报；只有「改吃法」会把两条线接上

#### 三、药箱管理（同名多盒是重点）

- 药品字典查询（关键词 / 类别 / 别名）、AI 智能搜索（别名 + 商品名解析）
- 家庭药箱 CRUD、状态过滤；**同一盒药可以有多盒**（药箱里几盒，日历里只算一份）
- 药盒拍照识别：百度 OCR → 药名 / 规格 / 有效期结构化 → 人工确认入库；支持批量识别
- 到期 / 过期预警（30 天）、过期药品一键清理
- 药箱里每盒药显示"这盒上的名字"，AI 认药、按钮、语音播报**都用同一个名字**，不会一处一个说法

#### 四、药品冲突检测

- 多药冲突检测（DeepSeek AI 深度分析）+ **本地规则快速检测**（不依赖 AI，毫秒级，用于新药入箱自动触发）
- **档案自动收口**：`/check`、`/analyze`、`/quick-check`、`/quick-check-local` 四条路径
  都在后端从登录态自动补上健康档案（过敏史 / 慢病史 / 肝肾功能 / 烟酒 / 孕期哺乳），
  前端不需要记"要调带档案的那个接口"
- 规则式过敏 / 慢病 / 肝肾冲突（如"青霉素过敏 + 阿莫西林"→ 禁止使用 + 替代建议）
- 新药入箱自动检测并告警

#### 五、紧急求助

- SOS 一键呼叫家人、8 大紧急情况分类标签引导
- 紧急联系人增删改查（首个自动设为主要联系人）
- 紧急事件记录，家属端可标记已处理

#### 六、用药问问（RAG 用药知识问答）

- 检索增强生成：问题 → 语义检索知识库（**944 条切片**）→ 基于资料回答，**引用可点击溯源**
- **带档案回答**：问「我能不能吃」类问题时，自动比对本人档案；
  **命中过敏第一句就说"不能吃"**，并说明「是您档案里记着的」
- **过敏史为空时如实拒答**：直接说「您还没填过敏史，我还不知道您过不过敏，抱歉不能直接回答您这个问题，
  建议让家里人补一下您的个人档案」——**不检索、不调模型**。
  同一句「芒果能不能吃」，档案里记着过敏和没记，答案正好相反；**答不出来就说答不出来，比给一个自信的错答案安全**
- **药箱个性化**：自动注入老人真实在吃的药（"根据您的药箱：XXX"）
- **流式输出**：SSE 打字机效果；三级降级（向量 → 关键词 → 本地直出），断网 / 无 Key 仍可用
- 老人友好：大字条目化、重点荧光笔高亮、🔊 播报、快捷提问胶囊（免打字）
- 知识外置：**加知识 = 加一个 .md 文件**（`resources/knowledge/`），重启自动入库
- 反馈闭环：回答下方「这个回答有用吗」👍/👎 落库，配合评测集持续校准

#### 七、今日养生（分段朗读）

- 每天生成一篇慢病科普（按老人的慢病史选材），支持语音「念一下今日养生」
- **分段念**：一次只念一段，念完**由右下角麦克风的 AI 追问**「这一段念完了，接着念下一段吗？」
  —— 老人是对着麦克风开口的，追问就该从麦克风出来，答「接着」继续、答「不听了」停下
- 按钮三态：`播报 / 暂停 / 继续听`；说「不想听了」= 换一篇（老口径）
- 到点提醒弹窗有**落盘账本**：刷新页面不会把同一批提醒重弹一遍

#### 八、多模态与体验

- 语音播报（百度 TTS，语速可调）；浏览器朗读**自带降级**（1.2 秒没出声切后端 TTS）
- 语音输入（百度 ASR；未配 Key 自动降级 Web Speech API）
- 老年友好界面（大字体、高对比度）、离线模式支持

### 家属端（移动端风格）

- **仪表盘**：关联老人数、紧急事件数、通知数；今日用药状态（已服 / 待服 / 漏服）
- **老人详情**：基本信息与健康档案、今日用药计划、紧急事件处理、临期药品预警、绑定 / 解绑
- **通知记录**：短信通知记录（漏服提醒 / 紧急事件 / 临期药品）与发送状态
- **AI 用药周报**：按周生成用药情况总结（`POST /api/weekly-report/generate`、`GET /latest`）
- **绑定管理**：通过老人用户名绑定 / 解绑；解绑后重新绑定自动恢复关联
- **家属端账号**：登录 / 注册 / 个人资料

## 项目结构

```
ai-elderly-health-assistant/
├── backend/                          # 后端服务（Spring Boot）
│   ├── src/main/java/com/example/backend/
│   │   ├── common/                   # 通用工具（响应体 / 雪花 ID / 时间时区 / 可食用性问题识别等）
│   │   ├── config/                   # 配置类（CORS / Security / OSS / OCR / TTS / 时区 / 降级链）
│   │   ├── controller/               # 16 个控制器
│   │   │   ├── AiController              # AI 对话 / 紧急咨询
│   │   │   ├── VoiceCommandController    # 语音指令入口 + 二次确认
│   │   │   ├── RagController             # RAG 问答 / 流式 / 入库 / 反馈
│   │   │   ├── DrugConflictController    # 冲突检测（四条路径均自动补档案）
│   │   │   ├── ElderReminderController   # 提醒线（到点 / 今日 / 销账）
│   │   │   ├── ElderNotificationController # 老人端通知
│   │   │   ├── ElderGuardianController   # 老人看自己的家属
│   │   │   ├── GuardianController        # 家属端 API
│   │   │   ├── PlanController            # 用药日历（计划 / 服药确认 / 补服）
│   │   │   ├── MedicineController        # 家庭药箱
│   │   │   ├── DrugController            # 药品字典
│   │   │   ├── DailyLessonController     # 今日养生
│   │   │   ├── WeeklyReportController    # AI 用药周报
│   │   │   ├── EmergencyController       # 紧急联系人 / SOS
│   │   │   ├── OcrController             # 药品图片识别
│   │   │   └── UserController            # 注册 / 登录 / 健康档案
│   │   ├── mapper/                   # MyBatis-Plus Mapper
│   │   ├── model/
│   │   │   ├── dto/  entity/  vo/
│   │   ├── service/
│   │   │   ├── ai/                   # 语音指令链路 + Function Calling
│   │   │   │   ├── AiToolService / ToolSpec      # 工具定义（触发话术单一真源）
│   │   │   │   ├── VoiceCommandService           # 判「办事 / 提问」+ 二次确认
│   │   │   │   ├── RuleIntentResolver            # 规则层（正则，零网络依赖）
│   │   │   │   ├── ToolCallOrchestrator          # 编排 + 通道降级 + 执行前拦截
│   │   │   │   ├── LlmProvider / LlmProviderRegistry # 模型通道注册（读 ai.intent.chain）
│   │   │   │   ├── WriteActionPolicy             # 哪些写操作必须先确认（写死的规则）
│   │   │   │   ├── PendingActionStore            # 待确认件（Redis 一次性 + 5 分钟 TTL）
│   │   │   │   ├── *SlotDraft / *Draft           # 多轮追问槽位（药箱 / 疗程 / 提醒 / 记服药 …）
│   │   │   │   ├── DrugNameSuggester / VoiceDrugNameResolver # 药名比对与纠错
│   │   │   │   ├── AppModule / DailyLessonAction # AI 带路白名单 / 养生念读动作
│   │   │   │   └── SpeechTextCleaner / ModelReplySanitizer # 念之前剥表情与引用编号
│   │   │   ├── rag/                  # RAG 检索增强生成
│   │   │   │   ├── RagEmbeddingService   # 双策略向量化（bge-m3 / 本地哈希降级）
│   │   │   │   ├── VectorStore / KeywordIndex # 内存向量 top-k / 中文 bigram 倒排
│   │   │   │   ├── RagIngestService      # 知识入库（Markdown + 药品动态抽取）
│   │   │   │   ├── RagSearchService      # 纯检索层（含分数兜底过滤）
│   │   │   │   └── RagService            # 问答编排（检索 → 增强 → 生成 + 档案注入 + 空过敏史拒答）
│   │   │   ├── reminder/             # 提醒线（分钟级扫描 / 疗程滚动 / 到点落账）
│   │   │   └── impl/                 # 服务实现（含服药结算、销账与补服口径）
│   │   └── task/                     # 定时任务（提醒扫描 / 计划复制 / 周报）
│   ├── src/main/resources/
│   │   ├── knowledge/                # 知识库（Markdown，加知识 = 加文件）
│   │   │   ├── drugs/                #   药品知识（817 个，开源数据集 CN-Drug-KG-800）
│   │   │   ├── guides/               #   慢病指南（10 个）
│   │   │   └── faqs/                 #   用药 FAQ（12 条）
│   │   ├── db/migration/             # Flyway 迁移（V1 ~ V25）
│   │   ├── application.properties    # 主配置
│   │   └── application-local.properties.example  # 本地配置模板
│   ├── scripts/rag-dataset/          # 开源数据集采集脚本（可复现）
│   └── pom.xml
├── frontend/                         # 前端应用（React）
│   ├── src/
│   │   ├── components/
│   │   │   ├── guardian/             # 家属端（GuardianApp / Dashboard / ElderDetail / Notification / Profile …）
│   │   │   ├── Login.js / Register.js    # 老人端登录注册
│   │   │   ├── DrugListView.js           # 药箱管理
│   │   │   ├── EmergencyAssistant.js     # AI 紧急助手
│   │   │   ├── DailyLessonCard.jsx       # 今日养生（分段朗读 + 三态按钮）
│   │   │   ├── RagAskCard.jsx            # 用药问问（流式 + 引用 + 播报）
│   │   │   ├── FloatingMicButton.js      # 右下角麦克风
│   │   │   ├── VoiceCommandPanel.jsx     # 语音结果面板（办的 / 问的 / 待确认的）
│   │   │   ├── ElderDueModal.jsx         # 到点提醒弹窗
│   │   │   ├── ElderNotificationPanel.jsx# 老人端通知
│   │   │   ├── WeeklyReport.jsx          # 家属端周报
│   │   │   ├── ProfileEdit.js / ProfileModal.js # 健康档案
│   │   │   └── ...                       # 药箱弹窗族 / OCR 识别 / 联系人等
│   │   ├── utils/lessonSpeech.js         # 分段朗读会话（单一 owner，按钮与语音共用）
│   │   ├── App.js                        # 根组件（角色路由 + 语音编排）
│   │   └── setupProxy.js                 # API 代理
│   └── package.json
├── docs/                             # 文档 + 截图（images/）
├── scripts/                          # MySQL 备份 / 恢复 / RAG 评测
├── tools/intent-eval.mjs             # 意图解析评测脚本
├── docker-compose.yml / .dev.yml / .https.yml
└── README.md
```

## API 概览

### 老人端主要 API

| 模块 | 端点前缀 | 说明 |
|------|----------|------|
| 用户 | `/api/v1/user` | 注册 / 登录 / 健康档案 |
| 药品字典 | `/api/v1/drug` | 药品搜索 / 别名解析 |
| 药箱 | `/api/v1/medicine-box` | 家庭药箱 CRUD |
| 图片识别 | `/api/v1/drug/recognize` | 药盒 OCR |
| 用药日历 | `/api/v1/plan` | 计划 / 服药确认 / 跳过 / 补服 |
| 冲突检测 | `/api/conflict` | `check` / `analyze` / `quick-check` / `quick-check-local` / `check-with-profile` |
| AI 对话 | `/api/ai` | 紧急咨询 / 用药指导 |
| 今日养生 | `/api/v1/daily-lesson` | 生成 / 获取 / 换一篇 |
| 提醒线 | `/api/v1/elder/reminders` | `due` 到点 / `today` 今日 / `{id}/done` 销账 |
| 老人通知 | `/api/v1/elder/notifications` | 未读数 / 已读 / 添加联系人 / 改手机号 |
| 老人看家属 | `/api/v1/elder/guardians` | 我的监护人 |
| 紧急 | `/api/emergency` | 紧急联系人 / SOS / 紧急问答 |
| 周报 | `/api/weekly-report` | `generate` 生成 / `latest` 最新 |

### 家属端 API（GuardianController）

| 端点 | 方法 | 说明 |
|------|------|------|
| `/api/v1/guardian/dashboard` | GET | 仪表盘数据 |
| `/api/v1/guardian/elders` | GET | 关联老人列表 |
| `/api/v1/guardian/elders/{id}` | GET | 老人详情 |
| `/api/v1/guardian/bind` | POST | 绑定老人 |
| `/api/v1/guardian/unbind` | DELETE | 解绑老人 |
| `/api/v1/guardian/elders/{id}/events` | GET | 紧急事件列表 |
| `/api/v1/guardian/events/{id}/resolve` | PUT | 处理紧急事件 |
| `/api/v1/guardian/notifications` | GET | 通知记录 |
| `/api/v1/guardian/elders/{id}/expiring-drugs` | GET | 临期药品 |

### RAG 用药知识库 API

| 端点 | 方法 | 说明 |
|------|------|------|
| `/api/rag/ask` | POST | 用药知识问答（`{"question":"..."}`），返回 answer + sources[] |
| `/api/rag/ask/stream` | POST | SSE 流式问答（meta 来源 → delta 逐字 → done） |
| `/api/rag/ingest` | POST | 全量重灌知识库（换 embedding 后必须调用） |
| `/api/rag/ingest/drug/{id}` | POST | 单药增量入库 |
| `/api/rag/health` | GET | 知识库健康状态（切片数 / embedding provider） |
| `/api/rag/feedback` | POST | 回答质量反馈（`{"question","answer","rating":1|-1,"mode"}`） |

### AI 语音 / 工具调用 API

| 端点 | 方法 | 说明 |
|------|------|------|
| `/api/ai/asr` | POST | 百度语音识别（multipart file，wav/pcm 16k）→ `{text}` |
| `/api/ai/asr/config` | GET | ASR 能力探测（是否已配 Key，无需登录） |
| `/api/ai/voice/command` | POST | 语音指令入口（`{"utterance":"半小时后提醒我吃降压药"}`），返回 `type` 五态：`executed` 已办 / `confirm` 待点头 / `knowledge` 是提问（转 RAG）/ `rejected` 取消 / `degraded` 兜底 |
| `/api/ai/voice/confirm` | POST | 二次确认答复（`{"accepted":true}`），true 照做 / false 算了 |

## 数据库表结构

> 由 Flyway 管理，共 **30 张表**（29 张业务表 + `flyway_schema_history`）。

| 表名 | 说明 | 所属迁移 |
|------|------|----------|
| `sys_user` | 用户表（老人 + 家属，含健康档案） | V1 |
| `drug_base` | 药品基础库 | V1 |
| `user_medicine_box` | 家庭药箱（含显示名 / 时段，支持同名多盒） | V1 + V16/V20 |
| `medication_plan` | 用药日历（日期 + 时段） | V1 + V14 |
| `medication_log` | 服药确认记录（含补服） | V1 + V21 |
| `drug_conflict_rules` | 药品冲突规则 | V1 |
| `drug_category_keywords` | 药品类别关键词 | V1 |
| `drug_aliases` | 药品别名映射 | V1 |
| `ocr_record` | OCR 识别记录 | V1 |
| `drug_recognition_log` | 药品识别日志 | V1 |
| `ai_conversation_log` | AI 对话记录 | V1 + V12 |
| `reminder_log` | 提醒通知记录 | V1 |
| `emergency_contact` | 紧急联系人 | V1 |
| `daily_lesson` | 今日养生（慢病科普） | V1 |
| `guardian_elder_relation` | 家属-老人关联 | V1 |
| `sms_notification_log` | 短信通知日志 | V1 + V8 |
| `emergency_event` | 紧急事件 | V1 |
| `elder_notification` | 老人端通知 | V1 |
| `medication_weekly_report` | AI 用药周报 | V1 |
| `notification_outbox` | 通知发件箱（事务消息） | V3 |
| `async_task_record` | 异步任务记录 | V3 |
| `auth_refresh_session` | 刷新令牌会话 | V3 |
| `knowledge_chunk` | RAG 知识切片（文本 / 向量 / 来源，944 条） | V5 + V6 |
| `rag_feedback` | RAG 回答质量反馈（👍/👎） | V7 + V9 |
| `elder_reminder` | 提醒线（任意时刻提醒，一行 = 一个疗程） | V10 + V11/V15/V18/V19 |
| `elder_reminder_occurrence` | 提醒发生记录（每次到点落一次账） | V22 |
| `flyway_schema_history` | Flyway 迁移记录 | Flyway |

## 注意事项

1. **端口占用**：确保 8080（后端）与 3000（前端）未被占用
2. **数据库连接**：首次启动前配好数据库连接信息
3. **代理配置**：前端用 `setupProxy.js` 代理转发 API，请勿随意改 `http-proxy-middleware` 版本
4. **阿里云 OSS**：`access-key-id` 留空时自动禁用，不影响其他功能
5. **Neo4j**：已排除自动配置，不影响启动
6. **时区**：业务时间一律按**北京时间**算（`BusinessTimeZoneConfig` 启动时设 `Asia/Shanghai`）；
   ⚠️ 造数时**不要用 SQL `NOW()`**（MySQL 会话仍是 UTC）
7. **数据库更新**：升级后首次启动 Flyway 自动跑增量；如需查看已执行记录，查 `flyway_schema_history`
8. ⚠️ **改了代码 ≠ 已部署**：容器要重建镜像才生效
   （`docker compose build backend frontend && docker compose up -d`）

## 开发规范

- 提交前运行 `npm run lint`（前端）与 `mvn checkstyle:check`（后端）
- 遵循项目的代码风格和命名规范，提交信息遵循约定式提交规范
- **别让异常静默**：写操作被 catch 吞掉、SQL 条件恒假这类"不报错但功能失效"的问题，
  改动后必须跑单测（本仓库吃过这个亏）
- **对外文案只有一个真源**：工具的触发话术 / 界面引导 / 给模型的描述都从 `ToolSpec` 生成，
  不要在别处再抄一份

## 如何贡献

非常欢迎任何形式的贡献：提 Bug、建议功能、改进文档、提交代码！

- 📝 想贡献代码？请先阅读 **[贡献指南](./CONTRIBUTING.md)** —— 含开发环境搭建、代码规范与 PR 流程
- 🐛 遇到问题？到 **[Issues](https://github.com/WMK666666/ai-elderly-health-assistant/issues)** 提交，提交前请先搜索是否已有相同问题
- 🔒 发现安全漏洞？**请不要开公开 Issue**，按 **[SECURITY.md](./SECURITY.md)** 私下报告
- 💬 想交流想法？到 **[Gitee 镜像仓库](https://gitee.com/wang-mingkaioio/ai-elderly-health-assistant)** 留言

> 本项目遵循 [Contributor Covenant](./CODE_OF_CONDUCT.md) 行为准则。

## 开源协议

本项目基于 [MIT License](./LICENSE) 开源，你可以自由使用、修改、商用本项目代码，只需保留版权声明。
