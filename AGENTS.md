# 项目基础指引

## 参考项目

- Pocket 是 BetterGI 的 Android 口袋版；开发或调整对应功能时，先对照 BetterGI PC 端实现，再结合 Android 平台适配。
- 参考仓库：<https://github.com/babalae/better-genshin-impact>（核心源码目录为 `BetterGenshinImpact/`），直接查阅该远程源码仓库，再结合 Android 平台适配。

## 文档导航

按当前任务读取对应文档，避免一次性加载全部文档：

- **功能规划 / 待办排期**：先读 `docs/待实现功能清单.md`（P0–P3 优先级、验收标准与不移植项）。
- **地图追踪算法与架构**：先读 `docs/地图追踪-概要设计.md`。
- **队伍识别、续盾与元素采集**：先读 `docs/队伍识别与元素采集.md`。
- **多分辨率、挖孔屏与 UI 边界偏移**：先读 `docs/多分辨率与HUD自动锚定.md`。
- **地图缩放策略与实测**：先读 `docs/地图缩放修复验证.md` 与 `docs/挪德卡莱特产路线实测.md`。
- **卡死回退与触控清理**：先读 `docs/卡死回退与输入清理.md`。
- **悬浮窗 UI 规范与验证**：先读 `docs/悬浮窗UI改造-设计.md` 与 `docs/悬浮窗UI改造-验证.md`。
- **真机调试与自动化**：先读 `docs/地图追踪-真机调试经验.md` 与 `tools/ANDROID-AUTOMATION.md`。
- **构建、签名与 Release**：先读 `docs/构建与发布.md`。

## Agent skills

- **Issue tracker**：需求、规格和工单记录在 `ylcmy/bettergi-pocket` 的 GitHub Issues；创建/分诊前读 `docs/agents/issue-tracker.md`。
- **Triage labels**：工单分诊使用两个分类标签和五个状态标签；打标签前读 `docs/agents/triage-labels.md`。
- **Domain docs**：单一领域上下文，`GLOSSARY.md`（根目录）与 `docs/adr/`（按需创建）；改动领域术语或架构前读 `docs/agents/domain.md`。
