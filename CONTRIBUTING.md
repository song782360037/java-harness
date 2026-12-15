# 参与 Java Harness 开发

欢迎用中文或英文提交 Issue 和 Pull Request。参与讨论前请阅读[社区行为准则](CODE_OF_CONDUCT.md)。

## 提交问题

先搜索已关闭和开放的 Issue。报告缺陷时，请给出操作系统与架构、安装包或源码版本、桌面端或浏览器、模型接口与审批模式，并附最小复现步骤、预期行为和实际结果。请移除模型密钥、私有代码、会话内容、截图中的个人信息和本机路径。涉及安全风险时，请勿公开敏感细节。

工作区问题可用一个只含示例文件的 Git 仓库复现。说明问题发生在任务执行、审批、重启还是恢复阶段。涉及模块架构、数据库迁移或公共 SPI 的变更，建议先讨论兼容方案。

## 验证变更

从仓库根目录使用 JDK 21、Node.js 22.12+ 和 npm。按改动范围运行检查。完整构建的顺序与 [CI](.github/workflows/build.yml) 一致。

```bash
npm --prefix harness-web ci
npm --prefix harness-web run build
npm --prefix harness-web test
npm --prefix harness-desktop ci --ignore-scripts
npm --prefix harness-desktop test
sh ./mvnw -B -ntp -Pweb clean verify
```

Windows 下最后一步使用 `.\mvnw.cmd -B -ntp -Pweb clean verify`。Java 使用 Spotless 和 `palantir-java-format`，仅格式化涉及的文件。请遵守[模块边界](docs/development.md)，避免提交本机的 `data/` 目录或日志。

## Pull Request

1. Fork 仓库，从 `master` 创建分支。一次提交聚焦一个问题，遵循 Conventional Commits，例如 `fix(web): 修正会话列表选中状态`。
2. 在 PR 中关联 Issue，说明变更前后行为、影响范围、验证命令和未验证项。界面改动附脱敏截图。
3. 以 `master` 为目标提交 PR，并根据 CI 结果和审查意见更新。

## For English-speaking contributors

Issues and pull requests in English are welcome. Include a minimal reproduction, your environment and expected behavior. Remove credentials and private data. Branch from `master`, run the relevant checks above and include the results and any untested cases in your PR.
