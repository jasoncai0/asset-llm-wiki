# Agent 调用 AssetWiki 生成一致性强约束示例

演示 Agent 如何通过 AssetWiki 的渐进加载、前置冲突门禁、权威契约锁定与后置确定性护栏自愈，保证**跨多个业务触点生成产物 100% 参数一致、零设定崩坏**。

## 三道一致性约束机制

1. **前置冲突阻断门禁（Conflict Gate）**：按 `L0 -> L1` 扫描候选规范与 `SUPERSEDES / CONTRADICTS` 边；若核心品牌规范存在未消解冲突（如 `#0044CC` 与 `#00C896` 并存争议），直接阻断盲目生成，避免不同触点各自猜色值。
2. **中置唯一权威契约锁定（Authority Contract Lock）**：自动剔除已被 `SUPERSEDES` 替代的历史旧规范并将其旧色值拉入禁用表，从唯一生效规范与 IP 角色 `L2` 编译页提取机器可校验契约（标准色、禁用色、字体、留白下限、角色必含特征与负面禁用词）。
3. **后置 4 维确定性断言与漂移自动纠偏（Guardrail & Self-Healing）**：对每个触点的模型输出跑 4 项代码级断言（`COLOR_TOKEN_LOCK`、`TYPOGRAPHY_WHITESPACE`、`CHARACTER_OOC_GUARD`、`AUTHORITY_LINEAGE_TRACE`）；一旦首轮出现幻觉漂移，自动将违约明细拼成纠偏指令触发第 2 轮重写直至 100% 合规。

## 运行方式

### 方式 1：可视化控制台一键对比
打开 `http://127.0.0.1:18080`，切换到顶部 **「Agent 一致性约束 Demo」** 页签，点击「运行 Agent 一致性约束闭环」，即可并排查看：
- 每一跳 MCP 工具调用轨迹与 SQL 条数；
- 锁定的权威契约色板与正负向边界；
- 第 2 触点「Attempt #1 漂移被护栏打回 -> Attempt #2 自动纠偏全绿」的完整规则比对表；
- AssetWiki 约束组（`100%` 合规）vs 无约束裸跑组（`22%` 合规）的跨触点漂移对照。

### 方式 2：外部 MCP Agent 命令行调用
```bash
# 直接通过 /mcp 协议运行多触点一致性闭环
python3 examples/agent-consistency-guard/consistency_agent.py

# 若当前空间存在未解冲突，可带 --auto-resolve-if-blocked 自动调用 wiki_resolve_conflict 解冲突后重跑并写回产物
python3 examples/agent-consistency-guard/consistency_agent.py --auto-resolve-if-blocked --commit
```
