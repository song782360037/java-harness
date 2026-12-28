# 运行闭环

本版面向本机单用户，使用 OpenAI Chat Completions 兼容接口，支持同会话多轮上下文、工作区工具循环及文件修改审核，无模拟运行模式。一个 Session 保存多次 Run；一个 Run 可包含多次模型请求，每个 Session 同时只允许一个活动 Run。不同 Session 可以独立执行。

## 调用链

```text
Web 提交输入（持有 requestId）
→ SessionController.submit → DefaultAgentEngine.submit
→ JdbcSessionStore.retry（先识别原请求；复用 ID 改模型/强度返回冲突）
→ SettingsService.snapshot（按本次选择捕获模型、思考强度、连接/执行超时、token 窗口、输出预留及工具上限）
→ JdbcSessionStore.submit（事务：复制会话工作区到 Run + 保存选择 + 活动占位 + QUEUED 事件）
→ 虚拟线程：RUNNING → 根据捕获配置创建模型客户端和工作区工具
→ contextHistory → ConversationContext.build（完整轮次过滤、裁剪）
→ 每个模型步骤：
    检查取消与 token 容量
    → saveModelRequest（事务：不可覆盖的步骤快照 + context_summary + CONTEXT 事件）
    → OpenAiChatCompletionProvider.complete（标准 HTTP/SSE）
    → 文本回调：事务追加 TEXT 事件并更新输出
    → 无工具调用：保存完整本轮对话并完成
    → 有工具调用：保存整批 PENDING + TOOL 事件
      → 依序 RUNNING → LocalWorkspaceTools.execute → COMPLETED / FAILED
      → 追加与 tool_call_id 配对的 tool 消息，进入下一步
→ 最终事务：终态 + STATE 事件 + 释放会话占位

EventController → 按 seq 读取数据库事件 → SSE
→ Web 读取一致快照，刷新工具卡片及已展开的步骤输入
```

模型 `complete` 必须返回完整本步文本与调用列表，并把文本通过回调分段输出；兼容旧文本适配器的默认实现包装 `stream`。只有接收到完整结束标记，HTTP 适配器才返回调用，分片、无效或提前断开的调用不会交给工具执行器。工具定义由服务端提供，模型不能新增可执行能力。

## 状态与停止

V45 起，普通会话重复提交还要匹配按首次出现顺序去重的引用和附件 ID；绑定附件与创建 Run 在同一事务完成。旧记录缺少输入标识，只返回原结果，不重新绑定。无工具调用且正文为空时仅补救一次，再次为空则失败。正文首段即时发送，后续按大小或时间合并，停止前刷新已接收内容。工具只能使用当步声明，连续无新增信息才收尾。

```text
QUEUED → RUNNING → COMPLETED / FAILED
QUEUED 或 RUNNING → CANCELLING → CANCELLED / TIMED_OUT
任意活动状态在进程异常退出后的启动恢复中 → INTERRUPTED
工具：PENDING → RUNNING → COMPLETED / FAILED
超出本步执行预算的工具：PENDING → SKIPPED（结果回传模型，可后续重新请求）
未完成工具随任务终止 → CANCELLED；异常重启 → INTERRUPTED
```

执行器提交失败也可使 QUEUED → FAILED。终态不可复活。用户取消与总超时由同一个协调入口仲裁，先到者确定停止原因：先提交 CANCELLING，再发送中断；工作线程退出后才写最终状态。迟到文本和工具结果丢弃，后续工具及模型请求不再启动。取消生效前已进入的本地读取可能仍在收尾。

关闭浏览器或 SSE 连接不会停止 Run。正常关闭服务会请求取消，先关闭 SSE 再关闭 Web 服务；异常退出后仅标记 INTERRUPTED、释放占位，不重新请求模型或重跑工具。文件工具在读取与遍历之间检查取消及截止时间，不能把中断等同于强制停止所有操作系统 I/O。

## API

所有请求和响应为 JSON，SSE 除外。POST 必须携带 `Content-Type: application/json`。API 拒绝非本地 Host 与不允许的浏览器 Origin，允许本地后端端口及 Vite 5173，尚无登录体系。

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| GET | `/api/model` | `{ provider, model, configured }`，不返回 Key / URL，不代表连接验证成功 |
| GET | `/api/settings` | 兼容旧接口：仅 default 模型配置及 revision、apiKeyConfigured；不返回 Key 明文或密文 |
| POST | `/api/settings` | 兼容旧接口：编辑 default 配置，保留其名称/默认思考强度；版本冲突 409 |
| GET | `/api/model-providers` | 提供商列表，含 id/revision/displayName/baseUrl/apiKeyConfigured/apiKeyRequired/connectTimeoutSeconds；不返回 Key |
| POST | `/api/model-providers` | 新增提供商，revision=0；201 返回提供商 |
| POST | `/api/model-providers/{id}` | 更新共享连接及 Key，影响关联模型的新任务；旧版本 409 |
| POST | `/api/model-providers/{id}/delete` | `{ "revision": 1 }`；有模型引用时 409，空提供商可以删除 |
| GET | `/api/model-profiles` | 全部模型配置，包含 id/displayName/reasoningEffort/revision 和无 Key 的配置字段 |
| POST | `/api/model-profiles` | 新增模型配置，revision=0；201 返回配置 |
| POST | `/api/model-profiles/{id}` | 编辑该配置，revision 必须匹配；200 返回配置，冲突 409 |
| POST | `/api/model-profiles/{id}/delete` | `{ "revision": 1 }`；保留历史和活动任务，default 不可删除 |
| GET | `/api/workspace?sessionId={id}` | 会话的 `{ configured, root, tools }`；不传 sessionId 返回未配置 |
| GET | `/api/workspaces/directories?path=...` | 返回 path、parent、directories、truncated；空 path 返回磁盘/根目录 |
| GET | `/api/runs/{id}/model-request` | 保留兼容：200 返回第一步快照；尚无快照 204；Run 不存在 404 |
| GET | `/api/runs/{id}/model-requests` | 按 step 排序的全部 ModelRequest；尚无快照 `[]`；Run 不存在 404 |
| GET | `/api/runs/{id}/tools` | 按步骤和调用顺序返回 ToolExecution；尚无工具 `[]`；Run 不存在 404 |
| GET | `/api/runs/{id}/file-changes` | 文件修改提案，包含原内容、新内容、路径及状态；未知 Run 404 |
| POST | `/api/file-changes/{id}/apply` | JSON 空对象；正常完成且原工作区空闲时应用；200 返回 APPLIED/CONFLICT/UNCERTAIN，前端必须检查状态；不可操作的记录或会话返回 409 |
| POST | `/api/file-changes/{id}/reject` | JSON 空对象；PENDING → REJECTED，重复拒绝幂等；已处理为其他状态时 409 |
| POST | `/api/sessions` | `{ "title": "新会话", "workspace": "绝对路径或空字符串" }`，201 返回 Session；省略 workspace 为仅聊天 |
| POST | `/api/sessions/{id}/workspace` | `{ "workspace": "绝对路径或空字符串" }`，返回更新后 Session；会话有活动任务时 409 |
| GET | `/api/sessions` | 会话列表，创建时间倒序 |
| GET | `/api/sessions/{id}` | `{ session, runs, lastSeq }` 一致快照 |
| POST | `/api/sessions/{id}/runs` | 新请求 202；同内容幂等重试 200；会话忙碌 409 |
| POST | `/api/runs/{id}/cancel` | JSON 空对象；200 返回 CANCELLING 或既有终态 |
| GET | `/api/sessions/{id}/events?after=0` | SSE；Last-Event-ID 优先；事件名 `run-event`，另有每 5 秒一次的存活事件 `ping`（无 id，客户端应忽略其数据） |

提交为 `{ "requestId": "标准小写 UUID", "prompt": "分析项目入口", "modelProfileId": "default", "reasoningEffort": "high" }`。modelProfileId 省略/null 使用 default 配置，reasoningEffort 省略/null 使用该配置默认强度，空字符串明确省略上游参数。唯一键是 `(session_id, request_id)`；同 ID 同内容返回原 Run，含终态，即使配置已删除也不重复运行。复用 ID 修改 prompt/scenario/模型选择/强度返回 409。prompt 为 1–4000 字符。scenario 仅用于旧记录兼容，新请求省略或使用 NORMAL；FAIL / SLOW 不能创建真实任务。

可选的 `approvalMode`（MANUAL / SMART / FULL_ACCESS）与新 Run 在同一事务中写入 Run 和会话，Run 内不可变，子 Run 复制父 Run；省略时使用会话上次的选择，非法值 400。提交被拒绝（忙碌、校验失败）不改变会话的选择，复用 requestId 返回原 Run 时也不重新捕获。

Session 保存 id、title、createdAt、workspace、modelProfileId、reasoningEffort、approvalMode，后三项为最近一次成功提交的选择。页面可选择本机现有可读目录，服务端规范化为绝对路径，模型工具仅访问该根目录。Run 保存 provider、model、context、workspace、modelProfileId、reasoningEffort，绑定提交时选择的配置和会话目录。新 provider 为 openai-compatible，不能据此判定实际厂商；旧来源标识保留。ModelRequest 包含 runId、model、scenario、messages、context、step、workspace、tools、instructions、finalAnswerOnly、reasoningEffort。instructions 以首条 system 消息发送，但不写入历史问答；finalAnswerOnly=true 时发送标准 tool_choice=none。页面展示系统指引、思考强度及“收尾回答”标记，消息条数包含系统消息。旧 JSON 的新字段默认为空字符串/false。ToolExecution 包含 runId、step、callId、name、arguments、status、output。快照不含鉴权配置；HTTP 适配器将 toolCalls/toolCallId 映射为标准 tool_calls/tool_call_id。

配置保存请求包含 revision、baseUrl、modelName、apiKey、clearApiKey、apiKeyRequired、connectTimeoutSeconds、runTimeoutSeconds、contextWindowTokens、maxOutputTokens、toolTimeoutSeconds、maxToolsPerRequest。apiKey 省略/空白表示保留，非空替换；clearApiKey=true 清除，不能同时提交新 Key。响应包含除 apiKey/clearApiKey 外的配置字段，并增加 apiKeyConfigured 和 model（ModelInfo）。保存不调用上游、不证明连通性；缺少模型名或必需 Key 时仍可保存，但不能提交新任务。字段范围及兼容地址示例见 README 的页面配置说明。

model-providers 新增/编辑请求为 revision、displayName、baseUrl、apiKey、clearApiKey、apiKeyRequired、connectTimeoutSeconds，Key 保留/清除规则同上。新增 provider 时省略 Key 不继承其他提供商的 Key。

model-profiles 新增/编辑请求为 revision、providerId、displayName、modelName、reasoningEffort、runTimeoutSeconds、contextWindowTokens、maxOutputTokens、toolTimeoutSeconds、maxToolsPerRequest；响应增加 id、providerName 和 model（ModelInfo），不含 baseUrl/Key/连接超时。新增同提供商的模型只需引用 providerId，使用该提供商共享连接。界面提供服务默认、none/minimal/low/medium/high/xhigh；服务默认不发送 reasoning_effort，其余透传，不保证任意兼容服务均支持。

错误返回 `{ code, message }`：无效输入 400，不存在 404，忙碌/状态冲突 409，正在停止/连接容量不足 503。前端持久化待确认 requestId，网络结果不明时以同 ID 重试，避免重复提交。

## 持久化与事件

H2 单进程存储采用同步锁与事务；投影、序号和事件一起提交，WRITE_DELAY=0。旧迁移不改写，V4 增加：

- `harness_run.workspace`：任务绑定目录，旧记录为空。
- `harness_model_step`：后续步骤快照，主键 `(run_id, step)`；第一步继续使用 V3 `harness_model_request`。
- `harness_tool`：工具参数、状态、结果和顺序，主键 `(run_id, call_id)`。
- `harness_conversation`：成功任务的完整本轮 user/assistant/tool 对话，与 COMPLETED 一起提交；不重复保存此前历史。

旧 V3 JSON 缺省 step=1、workspace 为空、tools/toolCalls 为空。无快照的旧记录不补造快照；无完整对话记录的旧任务，使用原 prompt/output 恢复普通问答历史。

V5 增加 harness_settings（单行、revision 和含加密 Key 的配置 JSON）及 harness_session.workspace；按最近任务回填会话目录，无任务为空。harness_event.run_id 允许 NULL，WORKSPACE 事件不关联任务。环境变量仅初始化空配置表，后续重启读取持久化配置；安装密钥和 H2 文件需配套恢复。

V6 将单行配置及原密文迁移到 harness_model_profile，id 为 default，随后移除 harness_settings。Session 保存最近选择，Run 保存实际选择和原始 requested_selection，以支持配置变化后的精确幂等重试；旧任务选择缺省为 default / 服务默认，旧原始选择为 null。模型配置与历史记录不设级联外键，删除配置不会影响活动任务或历史。

V7 增加 harness_model_provider，模型通过 provider_id 引用共享连接。启动时事务性拆分旧 JSON，相同地址/Key/鉴权要求/连接超时合并为一个提供商，模型 JSON 仅保留模型参数。Key 保留原密文，安装密钥继续使用。提供商更新同时递增关联模型版本；活动任务使用已捕获的不可变配置，不受影响。

SSE 事件名 `run-event`，id 为会话内单调 seq。STATE 携带状态与原因，TEXT 携带已提交文本，CONTEXT 的 text 是上下文计数 JSON；TOOL 通知工具投影变化，前端读取工具 API；WORKSPACE 通知会话目录变更，runId 为 null。终态 STATE 也触发工具刷新，以显示取消/中断。客户端只用大于已应用 seq 的通知刷新，不重复拼接输出；支持数据库补发，断线不会改变任务状态。

## 上下文与协议边界

复杂任务可用 `update_todos` 的可选 `acceptance` 字段描述每一步的验收条件。引擎根据宿主记录的计划、提案和命令状态检查直接的完成声明；存在矛盾时暂不发布，允许一次纠正，仍冲突则失败。该检查不是语义评判，命令退出为零不能证明测试范围充分。

同一轮中，宿主按实际工作目录和去除首尾空白的完整命令区分识别到的测试。不同模块、不同参数的通过记录不能抵消原来的失败。写入文件后，修改前的通过记录需重新验证。等效命令如果写法不同也按不同目标统计。若模型在验证失败或计划要求的测试尚未通过时提前结束，引擎在预算内最多追加一次继续修复的提示。待审核提案和命令被拒绝、被停止或超时的情况不会触发此提示。未解决的测试项会在任务详情中提示，命令仍按原审批规则执行。

MCP 工具超过 8 项或接近请求数量上限时，改用 `search_tools` 按关键词检索当前角色有权使用的工具。下一步最多加载 8 项，受 token 和 128 个请求工具的双重限制；新检索替换旧结果，不改变原有审批规则。同批提前调用未声明工具会被拒绝。

单次任务接近窗口上限时，先移除旧问答，再缩减早期工具输出，优先保留最新整组调用及截图。必要时将较早的变更、待办和命令结果作为不可信摘要附在问题前；最新调用本身放不下时只做无工具收尾。原始工具记录不变。后续提问若放不下最近一轮的工具过程，优先保留该轮完整问题和最终回答。历史摘要的用量与生成耗时单独计入账本，不占用普通步骤号。连续四批全部失败或二、三步周期完整重复三次时停止调用并解释阻塞。

历史选取同会话、早于当前提交、COMPLETED、非 simulated、output 非空白且 workspace 为空或匹配当前目录的记录。切换模型/服务不切断合格历史；切换工作区会排除绑定其他目录的记录。按提交事件 seq 排序，按完整问答轮次保留最近后缀，工具调用与结果成对保留。

上下文按 token 估算。每个模型配置上下文窗口（1024–2000000 tokens）和输出预留（64–131072 tokens，且小于窗口）；默认 262144（256k）和 4096。输入预算扣除输出预留、系统指引、工具定义、消息与工具调用开销，并额外保留约 10% 安全余量。计数由 adapters 的本地 tokenizer 完成，未知模型族使用 o200k 近似；它不是上游精确 usage。每次请求前校验容量，超限则失败，禁止下一次模型请求，不截掉未配对结果。context 的 includedTurns/droppedTurns/excludedTurns 是历史轮数，tokens/maxTokens 是本步估算输入和窗口；characters/maxCharacters 保留用于读取旧快照。

每次请求调用前保存快照，失败时不请求模型；快照存在不证明上游成功接收。内部仍按请求序号持久化并按原表逐条恢复，但产品不暴露步骤，也不设请求轮数上限。默认系统指引说明可根据证据继续调查，建议 Java 入口直接 search_files、目录树使用 depth=8。

一次响应可以包含多个工具调用，引擎对相邻、不同参数且由宿主标为 PARALLEL_READ 的本地读取最多四路并行，遇到其他操作前先汇合，按索引回填。写入、命令、插件仍串行执行（委派见“子智能体”）；每个模型配置单次工具上限（默认 32，最大 256），超出的调用保存为 SKIPPED，不访问文件系统，但仍追加对应 tool_call_id 的结果。为限制流式解析内存，单次响应最多累积 256 个不同调用，超过时失败且不执行该批。工具输入错误作为 FAILED 结果回传；读取行区间超过 200 行会自动限制为前 200 行并提示继续位置。仅在尚未输出回答正文前，对瞬态上游错误（连接/读流异常、HTTP 408/429/5xx、流内瞬态 error、无输出的提前断流）做有限指数退避自动重试（默认最多重试 3 次，取消时立即中断），不自动重启续跑。

剩余时间不足以预留约 20%（最多 30 秒）的收尾时间时，引擎停止执行新工具，剩余调用保存为 SKIPPED 并配对结果，随后发起一次不带工具的收尾请求；收尾请求仍计入总超时。取消、总超时、上下文和输出限制始终生效；不设轮数上限不代表无限时间或无限上下文。命令审批等待仍计入任务总超时。

HTTP 请求基础地址追加 `/chat/completions`，保留网关前缀。无工作区仅发送 model、stream=true、messages；有工作区额外发送标准函数 tools。支持流式 tool_calls 的 index/id/function.name/function.arguments 分片累积，按 index 排序；索引必须为非负 int，可不连续，其数值不代表调用数量。单次响应最多累积 256 个不同索引（跨所有分片），超过时失败且不执行该批，避免无限累积。每个 ID 最多 128 字符、名称 64、单次参数 1048576 字符（单步所有调用参数总计上限 2097152 字符），兼容后续分片重复携带相同 id/name 的网关，拒绝重复 ID、非法索引和类型，并分别提示字段、index、type 或数量上限，避免混淆。工具参数必须是 JSON 对象且只含定义字段。正常文本需要 finish_reason=stop + [DONE]；工具响应需要非空调用、finish_reason=tool_calls + [DONE]。

支持角色、空内容及 usage-only 分段。EOF、缺失结束标记、非法 JSON、超长事件、HTTP 错误、非 SSE、长度截断、过滤和 refusal 都会失败并保留已提交文本。单事件最大 1048576 字符，回答按不拆分代理对的 4096 字符分段入库，总输出最多 100000 字符。不保存 reasoning_content，不附加厂商扩展或固定生成 token 上限；仅在用户选择具体强度时发送标准 reasoning_effort。

默认总超时 600 秒覆盖整个循环（已保存的模型配置保持原值），HTTP 连接超时 10 秒，单工具默认 5 秒。终止本机请求不能保证撤销上游计费。读取工具在操作之间检查截止时间；文件提案在进入持久化前检查取消、并在存储锁内再次校验 RUNNING，不保证强行中断磁盘或数据库 I/O。工具目录、排除规则、预算及配置方法见 README“启用工作区”。本版支持文件修改审核与命令审批，没有通用审批扩展、多用户隔离、操作系统沙箱或跨进程协调，不应用于不可信进程可恶意改写的文件系统。

文件提案独立于 Run 终态保存。手动审批的 Run 与受保护路径：ReviewWorkspaceTools 的 propose_file_change 只创建 PENDING 记录并回传提案 ID；Run 继续回答，不等待用户审批，也不因应用动作自动续跑。智能审批与完全访问的 Run 先写 APPLYING 再落盘，结果为 APPLIED / CONFLICT / UNCERTAIN，工具结果明确告知是否已写入；APPLIED（含人工应用的）可在会话空闲时撤销，文件内容需仍等于修改后内容，新建文件撤销即删除，REVERTING 在重启后记为 UNCERTAIN。审核 API 通过 FileChangeService 校验 Run 正常完成、会话空闲及工作区一致。每次提案/处理变化提交 FILE_CHANGE 事件；恢复连接及刷新页面可重新读取完整记录。文件被改动时 CONFLICT 是持久化审核结果，不是成功写入；UNCERTAIN 需要检查文件并重新生成提案。模型下次使用工具重新读取磁盘，不将历史待审核提案视为已应用。

## 子智能体

配置工作区的顶层 Run 额外获得引擎内置的 `delegate_task`（参数 agent、description ≤ 60、prompt 非空），工具总数已达 128 或工作区工具已占用该名称时不提供。每次调用在同一会话中创建一个子 Run（V17：`harness_run.parent_run_id / parent_call_id / agent_name`），默认复用父任务的模型连接与配置，也可按角色单独路由，步骤、工具、思考与用量照常记录在子 Run 名下。子 Run 不占用会话活动任务、不进入后续对话历史，会话快照的 `runs` 只含顶层 Run，子 Run 列在 `subagents`；`GET /api/runs/{id}/subagents` 按创建顺序返回某个 Run 的子 Run，`POST /api/runs/{子 Run id}/cancel` 可单独停止。

| 角色 | 可用工具 |
| --- | --- |
| explore | 本地只读、web_search、web_fetch、load_skill、read_plugin_resource，以及引擎的 read_tool_output |
| general | 可用文件提案与插件工具；不提供 propose_command、ask_user_question、update_todos |
| desktop / browser | 相应的 desktop_* / browser_* 工具可用时开放对应角色，可读取技能、插件资源与工具输出 |

子 Run 不自动继承父对话。仅沿用父模型的单次委派会附带父级扩展指令，独立路由和持续协作均不附带；子 Run 内没有 `delegate_task`，深度固定为 1；所有子智能体都没有 `propose_command`。general 可使用的插件工具沿用插件绑定的审批规则（与根 Run 相同，已预先授权的工具同样无需逐次审批），审批请求显示在根 Run 下。子 Run 的工具以根 Run 的身份执行，调用 ID 改写为 `子RunID:原调用ID`（过长时取哈希），因此文件提案与插件审批挂在根 Run 下，文件提案仍在根 Run 完成且会话空闲后统一审核。子 Run 用到父 Run 收尾预留内时，父 Run 下一次请求直接生成收尾回答。

同一次模型响应中的委派从各自位置启动、与同批其他工具并发执行，单批最多 4 个，超出的标记 SKIPPED；结果按调用顺序回填。子 Run 的截止时间是父 Run 收尾预留开始之前，剩余不足 15 秒时不启动并返回失败结果。父 Run 取消、超时或服务停止会先停止全部子 Run 并等待其结算，再结算父 Run；单独停止或子 Run 失败时，父 Run 收到失败的工具结果并继续。完成的子 Run 把最后一条回答（最多 60000 字符，超过 12000 字符时同样以预览 + read_tool_output 回传）交给父 Run，未完成的附带状态、原因和部分输出。异常重启后子 Run 与父 Run 一样标记 INTERRUPTED。

### 持续协作与模型选择

支持委派的顶层任务在上下文窗口至少 8192 tokens、超时至少 20 秒、工具名无冲突且有余量时额外开放以下四个工具。它们只在当前父 Run 内有效，不跨任务恢复。

1. `spawn_agent` 返回 `agent_id`，最多保留 4 个智能体。`explore` 只读本地工作区；`general` 还可对 `write_scope` 指定的单个文件发起 `propose_file_change`，如 `src/App.java` 或多根工作区的 `@1/src/App.java`。修改参数使用字符串，省略 `replace_all`。同一文件不能重复分配，多根工作区同时只保留一个写入角色。
2. `wait_agent` 用 `agent_id` 领取结果。写入任务未领取时，父任务仅可执行本地只读和协作控制操作。强制收尾前引擎停止未结束的子任务并收集结果，再请求最终回答。
3. `send_input` 在成功领取后追加 `prompt`。追问沿用角色、模型配置和写入范围，带入原始目标及最近结果的有限摘录，每轮都有独立子 Run 记录。
4. `close_agent` 释放名额，不撤销已产生的操作。父任务结束时自动清理剩余智能体。

启动配置 `harness.subagents.explore`、`harness.subagents.general`、`harness.subagents.desktop`、`harness.subagents.browser` 分别接受 `profileId[:effort]`，例如 `default:low`。留空继承父配置。只有部署者能配置路由，模型不能通过工具参数任意选择服务。委派内容和工具结果会发给所选模型，应仅配置可信服务。

## 执行中补充要求与排队

V48 起，工作台主动发起的普通任务会记录 `interactive`。运行时使用发送快捷键补充本轮，或选择“排到下一轮”。两者均接受 1 到 4000 个字符的纯文字。文件引用和附件留在草稿中。自动化、外部智能体、只读恢复、旧版本任务等不具备该来源标记，不能通过这组入口追加执行权限。

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| GET | `/api/sessions/{id}/follow-ups` | 返回已投递的补充、待发送及暂停的消息 |
| POST | `/api/sessions/{id}/follow-ups` | 提交 `requestId`、`runId`、`prompt`、`mode`，模式为 `STEER` 或 `QUEUE` |
| POST | `/api/sessions/{id}/follow-ups/{requestId}` | 提交 `revision` 和操作 `action`，支持 EDIT、DELETE、UP、DOWN 及暂停后的 SEND，编辑时附新正文 `prompt` |

补充要求会写入下一次模型请求和会话历史。已投递表示请求已记录，不能撤回已启动的工具。未赶上本轮的补充会暂停，用户可选择作为下一轮发送。队列由服务端按顺序执行，关闭网页后仍然有效。停止、失败、服务重启、存在未应用的提案或无法确认原工作区、模型及权限时，队列暂停。每次发送与队列状态变更在同一事务中提交。

SSE 连续的正文片段可直接显示。事件缺失、连接恢复或状态变更时重新读取快照，实时更新优先于兜底轮询。`FOLLOW_UP` 事件通知客户端重新同步消息列表。

## 修改审阅与续验

V49 起，`GET /api/file-changes/{id}/blocks` 返回可单独选择的修改块。向相同地址 POST `action`、`selected` 和当前 `blockStates` 可以应用选中的修改或撤销已应用块。服务端从原提案计算内容并校验磁盘版本。新建、删除及超出拆分上限的文件仍整份处理。行内批注汇总到草稿，确认后再发送。

“应用并继续验证”会先应用修改。整轮完整写入后，`POST /api/sessions/{id}/runs/{runId}/verify` 重新检查文件内容，沿用原任务模型和权限，以原任务为单位去重。拒绝、部分应用、文件冲突时不会自动续验。单独选择“应用”仍只写入文件。

## 中断任务的只读恢复

对同一普通会话中已失败、取消、超时或中断的 `NORMAL` 主任务，显式调用 `POST /api/sessions/{id}/runs/{runId}/resume`，请求体为 `{"requestId":"新生成的 UUID"}`。新建返回 202；同一请求重试返回 200 和原恢复任务。恢复任务本身不能再次恢复，应从原任务重新发起。

V47 保存模型服务地址指纹和恢复来源。首次恢复需匹配原工作区、模型和服务，无法确认服务身份的历史任务不支持恢复。引擎从原始目标、最近计划、工具与子任务记录提取有限证据，重新核对现场；不重放操作、不加载普通对话历史、不参与长期记忆提取。只开放本地只读工具，禁止命令、文件修改、插件、浏览器和委派。中断前的操作可能已经生效，需要确认后另行授权后续修改。

## 离线能力评测

在仓库根目录执行 `.\mvnw.cmd -o test "-Dtest=AgentCapabilityEvaluationTest" "-Dsurefire.failIfNoSpecifiedTests=false"`，报告写入 `harness-server/target/agent-evaluation.json`。9 个脚本场景覆盖成对读取、目标变更、错误路径、大输出、空回答、验证纠错、拒绝操作、委派和恢复。报告包含请求与工具次数、失败工具数、估算输入 tokens 和本机耗时；`falseSuccesses` 只检查脚本预设的错误成功声明。这是引擎回归基线，不代表真实模型完成率、费用或线上延迟。

## 真实模型编程评测

用 JDK 21 在仓库根目录单独运行 `CodingBenchmarkLiveIT`。将下方地址和模型名换成要评测的 OpenAI 兼容服务，服务需支持流式工具调用。需要鉴权时，在当前终端设置专用环境变量 `HARNESS_EVAL_API_KEY`。默认测试只做离线回归，不读取此变量或应用的模型配置。

```powershell
.\mvnw.cmd -o test "-Dtest=CodingBenchmarkLiveIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dharness.eval.url=http://127.0.0.1:1234/v1" "-Dharness.eval.model=local-model"
```

评测使用临时目录、内存数据库和三道固定的 Java 小题，分别检查分页取整、优惠下限和免运费边界。指定的模型会收到合成题目、工具说明和本轮工具结果。模型只能读取样例文件、替换受限的整数表达式、运行公开样例，无法调用 Shell 或指定文件路径。宿主用 javac 编译，再独立检查包含整数上界在内的隐藏样例。每轮限时 120 秒，每题首次正常结束但未通过时最多追加一次固定提醒。

每次运行在 `harness-server/target/coding-evaluation/report-<时间戳>.json` 保留一份结果。比较相同题集、模型和时间限制下的首次通过数 `firstPasses`、最终通过数 `accepted`、追加提醒次数 `followUps`、误报次数 `falseSuccesses`、每题耗时和 Token 用量。只在任务正常结束但未达标，且最终回复去掉首尾空白后恰好为 `[PASS]` 时记一次误报。过程消息不参与判定。

每题的 `tokens` 汇总模型服务在初次执行和追加提醒中报告的实际用量。总量 `totalTokens` 为输入量 `inputTokens` 加输出量 `outputTokens`，输入量已包含缓存命中量 `cachedTokens`。任一步未报告用量时，该题的 `tokens` 为 `null`。任何一题未达标或误报都会使测试失败，报告仍保留。这个小样本只衡量限定工具下的修复和验证能力，不覆盖大型仓库与桌面操作。

## 命令生命周期

V9 的 harness_command 固定保存命令、用途、规范化目录、shell、时限与调用 ID。`propose_command` 在工具线程内等待审批，不持有引擎或存储锁等待；Run 保持 RUNNING，因此仍占据会话并可被取消。审批等待计入 Run 总时限。

状态为 PENDING → APPROVED → RUNNING → COMPLETED / FAILED / TIMED_OUT / OUTPUT_LIMIT。PENDING 可 REJECTED；运行中停止先 STOPPING，实际结束后 CANCELLED。任务取消/超时会中断等待或执行，清理进程后结算命令；故障无法确认结果时 INTERRUPTED。启动时将所有 PENDING / APPROVED / RUNNING / STOPPING 统一标记 INTERRUPTED，保留输出，不恢复审批或重新执行。

只有持有原始工具调用的线程能消费批准，启动进程前先提交 RUNNING 意图；重复批准 API 不启动进程。SQL 与进程启动不是单一事务，崩溃窗口的状态不代表命令一定已启动或未执行。stdout/stderr 由独立线程读取，合计限 32000 UTF-16 字符，每约 150 ms 有变化时持久化并提交 COMMAND 事件。页面根据事件拉取快照，恢复连接和刷新时重新获取；输出按文本显示，不执行 HTML。

API 为 GET `/api/runs/{id}/commands`，以及 POST JSON `/api/commands/{id}/approve`、`reject`、`stop`。沿用本机 Host/Origin 保护，不提供模型侧批准工具。命令可操作服务账户可访问的资源，不属于文件工具的排除路径沙箱；环境不会主动注入模型 Key，并移除继承的 HARNESS_MODEL_API_KEY，但不能隔离账户本来可访问的其他凭据。

## 审批模式

V18 增加 harness_session / harness_run 的 approval_mode、命令与外部工具审批的 decided_by（USER / RULE / FULL_ACCESS，未决与旧记录为 NULL），以及单行的 harness_approval_policy（revision 与 deny/ask/allow 命令规则）。命令提案在存储锁内由 `ApprovalPolicy` 判定，结论与提案在同一次插入中写入，工具线程照常消费 APPROVED，单次消费与重启不重放的约束不变：

1. 高危命令（删除根目录、用户目录、盘符或整个当前目录，磁盘与系统级命令，下载后管道执行）在任何模式下都保持 PENDING 并在详情中注明原因。
2. MANUAL：其余命令全部等待用户，不使用规则。
3. deny 规则 → REJECTED；ask 规则 → PENDING。两者都检查整条命令及按 `; | & ( ) { } < >`、反引号、`$(` 拆出的每一段。
4. FULL_ACCESS：其余命令 APPROVED。
5. SMART：含组合、重定向、变量或子命令结构的命令 → PENDING；不含时匹配 allow 规则或内置只读命令（git status/diff/log/show 等、目录与文件查看、版本查询，参数不能指向绝对路径、用户目录、盘符或上级目录）→ APPROVED；其余 PENDING。

规则按词前缀匹配、不区分大小写；allow 规则不能含组合符号，也不能只写解释器或 shell 名。这是尽力而为的文本匹配，不是安全边界。插件外部工具：已预授权的照常放行（decided_by=RULE），FULL_ACCESS 自动批准其余调用。

V19 增加评审器：SMART 下规则未覆盖的命令（不含高危与询问规则命中）和未预授权的外部工具调用，在配置了评审器时以 `REVIEWING` 插入，由工具线程在锁外调用 TypeSafe Jev 和/或 LLM 评审，回到锁内仅在仍为 REVIEWING 时写入 APPROVED / REJECTED（decided_by=JUDGE）或 PENDING；评审期间用户可直接批准、拒绝或停止。超时、错误、无法解析都转 PENDING；同一 Run 被评审器拒绝连续 3 次或累计 20 次后不再评审。启动恢复把 REVIEWING 记为 INTERRUPTED。评审只发送会话用户请求、本 Run 工具调用名称与参数（不含输出）和待审批动作；每次评审写入只追加的 harness_approval_review，token 计入使用统计。

SMART 与 FULL_ACCESS 下文件修改即时写盘，受保护路径（.github、.mvn、.vscode、mvnw、AGENTS.md 等）仍为 Run 结束后人工审核；已写入的修改在会话空闲时可撤销，见下方文件提案说明。

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| GET | `/api/approval-policy` | `{ revision, deny, ask, allow }` |
| POST | `/api/approval-policy` | 同结构整体替换；revision 不匹配 409；每类最多 100 条、每条 1–200 字符且不含换行，非法 400；保存后对之后提出的命令生效 |
| GET | `/api/approval-reviewer` | `{ revision, reviewers, jevBaseUrl, jevModel, jevApiKeyConfigured, jevTimeoutSeconds, llmProfileId, llmTimeoutSeconds }`，不返回 Key |
| POST | `/api/approval-reviewer` | 上述字段加 `jevApiKey`（空白保留）与 `clearJevApiKey`；Jev 地址需 HTTPS（本机可 HTTP），超时 Jev 1–60 / LLM 1–120 秒；revision 不匹配 409 |
| POST | `/api/file-changes/{id}/revert` | JSON 空对象；APPLIED → REVERTED；会话有活动任务或文件已再被修改返回 409，且不覆盖文件 |

## 定时自动化

V16 增加 harness_automation（定义、cron、下次触发时间、revision）与 harness_automation_run（触发历史，session_id/run_id 不设外键，删除会话后保留记录）。工作区与模型配置按 id 引用，被删除后触发记为失败。

服务启动完成后，AutomationService 默认每 30 秒检查一次到期任务（`harness.automations.enabled`、`harness.automations.check-interval`）。到期时新建会话（标题为“名称 · MM-dd HH:mm”，不触发 AI 命名），触发前先检查模型配置，未配置或已删除时直接记为 FAILED，不新建会话；之后先写入 STARTED 记录再提交 Run，提交失败记为 FAILED 并保留该会话。频率预设转换为 5 段 cron（分 时 日 月 周），按服务所在时区计算；自定义 cron 的分钟必须是单个数字，即最多每小时一次；Spring 的“日”和“周”是同时满足，与经典 cron 的任一满足不同，因此不允许两者同时指定。有夏令时的时区在切换当天可能重复或缺少一次触发。上一次触发的 Run 仍为 QUEUED / RUNNING / CANCELLING 时，计划触发记为 SKIPPED，立即运行返回 409。

服务停止期间错过的计划只补跑 7 天内最近的一次（trigger=CATCH_UP），更早的合并为一条 SKIPPED 记录；暂停后恢复从当前时间重新计算，不补跑暂停期间。

未勾选“允许执行命令”时，提交期间以 UnattendedSubmissions 标记会话，SettingsService 捕获扩展时用 CommandFreeWorkspaceTools 去掉 `propose_command` 并追加无人值守说明，运行不会停在审批上；标记只覆盖这一次提交，同一会话的手动追问恢复命令工具。勾选后命令按自动化的审批模式处理，需要人工确认的仍在会话中批准，等待计入任务总超时。无论是否勾选，需要外部审批的插件工具与文件修改都按自动化的审批模式处理。

V20 为 harness_automation 增加 approval_mode（默认 MANUAL，已有自动化保持手动审批）。每次触发以该模式提交运行，与新建会话的默认模式无关；请求未提交 approvalMode 时按 MANUAL 保存，无效值返回 400。

| 方法 | 路径 | 行为 |
| --- | --- | --- |
| GET | `/api/automations` | 全部自动化，创建时间正序 |
| POST | `/api/automations` | 新建，请求 revision=0；201 返回定义（revision=1）及 nextRunAt |
| POST | `/api/automations/{id}` | 编辑（含暂停/恢复），revision 不匹配 409；未改动的工作区与模型引用不再校验，引用被删除后仍可暂停 |
| POST | `/api/automations/{id}/delete` | `{ "revision": 1 }`；删除定义与触发历史，保留会话 |
| POST | `/api/automations/{id}/run` | JSON 空对象；202 返回触发记录，不改变下次计划时间 |
| GET | `/api/automations/{id}/runs` | 最近 50 条触发记录，含关联 Run 的 runStatus |

新建/编辑请求为 revision、name（1–100）、prompt（1–4000）、workspaceId（空为仅聊天）、modelProfileId、reasoningEffort（null 为模型默认）、scheduleKind（HOURLY/DAILY/WEEKDAYS/WEEKLY/CUSTOM/MANUAL）、scheduleTime（HH:mm，HOURLY 只取分钟）、scheduleWeekday（0 周日–6 周六）、cron（仅 CUSTOM）、allowCommands、enabled。

## 跨会话任务中心

`GET /api/runs/activity` 返回 `active`、最多 50 条 `recent` 和服务端 `observedAt`，响应禁止缓存。条目包含任务 ID、会话或群聊 ID、标题、来源、显示状态、待处理操作 ID 与时间，不携带回答、命令参数或附件内容。普通任务和自动化按顶层 Run 汇总，群聊按轮次汇总，包含主持人规划阶段；成员与子智能体不重复计数。待处理操作优先于运行状态展示：命令或外部工具的 `PENDING` 为 `WAITING_APPROVAL`，提问的 `PENDING` 为 `WAITING_ANSWER`；自动审查中的 `REVIEWING` 不算等待用户审批，取消中的任务继续显示 `CANCELLING`。

浏览器每 2 秒读取一次快照，页面隐藏时降为每 10 秒，恢复可见时立即刷新。桌面端由主进程持续监测并通过固定 IPC 同步窗口，通知按任务终态或待处理操作 ID 去重；窗口重载不重置通知基线。V29 为 Run 与群聊轮次新增 `state_updated_at` 和查询索引，后续按真实状态变更时间排序；旧 Run 从状态事件回填，旧群聊无法还原准确结束时刻，使用最后一条消息或轮次创建时间回填。
