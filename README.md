<div align="center">

<img src="harness-web/public/harness-icon.svg" alt="Java Harness Logo" width="76" height="76" />

# Java Harness

**本地优先的 AI 编程工作台**

用你自己的模型，在你自己的电脑上编程、带一个 Bot 团队、远程指挥任务 —— 代码、记忆和密钥都留在本机。

<p>
  <a href="https://github.com/song782360037/java-harness/actions/workflows/build.yml"><img src="https://github.com/song782360037/java-harness/actions/workflows/build.yml/badge.svg" alt="Build" /></a>
  <a href="https://github.com/song782360037/java-harness/releases"><img src="https://img.shields.io/github/v/release/song782360037/java-harness?display_name=tag&sort=semver&color=2d6a4d" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="License" /></a>
  <img src="https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F?logo=springboot&logoColor=white" alt="Spring Boot 3.5" />
  <img src="https://img.shields.io/badge/Vue-3-42b883?logo=vuedotjs&logoColor=white" alt="Vue 3" />
  <img src="https://img.shields.io/badge/Electron-Desktop-47848F?logo=electron&logoColor=white" alt="Electron" />
  <img src="https://img.shields.io/badge/platform-Windows%20%7C%20macOS%20%7C%20Linux-lightgrey" alt="Platform" />
</p>

<p>
  <a href="#30秒看懂">30 秒看懂</a> ·
  <a href="#演示视频">演示视频</a> ·
  <a href="#界面预览">界面预览</a> ·
  <a href="#核心能力">核心能力</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#插件与扩展">插件与扩展</a> ·
  <a href="#系统架构">系统架构</a> ·
  <a href="#常见问题">常见问题</a> ·
  <a href="#参与贡献">参与贡献</a>
</p>

</div>

---

## 30 秒看懂

**Java Harness 是什么？**

一个运行在本机的开源 AI 编程工作台。接上你选的模型，打开你的项目工作区，就能写代码、审变更、跑流水线、让 Bot 团队在后台干活 —— 不用把项目和数据交给云端工作台。

**适合谁？**

- 想自己掌控模型、密钥和数据的开发者
- 同时用 Claude Code、Codex 等多个本地 Agent，想看清用量和成本的人
- 想用微信 / 飞书 / Telegram 远程触发任务，或想给团队搭一套固定研发流水线的人

**先说清楚：**

- 桌面客户端内置精简 JRE，**不用预装 JDK**；从源码构建才需要 JDK 21。
- 主服务默认只监听 `127.0.0.1`，会话、记忆、加密凭据存在本机 H2 数据库。
- 它不是操作系统级安全沙箱，命令仍以当前系统账户权限运行，别在不信任的仓库里开完全访问模式。

## 演示视频

30 秒快速看一下整体长什么样：

https://github.com/user-attachments/assets/27a9a512-3f3d-4de2-a0a7-ada56c1fff57

## 界面预览

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/assets/preview-bots.jpg" alt="桌面 Bot 团队工作台与沙箱互动小程序" />
      <br />
      <sub><strong>Bot 团队与互动小程序</strong> · 3D 翻面工位、跨 Bot 委派与沙箱 HTML 小程序</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/assets/preview-usage.jpg" alt="全本机 6 大 Agent 用量全景统计" />
      <br />
      <sub><strong>全本机多 Agent 用量看板</strong> · 6 大本地 Agent 聚合趋势与 365 天热力图</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="docs/assets/preview-flows.jpg" alt="人机泳道流水线" />
      <br />
      <sub><strong>固定泳道流水线</strong> · AI / ACP 岗位自动流转与人工关键节点把关</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/assets/preview-memory.jpg" alt="长期记忆主题图谱" />
      <br />
      <sub><strong>长期记忆图谱</strong> · 主题聚类、显式关联与原文来源追溯</sub>
    </td>
  </tr>
</table>

## 核心能力

### 1. 编程工作台

- 工作区文件树、Git 变更审阅、`Ctrl/Cmd+K` 命令面板、跨会话全文检索，9 套明暗主题。
- 内置 `web_search` / `web_fetch`、`find_files` / 正则 `search_files` / `replace_all` / 安全 `delete`，终端支持 ANSI 清理与关键词过滤。
- 自动加载 `.harness/instructions.md` / `AGENTS.md` / `CLAUDE.md` 项目规范和 `.harness/prompts` 快捷任务。

### 2. Git Worktree 与检查点

- 按会话创建独立 Git Worktree 并行开发，Diff 审阅、暂存、提交、安全回并都在面板里完成。
- 从任意历史检查点一键分叉（Fork）继续探索，或回退（Rewind），按逆序安全还原之后的文件改动。

### 3. Bot 团队、互动小程序与手机伴侣

- 组建多角色常驻数字员工团队：30 款原创矢量角色、3D 翻面工牌、灵动岛、聊天 / 后台任务分离调度、跨 Bot `@` 静默委派、SOP 做法与例行定时。
- Bot 能生成沙箱单文件 HTML 互动小程序，分屏展示、热更新，最小化后 5 分钟热保活。
- 局域网手机伴侣默认关闭，按需开启独立端口 `4317`，同一 Wi-Fi 下扫码 + 4 位配对码就能在手机上指挥 Bot、打开小程序。

### 4. 桌面控制（Computer Use）

- 集成独立 MIT 许可 Rust 驱动 `cua-driver`（Windows / macOS / Linux），在「设置 → 桌面控制」一键下载安装（断点续传 + SHA-256 校验）与三端权限自检。
- 内置 `desktop` 子智能体、多模态截图与视觉滑动裁剪、已有窗口复用与托盘唤醒、自主执行分层审批、敏感应用黑名单、全局急停热键与无焦点置顶状态浮层。

### 5. 5 大平台双向 IM

原生接入 **微信 ClawBot、企业微信、飞书、Telegram、QQ**，双向收发消息，本机会话 / 任务实时联动，在常用聊天工具里远程触发与跟进任务。

### 6. 记忆、流水线与用量

- **长期记忆图谱：** 从历史对话自动沉淀架构约定、工程偏好与排障经验，主题聚类呈现，支持显式关系连线、跨会话召回、原文来源追溯与人工纠偏。
- **人机泳道流水线：** 按需求生成固定研发流水线，AI 岗位可绑定 `/claude`、`/codex` 等 ACP 外部智能体自动流转，关键节点在「你」泳道人工把关、打回闭环。
- **定时自动化：** 每天 / 工作日 / 每周 / 每小时 / Cron，自动新建会话或防重入触发流水线。
- **多 Agent 用量全景：** 自动聚合本机 Java Harness、Claude Code、Codex、Antigravity、WorkBuddy 与 Qoder 的会话日志，看堆叠趋势、365 天热力图、缓存命中率与模型明细。

### 7. 模型与扩展生态

- 接任意兼容 OpenAI Chat Completions 接口的服务或本地模型网关，支持瞬态错误自动重试与思考强度调节。
- 统一管理插件包、Markdown 技能、MCP 连接器（`stdio` 与 Streamable HTTP）与外部 ACP 智能体（`/claude`、`/codex`）。

> 完整的能力对照见下表，原先的长段落都收进了这里，不再重复写两遍。

| 能力 | 一句话说明 |
| --- | --- |
| 本机桌面控制 | 7 个原子桌面工具、坐标缩放、无障碍树截断、多模态截图回传与时间线预览，三档审批 + 黑名单 + 急停 |
| 5 大平台 IM | 微信 / 企业微信 / 飞书 / Telegram / QQ 双向接入，设置页统一配置启停与加密凭据 |
| Bot 团队 | 双轨调度、跨 Bot 委派、双区文件、SOP 与全局技能导入、例行定时、30 款 SVG 角色 |
| 沙箱小程序 | 单文件 HTML 看板 / 小工具，沙箱 `iframe`、安全预览、分屏交互、`window.harnessBot` 双向通信 |
| 手机伴侣 | 端口 `4317`，扫码 + 4 位配对码 + HttpOnly Cookie，手机上查看 Bot、收发消息、打开小程序 |
| 用量统计 | 并行流式解析 + 增量缓存 6 大本地 Agent 日志，趋势、缓存命中率、模型明细、近一年热力图 |
| 泳道流水线 | 可复用岗位流转图，触发器 + 内置模型 / ACP 岗位 + 人工把关节点，打回闭环，接入任务中心与桌面通知 |
| 定时自动化 | 每天 / 工作日 / 每周 / 每小时 / Cron / 手动，到点新建会话或触发流水线 |
| 长期记忆 | 对话提炼项目记忆，主题图谱、显式关系、人工纠偏、追溯原始会话 |
| Git Worktree | 会话级隔离开发，Diff 审阅、暂存 / 取消暂存、提交、安全回并 |
| 检查点分叉 / 回退 | 从任意消息节点分叉，或原地回退并逆序还原之后的文件改动 |
| 工作台与代码工具 | 文件树预览、`find_files` / `search_files` / `web_search` / `web_fetch`、终端检索过滤、项目规范自动加载 |
| 主题与启动动画 | 5 浅 + 4 深共 9 套主题，三种桌面开场动画，即切即存 |
| 提示词优化与边界 | 结合最近对话、文件引用与相关记忆润色草稿；手动 / 智能 / 完全访问三档执行策略、命令规则、完整运行快照 |

## 快速开始

### 方式一：下载桌面客户端（推荐）

前往 [Releases](https://github.com/song782360037/java-harness/releases) 选对应平台安装包，均内置精简 JRE，无需预装 JDK：

| 平台 | 安装包 | 数据保存在 |
| --- | --- | --- |
| Windows (x64) | `Java-Harness-Setup-<版本>-x64.exe`，支持应用内自动更新 | `%APPDATA%\Java Harness\` |
| macOS (Apple Silicon / Intel) | `Java-Harness-<版本>-mac-arm64.dmg` 或 `-mac-x64.dmg` | `~/Library/Application Support/Java Harness/` |
| Linux (x64) | `Java-Harness-<版本>-linux-x64.AppImage`（支持应用内自动更新）或 `-linux-x64.deb` | `~/.config/Java Harness/` |

> [!NOTE]
> 安装包若未做代码签名：Windows 首次运行 SmartScreen 选择「仍要运行」；macOS 拖入应用程序后若提示无法验证，可在终端执行 `xattr -rd com.apple.quarantine "/Applications/Java Harness.app"`。

### 方式二：从源码构建运行

**环境要求：** JDK 21（配置 `JAVA_HOME`）、Node.js 22.12+（推荐 24 LTS）与 npm。无需单独安装 Maven，仓库自带 Maven Wrapper。

```bash
git clone https://github.com/song782360037/java-harness.git
cd java-harness

# 1. 构建前端工作台
npm --prefix harness-web ci
npm --prefix harness-web run build

# 2. 打包包含前端资源的后端 JAR（Windows 下使用 .\mvnw.cmd）
sh ./mvnw -B -ntp -Pweb clean verify

# 3. 启动本地服务（用通配符，避免版本号变了还要改命令）
java -jar harness-server/target/harness-server-*.jar
```

启动后在浏览器访问 <http://127.0.0.1:8080/>，数据默认写入启动目录下的 `data/`。

### 首次配置：5 分钟上手

1. **接模型：** 打开 **设置 → 模型与提供商**，添加模型提供商（API 地址与 Key）并配置模型。
2. **开任务：** 点击 **新的任务**，在输入框底部选项目工作区、模型与思考强度；或按 `Ctrl/Cmd+K` 打开命令面板。
3. **按需开启：** 在左侧栏进入 **Bot**、**流水线**、**记忆** 与 **自动化**；在 **设置** 中启用 **桌面控制**（一键安装 `cua-driver` 并自检权限）、配置 **IM 渠道**、切换 **外观主题**、查看 **使用统计**、开启 **局域网设备** 手机伴侣。

开发模式（前后端分别热启动）与端口配置见 [使用与开发参考](docs/usage-and-development.md)。

## 插件与扩展

在 **设置 → 扩展** 中统一发现、安装与管理插件、技能、MCP 连接器和外部智能体：

| 扩展类型 | 用途 | 接入方式 |
| --- | --- | --- |
| **插件（Plugins）** | 将技能、命令与工具打包为可复用的团队工作流（如代码审查、架构理解、发布检查） | 从本地目录或 ZIP 安装 |
| **技能（Skills）** | 为特定工程任务注入方法论与规范（如根因分析、测试用例设计、技术文档），支持一键导入 Bot 做法 | 直接编写 Markdown 技能正文 |
| **连接器（MCP）** | 将外部 MCP 服务的工具接入对话，支持 `stdio` 与 Streamable HTTP | 配置本地命令行程序或远端 MCP 服务地址 |
| **外部智能体（ACP）** | 在对话、流水线岗位或 Bot 中委派任务给 Codex、Claude Code 或其他 ACP v1 智能体 | 配置本地可信的 ACP v1 stdio 适配器 |

在聊天输入框键入 `/` 可快速唤起插件命令与外部智能体。示例插件在 [`examples/plugins`](examples/plugins)，详细说明见 [扩展使用与开发](docs/plugins.md) 与 [外部智能体（ACP）](docs/external-agents.md)。

<details>
  <summary><strong>查看外部智能体（/claude、/codex）配置说明</strong></summary>

1. 安装对应的 ACP 适配器：[Codex ACP](https://github.com/agentclientprotocol/codex-acp) 或 [Claude Agent ACP](https://github.com/agentclientprotocol/claude-agent-acp)，并按上游文档完成本地认证。Java Harness 不安装适配器，也不转交自身模型 API Key。
2. 打开 **设置 → 扩展 → 外部智能体**，添加对应预设（可保留命令名或指定绝对路径），点击 **测试连接** 验证 ACP 握手后启用保存。
3. 回到对话并选择工作区，在消息开头输入 `/claude` 或 `/codex` 加任务描述（例如 `/claude 梳理项目模块之间的依赖`），也可在 **流水线** 岗位或 **Bot** 配置中直接绑定外部智能体。

> 外部任务在工作区第一个目录运行，不转发 Java Harness 的对话历史、记忆、附件或 MCP 配置，仍以当前系统账户权限运行（Codex 默认 `read-only`，Claude Code 默认 `plan`）。外部程序直接改动的文件无法在 Java Harness 内撤销。

</details>

## 系统架构

<p align="center">
  <img src="docs/assets/architecture.svg" alt="Java Harness 系统架构图" width="100%" />
</p>

```text
java-harness/
├── harness-spi/        Session / Run / Event 与引擎、模型、存储契约（纯 Java 21）
├── harness-core/       执行调度、上下文组装与预算、状态仲裁、取消与截止时间（纯 Java 21）
├── harness-adapters/   OpenAI 兼容 HTTP 适配、工作区工具、多 Agent 用量解析与 JDBC 存储
├── harness-server/     Spring Boot 装配、REST / SSE 接口、Bot / 局域网伴侣与 Flyway 迁移
├── harness-web/        前端工作台（Vue 3 + TypeScript + Vite）
├── harness-desktop/    Electron 桌面壳与 Windows / macOS / Linux 跨平台安装包构建
├── examples/           示例插件
└── docs/               架构设计、运行约定与开发文档
```

`harness-core` 与 `harness-spi` 保持**纯 Java 依赖**，不引入 Spring、数据库或 HTTP 客户端；适配层基于 JDK HttpClient、Jackson 与 Spring JDBC 实现；服务层负责 Spring Boot 装配、Bot 与局域网移动伴侣服务及数据库迁移。

## 安全与使用边界

- 面向**本机单用户**与**可信项目目录**，主服务默认仅监听本机回环地址 `127.0.0.1`。
- 本机桌面控制默认关闭，启用后内置密码管理器等敏感应用黑名单（观测与交互双侧硬拦截），配备全局急停热键与非抢焦点状态浮层；定时自动化与局域网手机伴侣默认禁用桌面写操作，需在设置中显式开启。
- 局域网手机伴侣默认关闭，开启后运行在独立端口（默认 `4317`），采用 4 位配对码与 HttpOnly Cookie 授权，本地仅存令牌 SHA-256 哈希，随时可撤销设备。
- 模型 API Key 与连接器凭据均在本地加密保存，不会回显。
- 文件修改与命令规则属于尽力而为的工程防护，**不是操作系统级安全沙箱**；执行的命令仍具备当前系统账户权限，请勿在不信任的仓库中开启完全访问模式。
- 服务重启后可完整回看历史记录与调用快照，但不会自动续跑中断任务或重放外部调用。

## 常见问题

**Q：一定要装 JDK 吗？**
A：不用。下载桌面客户端就能直接用，内置精简 JRE。只有从源码构建才需要 JDK 21 和 Node.js 22.12+。

**Q：我的代码和对话会上传到云端吗？**
A：不会。主服务只监听 `127.0.0.1`，会话、记忆、凭据存在本机 H2 数据库。唯一会发出去的是你配置的模型提供商调用，取决于你选的模型服务。

**Q：支持哪些模型？**
A：任意兼容 OpenAI Chat Completions 接口的服务或本地模型网关，支持瞬态错误自动重试与思考强度调节。

**Q：微信 / 飞书怎么接进来？**
A：在 **设置** 里配置 IM 渠道，原生支持微信 ClawBot、企业微信、飞书、Telegram、QQ，双向收发，凭据加密存在本机。

**Q：手机能用吗？**
A：能。按需开启局域网手机伴侣（端口 `4317`），同一 Wi-Fi 下扫码 + 4 位配对码，就能在手机上看 Bot 团队、收发消息、打开小程序。默认是关闭的。

**Q：改错了能回退吗？**
A：能。支持按会话的 Git Worktree 隔离开发，也支持从任意历史检查点分叉或回退，并按逆序还原之后的文件改动。

## 文档导航

| 文档 | 内容说明 |
| --- | --- |
| [使用与开发参考](docs/usage-and-development.md) | 环境准备、源码构建、热启动开发、模型配置与工作区操作 |
| [扩展使用与开发](docs/plugins.md) | 插件、技能与 MCP 连接器的安装、配置及开发示例 |
| [外部智能体（ACP）](docs/external-agents.md) | 通过 ACP v1 接入 Codex、Claude Code 与自定义外部智能体、权限模式及续接规则 |
| [固定流水线](docs/flows.md) | 流程生成、岗位流转、人工审核节点与接口说明 |
| [长期记忆](docs/memory.md) | 自动提炼、历史回填、主题图谱与召回规则 |
| [提示词优化](docs/prompt-optimization.md) | 草稿优化流程、上下文与记忆来源 |
| [桌面客户端](docs/desktop.md) | Windows / macOS / Linux 安装包构建、发布、自动更新与数据目录 |
| [运行约定](docs/runtime.md) · [开发边界](docs/development.md) | 任务生命周期、审批模式、工程边界与编码约定 |
| [功能验证记录](docs/verification.md) · [扩展验证记录](docs/plugin-validation.md) | 各模块功能验证过程与结果 |

## 参与贡献

欢迎提交 Issue 和 Pull Request！

1. Fork 本仓库并基于 `master` 创建特性或修复分支。
2. 修改完成后在本地运行完整检查：

   ```bash
   npm --prefix harness-web ci
   npm --prefix harness-desktop ci --ignore-scripts
   npm --prefix harness-web run typecheck
   npm --prefix harness-web test
   npm --prefix harness-desktop test
   sh ./mvnw -B -ntp clean verify
   ```

3. Java 代码使用 [Spotless](https://github.com/diffplug/spotless)（`palantir-java-format`）格式化，请仅格式化改动文件，避免带入无关变更。
4. 提交信息遵循 [Conventional Commits](https://www.conventionalcommits.org/zh-hans/)（如 `feat: ...`、`fix: ...`、`docs: ...`）。
5. 涉及模块架构、数据库迁移或公共 SPI 契约的改动，建议先开 Issue 讨论方案。

GitHub Actions 会在 Windows 与 Linux 环境下自动运行完整构建与测试。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
