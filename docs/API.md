# API 总览

后端是一套 Spring Boot REST API，供**老人端**与**家属端**两个前端共用。
除登录/注册/刷新令牌等少数公开端点外，所有接口都需要在请求头带上 JWT：

```
Authorization: Bearer <jwt>
```

用户身份**一律从 JWT 的 `SecurityContext` 里取**，接口不接受、也不信任前端传来的 `userId`——
这是防越权的底线（详见 `ARCHITECTURE.md` 的「工程决策」）。

## 统一响应包络

所有接口（含错误）都返回同一个信封：

```json
{
  "code": 200,
  "message": "success",
  "data": {},
  "timestamp": 0
}
```

- `code == 200` 表示成功，其余为业务错误码。
- 服务端异常由全局异常处理器兜底，返回 `code 500` 与通用文案，**不外泄原始异常信息**，细节只写进服务端日志。
- 序列化开了 `default-property-inclusion=non_null`：**空集合仍会输出 `[]`，只有 `null` 才省掉整个键**——前端判空时别把「键不存在」当成「空」。

> 名称提醒：`AI紧急助手` 是**功能页**（紧急求助）的名字；项目正式名是「安芯守护」。

---

## 一、用户与认证 `/api/v1/user`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/register` | 注册（老人 / 家属角色） |
| POST | `/login` | 登录并签发 JWT |
| POST | `/refresh` | 用刷新令牌换新的访问令牌 |
| POST | `/logout` | 注销（吊销当前令牌） |
| GET | `/profile` | 读个人档案（含慢性病史、过敏史——**AI 回答会用到它**） |
| PUT | `/profile` | 更新个人档案 |
| PUT | `/password` | 修改密码 |

## 二、药品字典 `/api/v1`

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `/drug/list` | 药品列表（分页/筛选） |
| GET | `/drug/detail` | 药品详情（说明书字段） |
| GET | `/drug/search` | 按名称等条件搜索药品 |
| GET | `/drug/ai-search` | 自然语言搜药（模型辅助理解口语药名） |

## 三、药盒识别（OCR）`/api/v1/drug/recognize`

拍照识别药盒 → 解析出药名/用法 → 入药箱。批量任务走 Redis Streams 异步。

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/upload` | 单张图片上传识别，返回任务号 |
| POST | `/batch-upload` | 多张图片批量上传识别 |
| GET | `/result/{taskId}` | 查单个识别任务结果 |
| GET | `/batch-result/{batchId}` | 查批量任务结果 |
| GET | `/history` | 识别历史 |

## 四、药箱 `/api/v1/box`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/box` | 添加药品到药箱 |
| GET | `/box/list` | 药箱列表（`status=active`（默认）/`stopped`/`all`） |
| GET | `/box/search` | 在药箱里搜索（药名/用量/备注模糊匹配） |
| PUT | `/box/{id}` | 修改药箱条目 |
| PATCH | `/box/{id}` | 部分更新药箱条目 |
| DELETE | `/box/{id}` | 从药箱移除条目 |
| GET | `/box/expired/today` | 今日已过期、仍在药箱里的药（**留在药箱看得见**，不偷偷藏起来） |
| GET | `/box/shortage-warnings` | 缺药预警（按剩余天数升序，<7 天） |
| GET | `/box/alerts/acknowledged` | 今天已回应过的过期/缺药提醒键（打开页面先查，避免重复弹） |
| POST | `/box/alerts/acknowledge` | 记下老人已回应今天的过期/缺药提醒（含「*」表示整组） |

## 五、服药计划（日历线）`/api/v1/plan`

「哪一天、哪几顿吃什么」，按 `plan_date` 组织，0 点照抄昨天往下滚。

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `/today` | 今日用药计划 |
| GET | `/weekly` | 一周用药记录 |
| GET | `/reminders` | 待提醒记录（前端轮询用） |
| GET | `/generate-today` | 按家庭药箱自动生成今日计划 |
| POST | `/add-from-box` | 把药箱药品加进计划（可带 `startDate`/`endDate`/`frequency`/`dosage`） |
| PUT | `/{planId}/confirm` | 确认服药（扣库存） |
| PUT | `/{planId}/action` | 统一用药操作（幂等）：`confirm`/`skip`/`undo` |
| DELETE | `/clear-all` | 清空全部计划（**仅开发环境**） |
| POST | `/test/generate-next-day` | 手动触发"生成下一天计划"（**仅开发环境**） |
| POST | `/test/progressive-reminder` | 手动触发渐进提醒（**仅开发环境**） |

> `PUT /{planId}/skip`（跳过服药）已于 2026-09-25 **整体删除**：漏服由系统按时间判定（T+15 扫描 + 通知家属），
> 不该由老人一句话把判定权拿走，而老人主动说「我忘了吃」恰恰最该让家属知道。

## 六、用药提醒（提醒线）`/api/v1/elder/reminders`

与日历线**分开真源**：提醒线是**绝对时刻**（分钟级扫描），一行 = 一个疗程，到点落一条 `occurrence` 账。

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `/due` | 此刻到点、待处理的提醒（扫描/轮询） |
| GET | `/today` | 今天全部提醒（含已处理，供页面展示） |
| POST | `/{id}/done` | 销掉某条提醒（"我知道了 / 我吃了"） |

## 七、老人端通知 `/api/v1/elder/notifications`

给老人看的通知（剂量调整、家属留言、用药提示等）。

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `` | 通知列表 |
| GET | `/unread-count` | 未读数 |
| PUT | `/{id}/read` | 标记单条已读 |
| PUT | `/read-all` | 全部标记已读 |
| DELETE | `/read` | 清理已读通知 |
| POST | `/{id}/add-contact` | 为该通知补加联系人 |
| POST | `/{id}/update-phone` | 更新通知关联电话 |

## 八、老人—家属绑定 `/api/v1/elder/guardians`

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `` | 当前老人已绑定的家属列表 |

## 九、家属端 `/api/v1/guardian`

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `/dashboard` | 家属总览（关联老人的摘要） |
| GET | `/elders` | 关联的老人列表 |
| GET | `/elders/{elderId}` | 某位老人的详情 |
| POST | `/bind` | 绑定老人 |
| DELETE | `/unbind` | 解绑 |
| GET | `/elders/{elderId}/events` | 该老人的紧急事件列表 |
| PUT | `/events/{eventId}/resolve` | 处理（结案）紧急事件 |
| GET | `/elders/{elderId}/expiring-drugs` | 该老人快过期的药 |
| GET | `/elders/{elderId}/medication-plan` | 该老人的用药计划 |
| POST | `/elders/{elderId}/plans/{planId}/late-taken` | **家属确认补服**（漏服后家属代为销账） |
| GET | `/notifications` | 家属通知列表 |
| GET | `/notifications/unread-count` | 未读数 |
| PUT | `/notifications/read-all` | 全部已读 |
| PUT | `/notifications/{id}/read` | 单条已读 |
| DELETE | `/notifications/read` | 清理已读 |
| POST | `/test/trigger-missed-check` | 手动触发漏服检查（**仅开发环境**） |

## 十、药物冲突检测 `/api/conflict`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/check` | 冲突检查（给定药名列表） |
| POST | `/analyze` | 冲突分析（模型辅助，返回分级结论） |
| GET | `/quick-check` | 快速检查（查询参数） |
| POST | `/quick-check-local` | **纯本地规则**快速检查（不吃模型，供语音/加药卡口用） |
| POST | `/check-with-profile` | 带上**个人档案**（慢病/过敏史）做冲突检查 |

> 四条路径（含语音加药、药箱加药、冲突页、AI 问答）都收口到同一套规则，
> 保证「阿莫西林 + 青霉素过敏」在**任何入口**都给同一个 SEVERE 结论。

## 十一、RAG 用药知识库 `/api/rag`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/ask` | 用药知识问答 → `{answer, mode, sources[], userDrugs[]}` |
| POST | `/ask/stream` | 同上，SSE 流式返回 |
| POST | `/ingest` | 全量重灌知识库（幂等；**换 embedding provider 后必须调用**） |
| POST | `/ingest/drug/{drugId}` | 单味药增量入库 |
| POST | `/feedback` | 回答反馈 `{question, answer, rating(1/-1), mode}` → 落 `rag_feedback` |
| GET | `/health` | 知识库状态（切片数 / 检索模式 / embedding provider） |

## 十二、AI 通用（语音识别 / 合成 / 引导）`/api/ai`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/asr` | 语音转文字（后端 ASR） |
| GET | `/asr/config` | 取 ASR 配置（前端据此决定走 Web Speech 还是后端） |
| POST | `/elderly-guide` | 面向老人的功能引导（这一步该按哪里） |
| POST | `/follow-up-question` | 生成追问（多轮补槽位用） |
| GET | `/tts` | 文字转语音（后端 TTS，浏览器无中文语音包时的降级） |
| GET | `/classify-drug` | 药品可食用性/类别判定 |
| GET | `/tts/test` | TTS 自检（**仅开发环境**） |

## 十三、AI 语音指令 `/api/ai/voice`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/command` | 一句话指令：规则层 → 模型链 → 工具调用；**写操作返回待确认件** |
| POST | `/confirm` | 确认/取消上一条待确认的写操作 |

## 十四、紧急助手 `/api/emergency`

急救链**不开降级**（`SAFETY_CRITICAL_CHAIN = [deepseek]`）——宁可答不了，也不让不靠谱的答案出口。

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/ask` | 急救问题问答 |
| POST | `/trigger` | 一键触发紧急求助（通知家属） |
| GET | `/history` | 求助历史 |
| DELETE | `/history` | 清空求助历史 |
| GET | `/categories` | 急救分类（胸痛/跌倒/中风…） |
| GET | `/health` | 紧急助手健康检查 |
| GET | `/emergency-contact` | 取紧急联系人 |
| PUT | `/emergency-contact` | 设置紧急联系人 |
| GET | `/v1/contacts` | 取联系人列表 |
| POST | `/v1/contacts` | 新增联系人 |
| DELETE | `/v1/contacts/{id}` | 删除联系人 |

## 十五、今日养生 `/api/v1/daily-lesson`

老人端卡片叫**「今日养生」**（原名「今日一课」，AI 仍认旧名当同义词）。

| Method | Endpoint | 用途 |
|---|---|---|
| GET | `/today` | 取今日养生短文 |
| POST | `/regenerate` | 重新生成今日短文 |
| GET | `/history` | 历史短文 |

## 十六、家属周报 `/api/weekly-report`

| Method | Endpoint | 用途 |
|---|---|---|
| POST | `/generate` | 生成家属周报（服药依从性等） |
| GET | `/latest` | 取最新一期周报 |

---

## 开发/调试端点

以下端点**默认关闭**，仅当 `app.development-endpoints-enabled=true`（开发环境）时可用，
生产环境返回 404。它们不构成对外 API 的一部分：

- `POST /api/v1/plan/test/generate-next-day`
- `POST /api/v1/plan/test/progressive-reminder`
- `POST /api/v1/guardian/test/trigger-missed-check`
- `GET /api/ai/tts/test`
- `DELETE /api/v1/plan/clear-all`
