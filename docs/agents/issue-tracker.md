# GitHub Issues

用 `gh` 管理 `ylcmy/bettergi-pocket` 的需求、规格和工单。`upstream` 仅供参考和同步。

## 常用操作

- 每次会话首次写入前，运行 `gh repo view --json nameWithOwner`。若结果不是 `ylcmy/bettergi-pocket`，先停下核对。以下 `gh issue` 命令均显式指定 `-R ylcmy/bettergi-pocket`。
- 发布规格或工单用 `gh issue create --title "标题" --body-file "正文文件"`。
- 读取工单用 `gh issue view <编号> --json number,title,body,labels,comments`。
- 列出待办用 `gh issue list --state open --json number,title,labels`，按需加 `--label`。
- 创建子工单时加 `--parent <父编号>`。已有工单用 `gh issue edit <子编号> --parent <父编号>`。
- 添加阻塞关系用 `gh issue edit <子编号> --add-blocked-by <阻塞编号>`。所有阻塞工单关闭后才能开始。
- 无法使用原生关系时，在正文顶部写 `Part of #<父编号>` 或 `Blocked by: #<编号>`。
- 评论用 `gh issue comment <编号> --body "说明"`，标签用 `gh issue edit <编号> --add-label "标签"` 或 `--remove-label "标签"`。
- 关闭时先评论说明原因，再执行 `gh issue close <编号>`。

## Pull requests as a triage surface

**PRs as a request surface: no.**

## Wayfinder

- 用带 `wayfinder:map` 标签的工单记录笔记、已做决定和待解问题。子工单按类型标记 `wayfinder:research`、`wayfinder:prototype`、`wayfinder:grilling` 或 `wayfinder:task`。
- 按父工单中的顺序选取第一条未关闭、未指派且无未解决阻塞的子工单。开始前用 `gh issue edit <编号> --add-assignee @me` 认领。
- 完成后评论并关闭子工单，在父工单的 `Decisions so far` 下添加结论和链接。
