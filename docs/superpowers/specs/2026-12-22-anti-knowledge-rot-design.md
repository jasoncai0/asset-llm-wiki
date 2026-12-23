# AssetWiki OS 防知识腐化（Anti-Knowledge-Rot）机制完整设计方案

日期：2026-12-22
仓库：`asset-llm-wiki`（AssetWiki OS）
状态：Phase 1–3 核心后端已实现并通过真实 MySQL 集成测试（26/26 通过）；博客已发布至 https://www.jasoncai.site/posts/asset-llm-wiki-anti-knowledge-rot.html

---

## 1. 问题诊断与现状证据

当前 `asset-llm-wiki` 已具备不可变原始资料（`asset_raw_source`）、Outbox 异步编译（`OutboxCompileService`）、单跳 `STALE` 标记、人工解冲突（`AssetConflictService`）与手动健康巡检（`WikiLintService`）。但在高频业务迭代与 Agent 持续回写的长期运行下，系统仍存在 **7 类知识腐化盲区**：

| 腐化类型 | 现状表现 | 代码证据 | 生产后果 |
| --- | --- | --- | --- |
| 1. 级联陈旧断层 | 仅在产生 `CONTRADICTS`/`SUPERSEDES` 时对 **1 跳**直接下游标 `STALE`；普通上游更新不触发传播，2 跳及以上间接依赖完全无感 | `AssetIngestTxService.java:442-468` | 上游规范静默改版后，下游第 2–N 跳素材与 Agent 产物仍显示 `ACTIVE_VERIFIED` |
| 2. 时效与到期盲区 | 无生效/失效时间、无复核周期、无最后验证时间字段 | `V1__init_asset_wiki_schema.sql:8-35` | 季节性活动规范、临时促销口径过期后继续被当成现行权威事实 |
| 3. 回写污染与回声室放大 | `AGENT_ARTIFACT` 回写直接置为 `ACTIVE_VERIFIED`，且在编译 `peerSummaries` 中与 `BRAND_SPEC` 平权注入 | `AssetIngestTxService.java:544`、`OutboxCompileService.java:281-316` | Agent 基于旧/冲突知识生成的产物回写后，二次污染后续资产编译，形成正反馈幻觉放大 |
| 4. 消费侧无腐化防火墙 | `AssetSearchService` 与 `ProgressiveWikiService` 仅按词面打分，不剔除已被 `SUPERSEDES` 替代的旧规范，也不降权 `STALE`/`CONFLICT_DETECTED` | `AssetSearchService.java:144-153`、`ProgressiveWikiService.java:326-335` | 腐化知识直接进入 LLM 上下文，导致跨触点生成漂移 |
| 5. 编译漂移不可感知 | `asset_node_content` 未记录 `compiled_raw_id`、`compiled_raw_sha256`、`compiler_model`、`prompt_version` | `V1__init_asset_wiki_schema.sql:37-51` | Prompt 升级、从 `deterministic` 切到 `deepseek-chat` 或编译失败重试耗尽后，无法识别哪些节点与最新原始资料脱节 |
| 6. 被动巡检与截断漏检 | `WikiLintService` 需手动触发，且硬编码 `limit=500`（节点）与 `limit=1000`（边），无定时全量分页巡检 | `WikiLintService.java:68-69` | 节点超 500 或边超 1000 后静默漏检；冲突工单长期滞留无人处理 |
| 7. 腐化不可观测 | 仅有零散的 Open Lint 计数，缺乏新鲜度、权威率、冲突滞留时长、僵尸产物占比等趋势指标 | `WikiLintService.java:166-207` | 无法提前预警知识库退化，也无法衡量治理收益 |

---

## 2. 目标、非目标与工程约束

### 目标

1. **阻断源头污染**：把 Agent 回写产物与权威事实源物理分层，禁止未核验产物或冲突/过期节点污染编译上下文。
2. **消除隐形陈旧**：建立基于事实指纹的有界多跳（最大 5 跳）血缘传播机制，普通上游实质变更也能精准波及下游。
3. **建立时间衰减契约**：支持资产有效期（`valid_until`）与定期复核周期（`review_interval_days`），到期自动降级或预警。
4. **消费侧默认免疫**：在线检索、L0/L1/L2 读取与 MCP 工具默认过滤已替代/已隔离资产，对陈旧/冲突资产显式降权并透传告警元数据。
5. **自治愈与可观测**：定时分页全量巡检（无 500 节点上限），对可安全重编的 `STALE` 节点限速自动自愈，并沉淀租户级健康度快照。

### 非目标

- 不引入外部图数据库（Neo4j）或分布式消息队列（Kafka），全部基于现有 MySQL + Flyway + Outbox + Caffeine 实现。
- 不破坏现有 `compile_status` 枚举值、既有 REST API 及 8 个 MCP 工具的向后兼容性。
- 一期不做基于 LLM 的全库语义去重（仅做确定性结构/指纹/时效/冲突治理，避免 Token 失控）。

### 后端规范约束（遵循 `backend-standards.md`）

- 禁止 N+1：多跳 BFS 每跳单次批量 `IN` 查询；在线读路径 SQL 条数与结果行数无关（O(1)）。
- 默认不 Join：禁止 3 表以上 Join；单表批量查询 + 应用层组装。
- 零业务 JSON 列：所有生命周期、权威层级、巡检指标与血缘溯源字段显式列化。
- 事务短且无远程调用：LLM 编译、自动重编与远程回调全部在事务外执行，状态推进走乐观锁 `version`，缓存失效走 `afterCommit`。
- 迁移采用 expand-contract（新增 `V5__anti_knowledge_rot.sql`，不修改 V1–V4）。

---

## 3. 总体架构：五道防线 + 自治愈闭环

系统围绕资产从「摄入 → 编译 → 传播 → 消费 → 巡检/归档」的全链路，布设五道防线：

```mermaid
flowchart TB
  subgraph D1["防线 1：权威分层与正交生命周期"]
    AT["authority_tier<br/>CANONICAL / VERIFIED_DERIVED /<br/>DRAFT_ARTIFACT / SUPERSEDED_ARCHIVE"]
    FS["freshness_status<br/>FRESH / DUE_FOR_REVIEW / EXPIRED /<br/>SUPERSEDED / QUARANTINED"]
    TC["时间契约<br/>valid_from / valid_until /<br/>review_interval_days / next_review_at"]
  end

  subgraph D2["防线 2：写入与编译防污染门禁"]
    AG["回写准入校验<br/>上游健康检查 + 禁产物生权威"]
    PF["编译 Peer 过滤器<br/>物理剔除草稿/过期/已替代/隔离节点"]
    GV["编译期 Grounding 校验<br/>色值/引用锚点 + fact_fingerprint"]
  end

  subgraph D3["防线 3：有界多跳传播与自愈"]
    FP{"fact_fingerprint<br/>是否变化？"}
    BFS["有界 BFS 传播<br/>沿 REFERENCES/DERIVED_FROM<br/>最多 5 跳、上限 500 节点"]
    AH["限速自愈入队<br/>Outbox RECOMPILE_STALE<br/>冷却窗口防风暴"]
  end

  subgraph D4["防线 4：消费侧腐化防火墙"]
    RF["检索与加载过滤<br/>STRICT_FRESH / WARN_STALE / INCLUDE_ALL"]
    RK["新鲜度降权与重定向<br/>透传 staleReason / supersededByNodeId"]
    UT["异步热度采集<br/>内存聚合 + 定时批量写 usage_stat"]
  end

  subgraph D5["防线 5：定时巡检与健康度大盘"]
    PT["KnowledgeRotPatrolService<br/>Keyset 全量分页扫描（无 500 上限）"]
    SLA["冲突滞留 SLA 升级<br/>超期自动 QUARANTINED"]
    HS["asset_health_snapshot<br/>6 维健康度评分与趋势"]
  end

  D1 --> D2
  D2 --> FP
  FP -- "是" --> BFS
  BFS --> AH
  AH --> D2
  D1 --> D4
  D4 --> UT
  UT --> PT
  D5 --> D1
  PT --> SLA
  PT --> HS
```

---

## 4. 核心机制详细设计

### 4.1 防线 1：权威分层与正交生命周期状态机

不改动现有 `compile_status`（编译技术状态：`PENDING_COMPILE / ACTIVE_VERIFIED / STALE / CONFLICT_DETECTED`），在其之上叠加两个正交维度：

1. **权威层级 `authority_tier`（决定「谁能当真相源」）**：
   - `1 = CANONICAL`：核心权威规范（如 `BRAND_SPEC`、主 `CHARACTER`、主 `PRODUCT`），编译时作为最高权重事实源。
   - `2 = VERIFIED_DERIVED`：经编译或人工核验的派生资产（普通 `MATERIAL`、`WIKI_CONCEPT`、经晋升的 `AGENT_ARTIFACT`）。
   - `3 = DRAFT_ARTIFACT`：Agent 自动回写产物的默认落点。**处于隔离草稿层**：不进入编译 `peerSummaries`，在默认检索中排在权威层之后并携带草稿标记。
   - `4 = SUPERSEDED_ARCHIVE`：已被 `SUPERSEDES` 替代、或过期归档的历史资产。仅保留审计溯源可读，默认从在线检索与编译上下文剔除。

2. **新鲜度状态 `freshness_status`（决定「当前是否可安全消费」）**：
   - `1 = FRESH`：有效期内、未超复核周期、无未解高危阻断。
   - `2 = DUE_FOR_REVIEW`：到达 `next_review_at` 复核点，或下游多跳波及待人工确认；仍可读但带黄标告警。
   - `3 = EXPIRED`：当前 UTC 时间超过 `valid_until`；默认检索剔除，显式读取时附带过期阻断头。
   - `4 = SUPERSEDED`：存在指向本节点的有效 `SUPERSEDES` 入边；在线检索自动折叠并指向替代新版 `superseded_by_node_id`。
   - `5 = QUARANTINED`：冲突滞留超过 SLA（默认 7 天）或回写校验失败触发隔离；强制退出在线推理与编译参考，直至人工消解。

```mermaid
stateDiagram-v2
  state "FRESH（新鲜有效）" as FRESH
  state "DUE_FOR_REVIEW（待复核）" as DUE_FOR_REVIEW
  state "EXPIRED（已过期）" as EXPIRED
  state "SUPERSEDED（已被新版替代）" as SUPERSEDED
  state "QUARANTINED（已隔离封禁）" as QUARANTINED

  [*] --> FRESH : 入库并编译通过

  FRESH --> DUE_FOR_REVIEW : 到达复核时间（next_review_at）\n或上游变更间接波及
  DUE_FOR_REVIEW --> FRESH : 人工复核确认（Verify）\n刷新 last_verified_at

  FRESH --> EXPIRED : 超过有效期（now > valid_until）
  DUE_FOR_REVIEW --> EXPIRED : 超过有效期（now > valid_until）
  EXPIRED --> FRESH : 延期更新 valid_until\n并重新复核确认

  FRESH --> SUPERSEDED : 新版建立替代边（SUPERSEDES）
  DUE_FOR_REVIEW --> SUPERSEDED : 新版建立替代边（SUPERSEDES）
  EXPIRED --> SUPERSEDED : 新版建立替代边（SUPERSEDES）

  FRESH --> QUARANTINED : 冲突滞留超 SLA（默认 7 天）\n或回写门禁拦截
  DUE_FOR_REVIEW --> QUARANTINED : 冲突滞留超 SLA（默认 7 天）
  QUARANTINED --> FRESH : 解冲突或人工核验解封
  QUARANTINED --> SUPERSEDED : 采纳新版替代并归档
```

---

### 4.2 防线 2：入库、编译与 Agent 回写防污染门禁

#### 1. Agent 回写准入与防回声室规则（`AssetIngestTxService.commitArtifactTx`）

在回写 `AGENT_ARTIFACT` 的本地短事务中，批量查询 `derivedFromSlugs` 对应的上游节点（单条 `IN` SQL），强制执行三条门禁：

- **上游健康门禁**：若任一上游节点处于 `CONFLICT_DETECTED`、`EXPIRED` 或 `QUARANTINED`：
  - 当配置 `anti-rot.writeback.block-on-unhealthy-upstream=true`（推荐默认）时，拒绝直接入库为正常产物，返回明确错误码 `UPSTREAM_UNHEALTHY` 及问题节点列表；
  - 若请求显式声明 `allowQuarantinedDraft=true`，则允许落库但强制设 `authority_tier = DRAFT_ARTIFACT(3)`、`freshness_status = QUARANTINED(5)`，并写入 `STALE_DERIVATION` 类型的 Lint 工单。
- **反循环门禁**：禁止 `CANONICAL` 资产的入库仅引用 `DRAFT_ARTIFACT` 作为上游；`AGENT_ARTIFACT` 之间的 `DERIVED_FROM` 深度超过 2 层时自动标记 `DRAFT_ARTIFACT` 并告警，防止「产物生产物」的递归语义偏移。
- **显式晋升机制**：新增 `POST /api/v1/wiki/nodes/{id}/promote`（需 `WRITE_INGEST` 权限），校验节点自身 `compile_status = ACTIVE_VERIFIED` 且 `freshness_status = FRESH` 且所有 1 跳上游均健康后，将 `authority_tier` 从 `DRAFT_ARTIFACT(3)` 晋升为 `VERIFIED_DERIVED(2)`，同时写入审计日志与失效缓存。

#### 2. 编译 Peer 上下文净化（`OutboxCompileService.compileClaimedEvent`）

构造 `peerSummaries` 时，不再把全租户非 SPACE 节点平权送入 LLM：
- **硬剔除**：`authority_tier >= DRAFT_ARTIFACT(3)`、`freshness_status IN (EXPIRED, SUPERSEDED, QUARANTINED)` 的节点不进入编译上下文。
- **权威排序**：优先加载 `CANONICAL(1)` 节点（特别是同品牌锚点子树下的规范），其次加载 `VERIFIED_DERIVED(2)` 节点，确保有限的上下文窗口全部留给高可信事实。

#### 3. 编译期 Grounding 校验与事实指纹（`CompileGroundingValidator`）

在事务外 LLM 返回 `WikiCompileResult` 后、进入落库事务前执行纯内存确定性校验：
- **锚点一致性检查**：若原文包含标准 HEX 色值（`#[0-9A-Fa-f]{6}`），校验编译出的 `primaryColorHex` 与 `l1Outline` 是否与原文一致，防止幻觉改色；若 LLM 输出的 `edges[].targetSlug` 在租户中不存在，记录 `GROUNDING_WARNING` 并丢弃幻觉边。
- **元数据落盘**：在 `asset_node_content` 持久化 `compiled_raw_id`、`compiled_raw_sha256`、`compiler_model`、`prompt_version`。
- **事实指纹计算**：计算 `fact_fingerprint = SHA256(primary_color_hex + "|" + normalize(l1_outline))`。仅当 `fact_fingerprint` 相对上次编译发生实质变化时，才触发防线 3 的下游级联传播。

---

### 4.3 防线 3：有界多跳血缘传播与限速自愈

```mermaid
flowchart TD
  C["节点 U 完成编译落库"] --> F{"新旧 fact_fingerprint<br/>或冲突状态是否变化？"}
  F -- "否（纯格式微调）" --> END1["不触发级联传播<br/>避免无谓震荡"]
  F -- "是" --> INIT["初始化 BFS 队列<br/>frontier = {U}, hop = 1, visited = {U}"]
  INIT --> LOOP{"frontier 非空<br/>且 hop <= 5<br/>且累计 < 500？"}
  LOOP -- "否" --> APPLY["批量更新下游节点状态为 STALE<br/>批量写入 asset_lint_issue（记录 hop 与 root_cause）"]
  LOOP -- "是" --> Q["单条批量 SQL 查询入边<br/>target_node_id IN (frontier)<br/>AND link_type IN (REFERENCES, DERIVED_FROM)"]
  Q --> FILTER["过滤已访问节点与已归档节点<br/>收集 nextFrontier，hop++"]
  FILTER --> LOOP
  APPLY --> AUTO{"是否开启自动自愈<br/>且下游有 latest_raw_id<br/>且不在冷却窗口内？"}
  AUTO -- "是" --> ENQ["批量插入 Outbox 事件<br/>RECOMPILE_STALE（限速队列）"]
  AUTO -- "否（如无 raw 产物或超限）" --> MAN["保留 STALE / DUE_FOR_REVIEW<br/>等待人工或 Agent 重新生成"]
```

**关键工程细节（严格满足 O(1) SQL 与防风暴）**：
1. **固定上界查询**：最大深度 `max-propagation-hops = 5`，每跳只发 **1 条** `assetWikiLinkMapper.selectIncomingByTargetIds(tenantId, frontierIds, 500)` 批量 SQL，整个多跳发现最多 5 条 SQL，绝无循环单条查库。
2. **环路免疫**：通过 `Set<Long> visited` 去重，即使存在 `A -> B -> C -> A` 的人工循环引用边，也能安全终止。
3. **传播溯源列化**：在 `asset_lint_issue` 新增 `root_cause_node_id` 与 `propagation_hop` 列，控制台和 API 可直接展示「因上游《品牌视觉规范 v2》变更，经 2 跳传导导致本节点陈旧」。
4. **自愈防风暴护栏**：
   - 自动重编仅对 `latest_raw_id > 0` 且当前无 `CONFLICT_DETECTED` 的 `STALE` 节点生效；
   - 单个节点设置冷却时间 `auto-recompile-cooldown-minutes = 30`（检查 `asset_node.last_auto_recompiled_at`），租户级每分钟最大入队配额 `max-auto-recompile-per-minute = 20`，防止高频编辑上游时打爆 LLM 预算。

---

### 4.4 防线 4：消费侧腐化防火墙与异步热度采集

```mermaid
sequenceDiagram
  autonumber
  participant A as 外部 Agent (MCP / REST)
  participant S as AssetSearchService / ProgressiveWikiService
  participant DB as MySQL (asset_node / link)
  participant M as UsageStatBuffer (内存聚合)

  A->>S: search / discover / activate (freshnessPolicy=STRICT_FRESH)
  S->>DB: 批量查可见节点（带 freshness_status & authority_tier）
  DB-->>S: 候选节点集合
  S->>S: 1. 硬过滤 SUPERSEDED / QUARANTINED / EXPIRED<br/>2. 对 STALE(×0.5)、CONFLICT(×0.3)、DRAFT(×0.7) 降权<br/>3. 若命中的节点被替代，附带 supersededByNodeId 重定向提示
  S->>M: 非阻塞递增 nodeId 命中计数（零 DB 写）
  S-->>A: 返回净化结果 + freshnessStatus + authorityTier + governanceWarnings

  Note over M,DB: 后台定时任务每 60 秒批量 Flush 一次
  M->>DB: 批量 UPSERT asset_node_usage_stat (batch<=500)
```

**消费侧策略分级（`freshnessPolicy` 参数，向后兼容默认 `WARN_STALE`）**：
- `STRICT_FRESH`（推荐生产 Agent 默认）：硬过滤 `EXPIRED`、`SUPERSEDED`、`QUARANTINED` 与 `CONFLICT_DETECTED`；`DRAFT_ARTIFACT` 仅在无权威命中时作为兜底返回且显式标注 `[DRAFT]`。
- `WARN_STALE`（兼容旧客户端默认）：硬过滤 `SUPERSEDED` 与 `QUARANTINED`；保留 `STALE` / `DUE_FOR_REVIEW` / `EXPIRED` 但大幅降权，并在响应体强制携带 `freshnessStatus`、`authorityTier`、`staleReason`、`supersededByNodeId`。
- `INCLUDE_ALL`（管理员审计/历史回溯专用）：返回全部状态，按原始相关度排序。

**品牌卡联动防腐（对接 P1 品牌鉴定式召回）**：
- 当品牌锚点下的核心 `BRAND_SPEC` 变为 `SUPERSEDED` 或 `EXPIRED` 时，在 `AssetConflictService` 与 `KnowledgeRotPatrolService` 事务内同步触发品牌卡重建（或标记 `asset_brand_profile` 需刷新），防止 `wiki_identify_asset` 返回过期的色值/要点。

---

### 4.5 防线 5：后台自动化巡检、SLA 隔离与健康度大盘

```mermaid
flowchart LR
  CRON["@Scheduled 定时巡航<br/>默认每 15 分钟 / 每日深度巡检"] --> LOCK["分布式租约抢占<br/>outbox/patrol lease（防多实例重复跑）"]
  LOCK --> PAGE["Keyset 分页扫描租户<br/>asset_node (id > cursor LIMIT 500)<br/>asset_wiki_link (id > cursor LIMIT 1000)"]

  PAGE --> C1["时效检查<br/>valid_until < now -> EXPIRED<br/>next_review_at < now -> DUE_FOR_REVIEW"]
  PAGE --> C2["编译漂移检查<br/>compiled_raw_id != latest_raw_id<br/>prompt_version < active -> COMPILER_DRIFT"]
  PAGE --> C3["结构与冲突 SLA 检查<br/>ORPHAN / BROKEN_LINK<br/>CONFLICT > 7d -> QUARANTINED"]
  PAGE --> C4["僵尸产物回收<br/>DRAFT_ARTIFACT 超 30d 零访问<br/>-> ZOMBIE_ARTIFACT / 自动冷归档"]

  C1 --> BATCH["短事务批量更新状态<br/>+ 批量 upsert asset_lint_issue<br/>+ afterCommit 失效 L0 缓存"]
  C2 --> BATCH
  C3 --> BATCH
  C4 --> BATCH
  BATCH --> SNAP["写入 asset_health_snapshot<br/>计算 0-100 综合健康分"]
```

**巡检核心改进**：
1. **彻底移除 500 节点截断**：`KnowledgeRotPatrolService` 使用 `WHERE tenant_id = ? AND deleted_at = 0 AND id > ? ORDER BY id LIMIT 500` 循环分页，单批处理完释放，内存占用 O(batchSize)。
2. **新增 4 类 Lint 工单枚举（扩展 `LintIssueType`）**：
   - `1 = FACT_CONTRADICTION`（已有）
   - `2 = UPSTREAM_STALE`（已有，新增多跳溯源）
   - `3 = ORPHAN_ASSET`（已有）
   - `4 = BROKEN_LINK`（已有）
   - `5 = EXPIRED_ASSET`（新增：超过 `valid_until`）
   - `6 = REVIEW_OVERDUE`（新增：超过 `next_review_at`）
   - `7 = COMPILER_DRIFT`（新增：编译产物与最新 raw 或编译器版本脱节）
   - `8 = ZOMBIE_ARTIFACT`（新增：长期零访问且未晋升的草稿产物）
3. **综合健康度公式（写入 `asset_health_snapshot`）**：
   - `freshness_rate = fresh_nodes / active_non_space_nodes`
   - `authority_rate = (canonical_nodes + verified_derived_nodes) / active_non_space_nodes`
   - `compiler_sync_rate = synced_nodes / compilable_nodes`
   - `health_score`（0–100）= `round(40 * freshness_rate + 25 * authority_rate + 20 * compiler_sync_rate + 15 * max(0, 1 - open_high_issues / max(1, active_non_space_nodes)))`

---

## 5. 数据模型设计（Flyway `V5__anti_knowledge_rot.sql`）

严格遵循 expand-contract 原则，不修改 V1–V4 历史迁移脚本，所有新增列均 `NOT NULL` 并提供兼容存量数据的默认值。

### 5.1 扩展现有表（Online DDL / 向后兼容）

1. **`asset_node` 新增治理与生命周期列**：

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `authority_tier` | `TINYINT NOT NULL` | `2` | `1:CANONICAL 2:VERIFIED_DERIVED 3:DRAFT_ARTIFACT 4:SUPERSEDED_ARCHIVE`（迁移回填：BRAND_SPEC=1，AGENT_ARTIFACT=3，其余=2） |
| `freshness_status` | `TINYINT NOT NULL` | `1` | `1:FRESH 2:DUE_FOR_REVIEW 3:EXPIRED 4:SUPERSEDED 5:QUARANTINED` |
| `fact_fingerprint` | `CHAR(64) NOT NULL` | `''` | 规范化 L1 + 核心事实的 SHA-256 指纹，用于判断实质变更 |
| `superseded_by_node_id` | `BIGINT NOT NULL` | `0` | 若已被替代，指向最新替代节点 ID（0=未被替代），供消费侧 O(1) 重定向 |
| `valid_from` | `DATETIME(3) NULL` | `NULL` | 生效时间（UTC，NULL 表示立即生效） |
| `valid_until` | `DATETIME(3) NULL` | `NULL` | 失效时间（UTC，NULL 表示长期有效） |
| `review_interval_days` | `INT NOT NULL` | `90` | 定期复核周期（天），0 表示不触发定期复核 |
| `last_verified_at` | `DATETIME(3) NULL` | `NULL` | 最后一次编译通过或人工复核确认时间（UTC） |
| `next_review_at` | `DATETIME(3) NULL` | `NULL` | 下次应复核时间（UTC），用于巡检索引扫描 |
| `last_auto_recompiled_at` | `DATETIME(3) NULL` | `NULL` | 上次自动自愈重编时间（UTC），用于冷却防风暴 |

新增索引：
- `KEY idx_node_tenant_freshness (tenant_id, deleted_at, freshness_status, authority_tier)`
- `KEY idx_node_tenant_expiry (tenant_id, deleted_at, valid_until)`
- `KEY idx_node_tenant_review (tenant_id, deleted_at, next_review_at)`

2. **`asset_node_content` 新增编译溯源列**：

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `compiled_raw_id` | `BIGINT NOT NULL` | `0` | 本次编译对应的 `asset_raw_source.id` |
| `compiled_raw_sha256` | `CHAR(64) NOT NULL` | `''` | 本次编译对应的原文摘要 |
| `compiler_model` | `VARCHAR(64) NOT NULL` | `''` | 实际调用的模型名（如 `deepseek-chat`） |
| `prompt_version` | `INT NOT NULL` | `1` | 编译 Prompt 模板版本，用于批量检测编译器漂移 |

3. **`asset_lint_issue` 新增多跳溯源与 SLA 列**：

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `root_cause_node_id` | `BIGINT NOT NULL` | `0` | 级联腐化的震源节点 ID |
| `propagation_hop` | `TINYINT NOT NULL` | `0` | 传导跳数（0=直接问题，1–5=上游传导跳数） |
| `sla_deadline_at` | `DATETIME(3) NULL` | `NULL` | 告警处理 SLA 截止时间（超期触发自动隔离） |

### 5.2 新增表

1. **`asset_node_usage_stat`（资产访问热度统计表，独立拆表避免污染 `asset_node` 缓存与乐观锁）**：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `node_id` | `BIGINT PRIMARY KEY` | 与 `asset_node.id` 1:1 |
| `tenant_id` | `BIGINT NOT NULL` | 租户隔离 |
| `hit_count_total` | `BIGINT NOT NULL DEFAULT 0` | 累计激活/执行读命中次数 |
| `hit_count_30d` | `INT NOT NULL DEFAULT 0` | 近 30 天滚动命中次数（巡检按日衰减/重算） |
| `last_accessed_at` | `DATETIME(3) NULL` | 最近访问时间（UTC） |
| `updated_at` | `DATETIME(3) NOT NULL` | 最近刷盘时间 |

索引：`KEY idx_usage_tenant_access (tenant_id, last_accessed_at)`

2. **`asset_health_snapshot`（租户知识健康度快照表）**：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `BIGINT PK AUTO_INCREMENT` | 主键 |
| `tenant_id` | `BIGINT NOT NULL` | 租户隔离 |
| `snapshot_type` | `TINYINT NOT NULL` | `1:SCHEDULED_PATROL 2:MANUAL_LINT` |
| `health_score` | `TINYINT NOT NULL` | 0–100 综合健康分 |
| `total_active_nodes` | `INT NOT NULL` | 有效非目录资产总数 |
| `fresh_nodes` | `INT NOT NULL` | `FRESH` 节点数 |
| `stale_nodes` | `INT NOT NULL` | `STALE` 节点数 |
| `conflict_nodes` | `INT NOT NULL` | `CONFLICT_DETECTED` 节点数 |
| `expired_nodes` | `INT NOT NULL` | `EXPIRED` 节点数 |
| `quarantined_nodes` | `INT NOT NULL` | `QUARANTINED` 节点数 |
| `draft_artifact_nodes` | `INT NOT NULL` | 未晋升 `DRAFT_ARTIFACT` 节点数 |
| `compiler_drift_nodes` | `INT NOT NULL` | 编译器/原文脱节节点数 |
| `open_high_issues` | `INT NOT NULL` | 高危未解工单数 |
| `created_at` | `DATETIME(3) NOT NULL` | 快照生成时间（UTC） |

索引：`KEY idx_health_tenant_time (tenant_id, created_at)`

3. **`patrol_lease`（轻量级定时巡检分布式租约表，确保多实例部署不重复扫库）**：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `lease_key` | `VARCHAR(64) PRIMARY KEY` | 如 `knowledge_rot_patrol` |
| `owner_instance` | `VARCHAR(128) NOT NULL` | 持有实例标识 |
| `lease_until` | `DATETIME(3) NOT NULL` | 租约到期时间（UTC） |
| `version` | `INT NOT NULL DEFAULT 1` | 乐观锁 |
| `updated_at` | `DATETIME(3) NOT NULL` | 更新时间 |

---

## 6. 接口、MCP 工具与配置设计

### 6.1 REST API 增量（统一挂在 `/api/v1/wiki`）

| 方法与路径 | 权限要求 | 说明 |
| --- | --- | --- |
| `POST /api/v1/wiki/nodes/{id}/verify` | `WRITE_INGEST` | 人工复核确认：刷新 `last_verified_at` 与 `next_review_at`，可选延长 `valid_until`，将 `DUE_FOR_REVIEW`/`EXPIRED` 恢复为 `FRESH` |
| `POST /api/v1/wiki/nodes/{id}/promote` | `WRITE_INGEST` | 产物晋升：校验自身与 1 跳上游健康后，将 `DRAFT_ARTIFACT` 晋升为 `VERIFIED_DERIVED` |
| `POST /api/v1/wiki/nodes/{id}/lifecycle` | `WRITE_INGEST` | 更新节点时效契约（`validFrom`、`validUntil`、`reviewIntervalDays`、`authorityTier`） |
| `GET /api/v1/wiki/health/overview` | `DISCOVER_L0_L1` | 获取当前租户最新健康分、腐化分布与最近 14 次 `asset_health_snapshot` 趋势 |
| `POST /api/v1/wiki/health/patrol` | `ADMIN_LINT` | 手动立即触发一次全量分页防腐巡检（支持 `dryRun=true` 仅预演不落状态） |
| `POST /api/v1/wiki/health/auto-heal` | `ADMIN_LINT` | 批量将符合条件的 `STALE` / `COMPILER_DRIFT` 节点按配额投递 `RECOMPILE_STALE` 自愈队列 |

已有接口向后兼容增强：
- `POST /api/v1/wiki/assets/search` 与 `POST /api/v1/wiki/query` 增加可选字段 `freshnessPolicy`（默认 `WARN_STALE`）；返回项新增 `authorityTier`、`freshnessStatus`、`supersededByNodeId`、`staleReason`。
- `POST /api/v1/wiki/artifacts/commit` 增加可选字段 `allowQuarantinedDraft`（默认 `false`）。

### 6.2 MCP 工具增量（`/mcp`）

- 新增 `wiki_health_overview`：让 Agent 在大规模生成任务前可先查空间健康度与高危冲突数。
- 新增 `wiki_verify_node`：支持人类授权下的复核确认或产物晋升。
- 现有 `wiki_search_assets`、`wiki_activate_nodes`、`wiki_progressive_query` 透传 `freshnessStatus`、`authorityTier` 与 `supersededByNodeId`，当命中已替代节点时自动提示 Agent 转向新版。

### 6.3 事务边界清单（遵循后端规范第 2 节）

| 链路 | 事务边界 | 事务内操作（全部本地 MySQL） | 事务外操作 |
| --- | --- | --- | --- |
| 编译落库 + 多跳传播 | `applyCompiledResultTx` 短事务 | 乐观锁更新 `asset_node`、`asset_node_content`、替换编译器边、有界 BFS（≤5 条批量读）、批量写 `STALE` 与 `asset_lint_issue`、按配额插入 `RECOMPILE_STALE` outbox | LLM 编译、`CompileGroundingValidator`、`afterCommit` 失效 L0 缓存 |
| Agent 回写门禁 | `commitArtifactTx` 短事务 | 批量查 `derivedFromSlugs` 校验健康度、插入节点与内容、写 `DERIVED_FROM` 边、写幂等表与审计日志 | `afterCommit` 失效 L0 缓存 |
| 定时防腐巡检 | 按单批（500 节点）切分短事务 | 抢占 `patrol_lease`；每批只做本批状态更新与工单 upsert；结束写 `asset_health_snapshot` | 不调用任何 LLM/外部 HTTP；重编统一投递 Outbox 异步消费 |
| 热度统计落盘 | `UsageStatFlushJob` 短事务 | 批量 `INSERT ... ON DUPLICATE KEY UPDATE`（batch≤500） | 在线读路径仅操作 `ConcurrentHashMap<Long, LongAdder>` |

### 6.4 关键配置项（`application.yml`）

```yaml
asset-wiki:
  anti-rot:
    enabled: true
    active-prompt-version: 1
    max-propagation-hops: 5
    max-propagation-nodes: 500
    default-review-interval-days: 90
    conflict-quarantine-sla-days: 7
    zombie-draft-days: 30
    writeback:
      block-on-unhealthy-upstream: true
      default-artifact-tier: 3          # DRAFT_ARTIFACT
    auto-heal:
      enabled: true
      cooldown-minutes: 30
      max-enqueue-per-minute: 20
    patrol:
      enabled: true
      cron: "0 */15 * * * *"            # 每 15 分钟巡航一次
      page-size: 500
      lease-seconds: 300
    usage-stat:
      flush-interval-ms: 60000
```

---

## 7. 代码落点规划

| 模块 | 新增 / 修改文件 | 职责 |
| --- | --- | --- |
| 数据库迁移 | `src/main/resources/db/migration/V5__anti_knowledge_rot.sql` | 扩展 `asset_node` / `asset_node_content` / `asset_lint_issue`，新增 `asset_node_usage_stat`、`asset_health_snapshot`、`patrol_lease` |
| 领域枚举 | `AuthorityTier.java`、`FreshnessStatus.java`、更新 `LintIssueType.java` | 强类型枚举，杜绝魔法数字 |
| 门禁与指纹 | `CompileGroundingValidator.java`、`FactFingerprintUtils.java` | 编译期确定性锚点校验与事实指纹计算 |
| 多跳传播 | `StalePropagationService.java` | 有界 BFS 传播（≤5 跳）与限速自愈入队 |
| 消费防火墙 | 更新 `AssetSearchService.java`、`ProgressiveWikiService.java`、`AssetIngestTxService.java`、`AssetConflictService.java` | 过滤/降权/重定向、回写门禁、解冲突同步维护 `superseded_by_node_id` 与 `freshness_status` |
| 热度与巡检 | `UsageStatBuffer.java`、`KnowledgeRotPatrolService.java`、`AssetHealthService.java` | 异步热度聚合、全量分页巡检、SLA 隔离与健康度快照 |
| 控制器与前端 | 更新 `AssetWikiController.java`、`McpJsonRpcController.java`、`static/index.html` | 暴露新 REST/MCP 接口；控制台新增「知识健康度大盘」与节点复核/晋升操作 |

---

## 8. 分阶段实施路线与验证标准

建议分 3 个阶段推进，每个阶段均可独立通过真实 MySQL 集成测试与 `datasource-proxy` SQL 条数断言：

1. **Phase 1（数据底座 + 写入/编译防污染 + 多跳传播）**：
   - 落地 `V5__anti_knowledge_rot.sql`、权威分层与正交新鲜度状态、回写健康门禁、编译 Peer 净化、事实指纹与 5 跳 BFS 传播。
   - 验收：构造 3 跳依赖链（规范 → 模版 → 瓶标 → 海报），修改规范后 3 跳下游全部准确标 `STALE` 且记录 `propagation_hop`；尝试基于冲突节点回写被拦截；`datasource-proxy` 断言 1 节点与 50 节点 SQL 条数恒定。
2. **Phase 2（消费侧防火墙 + 热度采集 + 人工复核/晋升）**：
   - 落地 `STRICT_FRESH` / `WARN_STALE` 检索过滤降权、`supersededByNodeId` 重定向、`/verify` 与 `/promote` 接口、内存聚合热度落盘。
   - 验收：被 `SUPERSEDES` 替代的 v1 规范默认不再出现在 `assets/search` 与 `progressiveQuery`；未晋升 `DRAFT_ARTIFACT` 不压过 `CANONICAL` 规范。
3. **Phase 3（定时全量分页巡检 + SLA 自动隔离 + 限速自愈 + 健康度大盘）**：
   - 落地 `KnowledgeRotPatrolService`、`patrol_lease`、冲突超 SLA 自动 `QUARANTINED`、`RECOMPILE_STALE` 限速自愈、`asset_health_snapshot` 及控制台健康面板。
   - 验收：模拟 600+ 节点租户验证全量分页无截断；模拟过期时间与 8 天滞留冲突验证自动转 `EXPIRED` / `QUARANTINED`；验证自愈冷却窗口生效且不触发重编风暴。

---

## 9. 待 Review 确认的 3 个关键决策点

在进入编码实施前，请确认以下 3 项策略偏好：

1. **Agent 回写上游不健康时的默认行为**：
   - 推荐默认：直接拒绝并报错 `UPSTREAM_UNHEALTHY`（除非调用方显式传 `allowQuarantinedDraft=true` 落入隔离草稿）。
   - 备选：始终允许写入，但静默落入 `QUARANTINED`。
2. **多跳传播后的自动自愈（`RECOMPILE_STALE`）是否默认开启**：
   - 推荐默认：开启，但受限于冷却时间（30 分钟）与租户配额（20 次/分钟），且仅对有 `latest_raw_id` 的无冲突节点生效。
   - 备选：默认仅标 `STALE` 与生成告警，由管理员在健康面板点击「一键自愈」触发（彻底零意外 Token 消耗）。
3. **在线检索默认策略**：
   - 推荐默认：旧接口保持 `WARN_STALE`（兼容现有控制台演示与旧测试），MCP 新版指引与生产 Agent 调用默认传 `STRICT_FRESH`。
   - 备选：全站默认切为 `STRICT_FRESH`（需同步微调现有部分演示断言）。
