# 品牌资产鉴定式召回完整方案设计

日期：2026-12-17
仓库：`asset-llm-wiki`（AssetWiki OS）
状态：P1 已实现并通过测试（别名鉴定 + scope 搜索）；P2/P3（embedding、Outbox 索引、向量门禁、评测）待实现。实现差异见第 18 节。

## 1. 问题与结论

用户系统在语义解析时会把子元素层级归纳到品牌。品牌数量增长后，不能把品牌下所有资产的 L0 目录注入模型上下文。需要一条「资产鉴定式召回」链路：先用用户/Agent 的指称确定是哪个品牌，只展开命中品牌的少量资产；无法确定时明确弃权，不猜。

当前 AssetWiki OS **没有这条链路**，证据：

| 能力 | 现状 | 证据 |
| --- | --- | --- |
| 品牌实体解析 | 无 | 全仓无 alias / brand resolution 相关实现 |
| 别名表 | 无 | 仅有 `asset_node.slug/title` |
| Embedding | 无 | `pom.xml` 无 embedding 客户端/模型依赖 |
| 向量检索 | 无 | 无向量表、无 ANN、无外部向量库依赖 |
| 检索方式 | 关键词打分 | `ProgressiveWikiService.progressiveQuery` 在最多 200 个可见节点内用 `scoreRelevance` 关键词打分，取 top5 进 L1（`src/main/java/site/jasoncai/assetwiki/service/ProgressiveWikiService.java:305`、`:518`、`:535`） |
| 目录返回 | 整页 L0 | `discoverTree` 返回可见 L0 目录，带 `token_estimate_l0/l1/l2`（`ProgressiveWikiService.java:82`） |
| 渐进层 | 有 | L0/L1/L2、权限树、Outbox 异步编译均已实现 |
| MCP 工具 | 8 个 | `wiki_discover_tree`、`wiki_activate_nodes`、`wiki_execute_read`、`wiki_ingest_raw`、`wiki_progressive_query`、`wiki_run_lint`、`wiki_resolve_conflict`、`wiki_agent_consistency_run`（`src/main/java/site/jasoncai/assetwiki/controller/McpJsonRpcController.java:94`、`:176`） |
| 品牌锚点 | 无 | 仓库种子把品牌放在 SPACE「星河饮品品牌资产空间」，`BRAND_SPEC` 是视觉规范文档，产品与规范是兄弟节点；没有显式品牌表（`src/main/java/site/jasoncai/assetwiki/service/DemoSeedRunner.java:58-60`、`:81-84`、`:99-100`） |

所以本文补充的是在现有 L0/L1/L2 之上的「品牌解析层 + 混合召回层」，不是推倒现有 Wiki。

仓库自身的种子数据说明「品牌 = BRAND_SPEC」在本仓库并不成立：`DemoSeedRunner` 建了根 SPACE「星河饮品品牌资产空间 (Lovart Workspace)」，其下 `BRAND_SPEC` 节点只是《品牌视觉规范 v1》，`PRODUCT` 节点「保密风味配方档案」与规范文档是兄弟。因此本设计用一张显式的 `asset_brand` 表登记品牌锚点（任意节点，通常是 SPACE），不通过 `asset_type` 推断品牌，也不要求生产系统把品牌存成某种文档类型。

## 2. 目标、非目标、反目标

### 目标

1. 支持「指称 → 品牌」的开放集解析：中文/英文、别名、产品名、口语描述都能召回候选品牌。
2. 解析结果只注入 1–3 个品牌卡，不注入全量品牌目录；锁定后只按需加载该品牌下的少量 L0/L1。
3. 长尾品牌（资产很少、没有热度的品牌）也能被召回，不依赖流行度。
4. 不确定时返回多候选或弃权，并给出可继续查询的 scope；绝不能高置信地锁错品牌。
5. 租户隔离与 ACL 前缀预过滤在所有通道生效。
6. 上下文形态对 Prefix KV Cache 友好：不原地改写历史工具结果，不把目录写入系统提示。

### 非目标

- 不改 L0/L1/L2 的编译契约和 Wiki 冲突/治理语义。
- 不做跨租户共享索引。
- 不把 L2 原文或机密 raw 文本做 embedding。
- 不替代 `wiki_progressive_query`，它保留为旧入口兼容。
- v1 不做媒体视觉向量（CLIP/关键帧）、不做自动学习别名。

### 反目标

- 把「业务域」做成固定多级类目树来当召回主键。
- 先按全租户向量召回再按 ACL 过滤。
- 用 LLM 直接分类品牌、没有证据分数和门禁就锁定。
- 为了追求 top-1 准确率强行锁定，导致错锁。
- 把整个品牌子树一次性加载进上下文。

## 3. 约束

来自本机后端规范与仓库现状：

- Java 21、Spring Boot 3.4.3、MyBatis、MySQL、Flyway、Caffeine、datasource-proxy。
- 事务内禁止远程调用；LLM/网络调用放在 Outbox 消费者或 afterCommit。
- 禁止 N+1：在线请求的 SQL 条数不随候选数/结果行数增长；测试用 datasource-proxy 断言。
- 禁止 3 表以上 Join，2 表 Join 受限（驱动表过滤后 ≤1000 行、有索引、EXPLAIN 无全表/临时表/filesort、列明确、有超时）。
- 业务字段不进 JSON 列；仅原始报文、只写 payload、审计快照例外。
- 禁 `SELECT *`、禁无界查询；深分页 keyset；过滤/排序走索引；禁止左模糊。
- 写入幂等、软删除、审计字段、乐观锁；迁移走 expand-contract，不直接改历史 Flyway 文件。
- 现有 `LlmProvider` 只有 `compileAsset` 与 `answerWithContext`（`src/main/java/site/jasoncai/assetwiki/llm/LlmProvider.java:12-14`），没有 embedding 能力；`application.yml` 的 DeepSeek 配置是 chat 模型。
- 现有权限快照按 grant path prefix + perm bit 判定（`src/main/java/site/jasoncai/assetwiki/service/PermissionTreeGuard.java:31`、`:51`、`:70`）；租户与身份来自 `PrincipalContext.AuthPrincipal`（`src/main/java/site/jasoncai/assetwiki/auth/PrincipalContext.java:15`）。

## 4. 方案对比与选择

### 方案 A：固定业务域类目树

按电商、广告、影视等业务域建多级类目，品牌挂在类目下，目录逐层折叠。

问题直接命中用户的判断：

- 品牌是开放集且跨域，一个品牌可能同时服务电商和影视，单一类目挂载会错分。
- 租户目录天然倾斜，某个类目下品牌极多，折叠没有解决长尾与定位。
- 查询通常直接说品牌名，不说类目名；先分类目再找品牌多一跳且易错。
- 类目树需要持续人工维护，租户越多成本越高。

适合做过滤/统计 facet，不适合做召回主键。

### 方案 B：纯 embedding 向量召回

把所有品牌/资产向量化，query 向量 top1 直接当品牌。

问题：

- 品牌专名和别名对通用 embedding 不敏感，中文品牌、英文拼写、口语简称容易漏。
- 长尾品牌只有 1–2 个资产时，品牌语义在向量中稀疏，容易被大品牌挤掉。
- 向量分数在不同模型/租户间不可直接比较，没有门禁就会错锁。
- 新增品牌要等索引重建，冷启动差。

适合做语义补充通道，不适合单独做鉴定。

### 方案 C（选择）：品牌实体解析 + 多通道召回 + 门禁

在现有 Wiki 上增加一层品牌解析：

```
指称(query)
   │
   ├─ 规范化 / 别名扫描 / (可选)向量化
   │
   ├─ 通道 1：别名/title/slug 精确匹配（强信号）
   ├─ 通道 2：品牌卡向量 ANN（语义信号）
   ├─ 通道 3：资产级向量聚合到品牌（长尾信号）
   │   └─ 全部在租户 + ACL 前缀预过滤之后
   │
   ├─ RRF 融合 + 原始分数门禁
   │
   ├─ LOCKED    → 1 个品牌卡 + scope；再按需搜品牌内资产
   ├─ AMBIGUOUS → 2–3 个候选卡，让 Agent/用户选
   └─ UNRESOLVED→ 降级租户级混合检索或反问，不锁定
```

为什么选 C：

- 别名通道处理专名/简称，向量通道处理口语描述，资产级向量处理「品牌小、只在产品名里出现」的长尾。
- 门禁用原始分数（别名权重、cosine、margin），不靠 RRF 分数拍脑袋；不确定就弃权。
- 品牌卡只有几十 token，锁定后只展开命中品牌，满足上下文预算。
- 复用现有权限树、Outbox、L0/L1；新增都是独立表和独立服务，可灰度。

```mermaid
flowchart LR
  subgraph online["在线解析层：请求线程"]
    ID["wiki_identify_asset<br/>规范化、通道召回、门禁"]
    AL["AliasNormalizer<br/>别名 probe"]
    ACL["PermissionTreeGuard<br/>租户与 ACL 前缀"]
    SR["wiki_search_assets<br/>scope 与 tokenBudget"]
  end
  subgraph offline["离线索引层：Outbox 消费者"]
    EV["INDEX_ASSET 事件"]
    CB["BrandCardBuilder"]
    EP["EmbeddingProvider"]
    VI["VectorIndex<br/>先 ACL 过滤再 topK"]
    RI["reindex 存量回填"]
  end
  subgraph store["存储（V4）"]
    T1["asset_brand / asset_brand_profile"]
    T2["asset_alias"]
    T3["asset_embedding"]
    T4["asset_resolution_log / candidate"]
  end
  base["现有 AssetWiki：asset_node、L0/L1/L2、asset_acl、Outbox"]

  ID --> AL
  ID --> ACL
  AL --> T2
  T2 --> AL
  ACL --> base
  ID --> SR
  SR --> base
  EV --> CB
  EV --> EP
  EP --> VI
  CB --> T1
  EP --> T3
  VI --> T3
  RI --> EV
  T1 --> ID
  ID --> T4
```

离线索引与在线解析通过 V4 表交接：请求线程只读品牌、别名和品牌卡，向量消费者在事务外调用 embedding 后写派生表。

## 5. 类目与层级到底怎么构造

把「类目」拆成两层，回答用户的核心疑问：

### 5.1 固定 facet：只做过滤和排序

用现有字段，不新增人工类目树：

- `asset_type`（已有：SPACE/BRAND_SPEC/CHARACTER/PRODUCT/MATERIAL/WIKI_CONCEPT/AGENT_ARTIFACT）。
- `compile_status`、`primary_color_hex` 等已有事实。
- 若以后有 modality / business_domain，也作为可选 facet；没有就不造。

facet 不负责「找到品牌」，只负责在候选结果上收窄，例如「只找产品档案」。

### 5.2 动态品牌层：类目就是品牌锚点

品牌类目不是人工业务域，而是数据里的品牌锚点：

- 用 `asset_brand` 表显式登记品牌锚点：`node_id` 指向承载品牌的那个节点（当前仓库是根 SPACE「星河饮品品牌资产空间」，也可以是 `BRAND_SPEC` 节点或任何子树容器）；子牌是另一个 `asset_brand` 行，`parent_brand_node_id` 指向父品牌锚点。
- 一个节点的品牌归属 = 沿 `materialized_path` 向上找到的最近品牌锚点；资产属于它最近的锚点，因此子牌覆盖父牌。没有锚点的资产不解析到任何品牌，只在租户级兜底搜索里出现。
- 注册品牌锚点时给出 `canonical_name` 与手动别名；`title`、`slug`、`canonical_name` 自动生成 SEED 别名。当前种子里的「星河」不会从空间标题自动切出，demo seed 需要显式登记品牌锚点「星河饮品」，并给出手动别名「星河」「XINGHE」。
- 每个品牌物化三类索引：品牌卡（≤ 卡预算）、别名、向量；它们就是「类目描述」。
- 品牌下资产很多时（阈值可配，建议 >200）才在检索时用资产向量做子聚类，簇数按 `ceil(n/50)` 估算并封顶；簇名取 top 关键词或 LLM 命名，不持久化为分类树。子聚类只影响展示分组，不影响品牌解析。

这样租户倾斜不会把某一级撑爆，因为目录是按需检索，不是一次性展开。

别名/向量的构造见第 6、7 节。

```mermaid
flowchart TD
  WS["星河饮品品牌资产空间<br/>工作区：不是品牌锚点"] --> B1["asset_brand：星河饮品<br/>品牌锚点"]
  B1 --> B2["asset_brand：星河气泡水<br/>子牌锚点，覆盖父牌"]
  B1 --> D1["BRAND_SPEC：视觉规范 v1"]
  B1 --> D2["PRODUCT：保密配方档案"]
  B2 --> P1["产品档案：夏季瓶标"]
  classDef anchor fill:#e8f1f8,stroke:#4f7798,stroke-width:1.5px;
  class B1,B2 anchor;
```

固定业务域 facet 只负责过滤；品牌锚点沿 `materialized_path` 判定归属，构成动态类目层。

## 6. 数据模型

新增 Flyway V4（expand-contract，不改 V1–V3）：

### 6.1 `asset_brand` 品牌锚点

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `node_id` | BIGINT PK | 承载品牌的节点（当前仓库是 SPACE），与 `asset_node.id` 同租户 |
| `tenant_id` | BIGINT | 租户隔离 |
| `canonical_name` | VARCHAR(128) | 品牌标准名，展示与查询规范化用 |
| `parent_brand_node_id` | BIGINT | 父品牌锚点；0=顶层。子牌覆盖父牌，用于「子牌资产归到子牌」 |
| `normalized_name` | VARCHAR(128) | `canonical_name` 规范化键，注册时写，供精确匹配 |
| `source` | TINYINT | 1=MANUAL，2=IMPORTED，3=DEMO |
| `status` | TINYINT | 1=ACTIVE，2=PAUSED（暂停解析，保留数据） |
| `version` | INT | 乐观锁 |
| `deleted_at` | BIGINT | 0 或 epoch millis |
| `created_by`/`updated_by` | VARCHAR(64) | 审计 |
| `created_at`/`updated_at` | DATETIME(3) | UTC |

约束与校验：

- `UNIQUE KEY uk_brand_node (tenant_id, node_id, deleted_at)`；`KEY idx_brand_parent (tenant_id, parent_brand_node_id, deleted_at)`；`KEY idx_brand_name (tenant_id, normalized_name, deleted_at)`。
- 注册时校验节点存在、未删除、属于当前租户；父品牌必须是已存在的锚点且不是自身后代（提交父节点链，服务端判环）；一个节点同时只能有一个 ACTIVE 锚点。
- 节点类型不限，通常为 SPACE，也允许已有系统把 `BRAND_SPEC` 当锚点。不复制、不移动树。节点软删除时，同一事务或索引事件里将该锚点软删除，其下资产回到父锚点或无品牌。
- `asset_brand` 是本仓库新增的「品牌实体」边界；生产系统已有的品牌主数据可以通过 `node_id` + 名称 + 父牌 + 别名导入，不要求生产改树。

### 6.2 `asset_brand_profile` 品牌卡

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `node_id` | BIGINT PK | 与品牌锚点 1:1 |
| `tenant_id` | BIGINT | 租户隔离 |
| `card_text` | VARCHAR(1024) | 品牌卡正文，builder 保证不超过 `brand-card-token-budget`（默认约 90 token） |
| `card_token_estimate` | INT | 估算 token |
| `source_hash` | CHAR(64) | 卡源材料 hash，未变化则不重建 |
| `embedding_model` | VARCHAR(64) | 构建品牌卡向量时使用的模型 |
| `embedding_dim` | INT | 维度 |
| `embedded_hash` | CHAR(64) | 向量输入文本 hash；或存 `asset_embedding.content_hash` |
| `profile_version` | INT | 品牌卡版本 |
| `created_by`/`updated_by` | VARCHAR(64) | system/llm/manual |
| `version` | INT | 乐观锁 |
| `deleted_at` | BIGINT | 0 或 epoch millis |
| `created_at`/`updated_at` | DATETIME(3) | UTC |

品牌卡内容固定顺序，避免无意义差异导致 rebuilding：

```
[品牌] 星河饮品
[别名] 星河、XINGHE
[说明] （锚点 L0，截断）
[要点] （锚点下最近的 BRAND_SPEC 文档 L1 的前 2 条要点，截断）
```

最后一行可缺失，缺省时不占位。对当前仓库种子，锚点是根 SPACE、L0 只有「[空间目录] 星河饮品品牌资产空间」，`[要点]` 从子文档《品牌视觉规范 v1》的 L1 提取「深海星蓝 #0044CC」「思源黑体 Bold」等；没有 BRAND_SPEC 后代时退回取最近资产标题（最多 3 个，只取 title）。不含 time、不含随机 ID、不含 L2 原文、不含用户 query。

### 6.3 `asset_alias` 别名

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | BIGINT PK | 自增 |
| `tenant_id` | BIGINT | 租户 |
| `node_id` | BIGINT | 目标节点；v1 指向品牌锚点，也允许资产别名用于搜索 |
| `target_kind` | TINYINT | 1=BRAND，2=ASSET；别名字典可按需过滤 |
| `normalized_alias` | VARCHAR(128) | 规范化后匹配键 |
| `display_alias` | VARCHAR(128) | 展示原文 |
| `alias_type` | TINYINT | 1=MANUAL，2=SEED(canonical_name/title/slug)，3=LLM（v1 不生成），4=MINED（v1 不生成） |
| `weight` | DECIMAL(4,2) | 该类型默认权重，可按别名调整 |
| `status` | TINYINT | 1=ACTIVE，2=PENDING_REVIEW，3=REJECTED |
| `source_log_id` | BIGINT | 可选，别名候选来源日志 |
| `version` | INT | 乐观锁 |
| `deleted_at` | BIGINT | 软删除 |
| `created_by`/`updated_by` | VARCHAR | 审计 |
| `created_at`/`updated_at` | DATETIME(3) | UTC |

索引：

- `UNIQUE KEY uk_alias (tenant_id, node_id, target_kind, normalized_alias, deleted_at)`。
- `KEY idx_tenant_alias (tenant_id, normalized_alias, deleted_at, status)`。
- `KEY idx_tenant_node (tenant_id, node_id, target_kind, deleted_at)`。

同一 normalized_alias 可被多个品牌拥有（代码里出现同名），匹配后自然进入 AMBIGUOUS，不设全局唯一。

规范化规则（`AliasNormalizer`，只影响匹配键，不改展示）：

1. Unicode NFKC，转小写；
2. 去首尾空白，连续空白折叠为一个空格；
3. 去掉常见标点/连字符变体（`-` `_` `.` `/` `·`）与中英文括号中的纯注释；
4. 全角半角统一；
5. 空串或只含停用词（品牌、公司、集团、官方、studio 等）的别名丢弃，最少长度 2（单字品牌只允许 title 全等匹配）；
6. 保留 slug 及 slug 的连字符/空格两种变体。

### 6.4 `asset_embedding` 向量与 hash（存在 MySQL 的派生数据）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | BIGINT PK | 自增 |
| `tenant_id` | BIGINT | 租户 |
| `node_id` | BIGINT | 品牌或资产节点 |
| `embedding_kind` | TINYINT | 1=BRAND_CARD，2=ASSET_L1 |
| `embedding_model` | VARCHAR(64) | 模型名 |
| `embedding_dim` | INT | 维度 |
| `vector` | BLOB | float32 little-endian，长度 = dim*4；仅派生数据，不是业务 JSON |
| `content_hash` | CHAR(64) | 向量输入文本 hash |
| `index_version` | INT | 构建版本，用于排查与重建 |
| `created_at`/`updated_at` | DATETIME(3) | UTC |

唯一键 `(tenant_id, node_id, embedding_kind, embedding_model)`。查询只批量读、不在线扫描全表。

### 6.5 `asset_resolution_log` 与 `asset_resolution_candidate`

审计/评测用，异步批量写，不阻塞请求：

`asset_resolution_log`：

- `id`、`tenant_id`、`principal_key`、`session_hint`（可空）、`query_hash CHAR(64)`、`query_excerpt VARCHAR(255)`（可配置关闭/脱敏）、`result_mode`（1=LOCKED，2=AMBIGUOUS，3=UNRESOLVED，4=FALLBACK）、`resolved_node_id`（0=无）、`top_score DECIMAL(6,5)`、`score_margin DECIMAL(6,5)`、`embedding_provider`、`embedding_model`、`latency_ms`、`created_at`。
- 索引 `(tenant_id, created_at)`、`(tenant_id, resolved_node_id, created_at)`，用于清理与评测。

`asset_resolution_candidate`：`log_id`、`node_id`、`rank`、`cosine_score`、`rrf_score`、`alias_hit TINYINT`、`asset_hit TINYINT`、`created_at`；每个日志最多写 top5，异步 worker 批量插入。

不存完整候选 JSON；候选字段显式列化。query 原文是否落库由配置 `resolve.log-query-text` 控制，默认只存 hash + 脱敏摘要。

### 6.6 索引版本与状态（可选）

如需要多实例一致，加 `asset_index_meta(tenant_id, embedding_kind, active_model, epoch, updated_at)`；v1 单实例可用内存 epoch + 定时重载，不强制建表。

## 7. 索引构建链路（离线）

### 7.1 事件与触发点

复用 Outbox，新增事件类型 `INDEX_ASSET`（常量字符串），与现有 `COMPILE_ASSET` 共用一个 outbox 表：

1. `AssetIngestTxService` 在编译成功的短事务里插入 `COMPILE_ASSET`（已有语义，`src/main/java/site/jasoncai/assetwiki/service/AssetIngestTxService.java:233`、`:312`）。
2. 编译事务提交时**在同一个本地事务内**插入 `INDEX_ASSET`，`aggregate_id = node_id`，`payload_ref_id = node_id`；这不需要远程调用，符合事务红线。
3. `OutboxCompileService` 按 `event_type` 分派：`COMPILE_ASSET` 走原链路（`OutboxCompileService.compileClaimedEvent`，`src/main/java/site/jasoncai/assetwiki/service/OutboxCompileService.java:267`），`INDEX_ASSET` 走新的 `OutboxIndexService`。
4. 新增 `recompileNode`、品牌锚点注册/更新/停用、手动 reindex 接口时，同样插入 `INDEX_ASSET`；品牌锚点变化时还要插入其父品牌的 `INDEX_ASSET`。

也可以选择编译事务提交后用 afterCommit 触发，但 Outbox 已有轮询、重试、失败标记，优先复用 Outbox。

### 7.2 `INDEX_ASSET` 消费者步骤

1. 读取节点、内容、权限上下文无关；这里只做索引，不做用户请求。
2. 确定节点身份：
   - 若节点是 `asset_brand` 的锚点：构造品牌卡（`BrandCardBuilder`），生成 `canonical_name`、`title`、`slug` 的 SEED 别名与手动别名，生成品牌卡向量。锚点自身不是资产，不建资产向量。
   - 若不是锚点：沿 `materialized_path` 找最近的品牌锚点（一次带路径前缀的批量查询，或维护的路径到锚点视图），生成资产向量；找不到锚点的节点仍建向量，标记 `brand_node_id=0`，只用于租户级搜索。
   - SPACE 若不是锚点：只作为目录中间层，不建品牌卡；其下节点仍可能属于某个祖先锚点。
3. 调用 `EmbeddingProvider.embed(List<String>)`（批量、远程）——**必须在事务外**。
4. 短事务 upsert `asset_brand_profile`、`asset_alias`、`asset_embedding`，同步写 `asset_wiki_log`；afterCommit 失效本租户向量索引缓存。
5. 失败通过 Outbox 重试（沿用 `max-retries`）；重试耗尽写 `asset_lint_issue`（类型建议新增 `INDEX_BUILD_FAILED`）并记录指标。索引失败不影响资产 L0/L1 可读。

### 7.3 品牌卡构造（v1 确定性）

`BrandCardBuilder`：

- 输入：品牌锚点节点的 title/slug/l0_summary、手动别名；锚点下按路径前缀限定的两类材料：最近的 `BRAND_SPEC` 后代（最多 1 个，取 L1 要点前 2 条）；若没有，取最近的普通后代标题（最多 3 个）。全部有 LIMIT，查询条数固定。
- 按第 6.2 节固定模板拼接、截断到 `brand-card-token-budget`；同一输入输出稳定。不需要 LLM，也不调用远程。
- v1 不生成 LLM 别名，也不调用 LLM 生成品牌卡；LLM 品牌卡/别名提取放到 P4，且要二次截断、模板校验、失败降级。
- 每次构建记录 `source_hash`；源材料没变就跳过重写。

### 7.4 资产级向量

- 文本：`title + slug + l0_summary + l1_outline`，截断到 `asset-embedding-max-tokens`（默认 512 token）；不放 L2、不放 raw。
- 品牌归属：最近的品牌锚点（不含锚点自身）；找不到锚点的资产仍建向量，但不参与品牌聚合，只用于租户级搜索兜底。
- 长尾品牌只要有一个资产，该资产向量就参与聚合。找不到品牌也在结果中带 `materialized_path`。

### 7.5 增量、删除、模型切换

- 内容 hash 未变跳过 embedding，避免重复计费。
- 节点软删除：同一事务内软删除其 alias、品牌卡、embedding 行（或标记 deleted_at），outbox 事件触发索引删除；查询侧再按 `asset_node.deleted_at=0` 过滤，形成双保险。
- 子资产变化：触发该资产的 `INDEX_ASSET`；同一批事务里若该资产是品牌卡材料里的 BRAND_SPEC 子文档或其标题进入卡，则同时触发最近锚点的 `INDEX_ASSET`（每个事件最多一个父锚点，不递归到所有祖先，父牌的卡只依赖直接材料）；消费者按 `source_hash` 判断是否真的需要重建。子资产不在卡材料内时只影响资产向量。
- 模型切换：记录 `embedding_model`；切换后需要全量重建，重建完成前旧模型索引仍可查但要标记 degraded，不能混用不同模型向量。v1 只支持单 active model，重建通过管理命令触发。

### 7.6 存量回填

上线已有租户时，`INDEX_ASSET` 只会覆盖新编译/新变化的节点，必须有一次显式回填：

1. 先完成 V4 迁移与代码上线，再登记/导入品牌锚点与别名（顺序：锚点先于回填，否则资产找不到品牌归属）。
2. 管理命令 `reindex`（REST/CLI 二选一实现）：按 `asset_node` 的 `id` keyset 分页（每页 500）扫描未删除节点，过滤 `compile_status` 为成功的节点，为每批节点插入 `INDEX_ASSET` outbox 事件；对品牌锚点也插入事件以建卡。事件带幂等键（租户 + node_id + node.version），重复执行不重复计费。
3. 分批推进，不阻塞在线读写；观察 outbox backlog 与 embedding 费用，回填期间 identify 对未索引品牌退化为别名通道。
4. 回填完成后抽样核对品牌数、资产向量数、别名数与失败行；再打开向量锁定规则（门禁默认关闭）。
5. 初始化锚点：生产已有品牌主数据可用批量导入（CSV：`node_id, canonical_name, parent_node_id, aliases`），导入前 dry-run 校验节点存在与父子环；若暂时没有锚点，identify 不返回 LOCKED，只能走租户级兜底。

## 8. 查询与召回链路（在线）

### 8.1 工具入口

新增两个 MCP 工具，REST 对应提供：

1. `wiki_identify_asset`
   - 输入：`query`（必填，≤256 字符）、可选 `hintAssetType`、可选 `scope`（限定租户/某品牌子树内）、可选 `topK`（默认 3，上限 5）。
   - 输出：`resolution`（LOCKED/AMBIGUOUS/UNRESOLVED）、`scope`、`canonicalName`、`card`（≤卡预算）、`confidence`、`evidence`、`candidates`（最多 3，每个含名称、路径、卡、分数、命中通道）、`next`（建议的下一步调用）。
2. `wiki_search_assets`
   - 输入：`query`（必填）、`scope`（`asset://tenant` 或 `asset://brand/{nodeId}` 或 `asset://node/{nodeId}`，必填；从 identify 的返回原样回传）、`tokenBudget`（默认 800，上限 1500）、`limit`（默认 5，上限 10）、可选 `includeL1`（默认 true）。
   - 输出：`items`（nodeId、title、slug、path、assetType、l0/l1 文本、score、matchChannel、tokenEstimate）、`usedTokens`、`truncated`、`scope`。

`wiki_discover_tree` 增加可选 `scope` 与 `tokenBudget`，默认行为兼容旧调用；新 Agent 指引要求带 scope 调用。`wiki_progressive_query` 保留为旧入口，内部可以调用新解析层，但不强制改签名。

### 8.2 指称解析步骤

输入 `query`：

1. **规范化**：NFKC、小写、去首尾空白、保留中英文数字和必要的连字符变体。
2. **别名/字面通道**：
   - 用 `AliasNormalizer.probes` 扫描 query 中所有可能的别名片段（2–8 字连续子串、长度至少 2 的词项、不超过 128 字的整体，最多 400 个 probe），一条固定 SQL 批量查 `asset_alias`（`tenant_id + normalized_alias IN + status=ACTIVE + deleted_at=0`），同时查同名的 title/slug 种子别名。
   - 按 `alias_type` 权重（MANUAL=1.0；SEED 标准名 0.95、title 0.90、slug 0.75；LLM=0.6、MINED=0.8）和匹配长度排序，命中即记为 `aliasHit`。
   - 别名表的 SQL 条数与 `IN` 的值个数是常量上界，不随最终候选数增长。
3. **ACL 预过滤**：
   - 用 `PermissionTreeGuard.loadSnapshot(principal)` 得到授权路径前缀（已有能力）。
   - 别名候选通过批量节点查询后，用 `GrantSnapshot.canAccess(node, DISCOVER_L0_L1)` 过滤；未授权节点既不能出现在候选，也不能在 evidence 中暴露标题。
4. **向量通道（可选，取决于 embedding provider 可用）**：
   - query 向量化一次，`EmbeddingProvider.embed([normalizedQuery])`，超时 `query-embedding-timeout-ms`（默认 400ms）；失败则跳过向量通道，只留别名/字面。
   - **品牌卡通道**：在租户 `BRAND_CARD` 索引中检索，`topK=30`；查询请求必须带 `allowedPathPrefixes`（或等价 ACL 过滤器），索引适配器**先按前缀/权限过滤，再算 topK**；禁止先全局 topK 再过滤。
   - **资产通道**：在租户 `ASSET_L1` 索引中检索，`topK=100`，同样预过滤；索引项在构建时带上 `brandNodeId`，命中的资产直接映射到最近品牌锚点；别名/关键词通道命中的资产批量取 `materialized_path`，与同租户锚点前缀表做最长前缀匹配（一条批量查询 + 内存匹配，不逐条查）。每个品牌取 top3 资产分数聚合：`assetVec = 0.6*max + 0.4*mean(top3)`，并记 `assetHit`。
   - 品牌卡向量和资产向量的结果以 nodeId 归并，同一品牌多次命中只保留最高分和命中来源。
5. **融合**：
   - 对每个品牌计算 `rrf = Σ_c w_c / (60 + rank_c)`，`rank_c` 是该品牌在通道 c 中的排名（无命中不加）；`w` 初始全 1.0，别名通道可配置更高。
   - RRF 只用于排序，不用于门禁。
6. **门禁**（用原始分数）：
   - 令 `a` = 最高别名权重（无命中 0），`v` = 品牌卡 top1 cosine，`av` = 资产聚合分，`m` = 最高与次高候选的分数差（按融合后的主分数或向量 cosine，规则写死在服务里并配参数）。
   - 规则 1（P1 已实现）：按品牌去重且别名命中权重下限 0.75；唯一候选直接 LOCKED；多候选时，MANUAL 全等且 weight ≥ 0.99、与前二差 ≥ 0.30 → LOCKED。唯一候选不计算 margin，因此同名/重叠别名必须全部登记，避免错锁。
   - 规则 2：`v >= lock-cosine` 且 `m >= lock-margin`，且（`av >= 0.5` 或别名有命中）→ LOCKED（MEDIUM/HIGH）。
   - 规则 3：最高候选 `top1 >= low-cosine` 且（不满足锁定，或 `top1 - top2 < lock-margin`）→ AMBIGUOUS，返回 top 2–3 候选卡。
   - 规则 4：`top1 < low-cosine` 或向量通道不可用且无别名命中 → UNRESOLVED。
   - 阈值（`lock-cosine`、`low-cosine`、`lock-margin`）必须用评测集按 embedding 模型校准；文档中的数字只是占位，不是拍脑袋上线的值。没有校准前，以别名规则为准，向量规则默认关闭。
   - 置信度只用于展示/日志，不用于绕过门禁。
7. **响应**：
   - LOCKED：返回 1 个品牌卡 + `scope=asset://brand/{nodeId}` + 证据（命中的别名、分数、来源）；**不返回该品牌资产列表**，由 Agent 下一步调用 search/discover。
   - AMBIGUOUS：返回 2–3 个候选卡，每个最多 `candidate-card-token-budget`，附 `why`（别名命中/向量分）；`scope` 为空；`next=confirm_one_of_candidates`。
   - UNRESOLVED：不猜；`next` 给两个选项：带 `scope=asset://tenant` 调 `wiki_search_assets` 做跨品牌兜底，或向用户澄清。
8. **日志**：请求线程只做内存结果；日志写异步有界队列，worker 批量插入日志与候选，队列满丢弃并记指标（不能影响请求）。

```mermaid
sequenceDiagram
  autonumber
  participant A as Agent
  participant I as wiki_identify_asset
  participant AL as 别名通道
  participant V as 向量通道（P2）
  participant G as 门禁
  participant S as wiki_search_assets
  A->>I: query、hintAssetType、scope、topK
  I->>AL: 规范化 query，批量查别名（先租户过滤）
  AL-->>I: 命中别名与 alias_type 权重
  opt 配置了 embedding
    I->>V: query 向量化，ACL 预过滤后检索
    V-->>I: topK 与 cosine
  end
  I->>G: 候选合并，原始分数过门禁
  G-->>I: LOCKED / AMBIGUOUS / UNRESOLVED
  I-->>A: LOCKED：品牌卡与 scope
  A->>S: query、scope、tokenBudget
  S-->>A: items、usedTokens、truncated
```

```mermaid
flowchart TD
  Q["指称 query"] --> N["规范化，生成别名 probe"]
  N --> H{"别名命中？"}
  H -- "否" --> U["UNRESOLVED<br/>next：租户级检索或澄清"]
  H -- "是" --> C["租户与 ACL 过滤，按品牌去重"]
  C --> O{"候选只剩一个品牌（权重≥0.75）？"}
  O -- "是" --> L["LOCKED<br/>品牌卡 + asset://brand/{id}"]
  O -- "否" --> M{"MANUAL 全等 weight≥0.99<br/>且分差≥0.30？"}
  M -- "是" --> L
  M -- "否" --> A["AMBIGUOUS<br/>返回 2–3 张候选卡"]
```

P1 只实现别名门禁；P2 的向量门禁必须在原始分数上判断，并用评测集校准阈值，校准前不参与锁定。

### 8.3 锁定后的搜索链路

`wiki_search_assets(scope=brand)`：

1. 校验 scope 语法与归属：scope 中的 nodeId 必须属于当前认证租户，且节点未被删除；否则 403/404，不泄漏节点是否存在。
2. 解析子树可见路径前缀集合：scope 路径与 GrantSnapshot 授权前缀求交，得到 `allowedPrefixes`。
3. 候选生成：
   - 资产向量通道：在 scope 子树内 topK=50，预过滤 ACL；小于 200 个资产的子树可额外做一次关键词扫（bounded 查询）补齐。
   - 别名/字面通道：在 scope 子树内匹配资产名、产品名、slug。
   - 合并去重、按分数排序，取前 `limit` 个。
4. 批量取 L0/L1：一条批量 SQL（`node_id IN`），按 `tokenBudget` 截断；绝不自动取 L2。
5. 返回 items + `usedTokens` + `truncated`；`truncated=true` 时给 `next` 提示缩小 query 或提高预算。
6. L2 仍走 `wiki_execute_read`，需要 `READ_L2_RAW` 权限。

`scope=asset://tenant` 时按同样逻辑跨品牌搜索结果，但每条结果必须带品牌路径（`brandPath`）以保证可解释；默认返回更少条数（3–5 条），并受更小 tokenBudget 约束。

### 8.4 降级与边界

| 情况 | 行为 |
| --- | --- |
| 租户可见 L0 总量 ≤ `direct-catalog-token-budget`（默认 1200） | 跳过解析，`discoverTree` 可直接返回目录；只对小规模租户生效 |
| 无 embedding 配置/失败 | 别名 + 字面通道；无候选则 UNRESOLVED，不伪造向量分 |
| 别名候选为空、向量通道未命中 | UNRESOLVED；可选租户级混合检索，返回 top 20–30 资产缩成 3–5 张卡（带品牌路径） |
| 品牌刚创建、索引未就绪 | 别名/字面立即可用；向量跳过，不阻塞 |
| 节点没有品牌锚点 | 不进入品牌解析；资产仍可被 `scope=asset://tenant` 的关键词/向量搜索搜到；identify 不返回 LOCKED |
| 向量索引超过内存上限或向量库不可用 | 该租户降级为别名/关键词，记录指标；不失败请求 |
| 候选来自快照但之后被删除 | 查询时用 `asset_node.deleted_at=0` 二次校验，失效则移除 |
| scope 与租户不匹配 | 拒绝，不能用来越权探测 |

## 9. 上下文与 Token 设计

### 9.1 每次调用的预算

| 输出 | 上限（默认） | 说明 |
| --- | --- | --- |
| 品牌卡 | 90 token | 固定模板，无时间、无随机字段 |
| identify LOCKED 响应 | 300 token | 卡 + scope + evidence |
| identify AMBIGUOUS 响应 | 350 token | 最多 3 个候选卡，单卡可再截断 |
| identify UNRESOLVED 响应 | 200 token | 不含目录 |
| search 响应 | `tokenBudget`（默认 600，上限 1500） | 超预算截断并标 `truncated` |
| discover scope 响应 | `tokenBudget`（默认 800，上限 1500） | keyset 分页，不一次拉全 |

对比：1000 个品牌 × 10 token L0 = 约 10k token；解析链路典型 `identify(约 150) + search(5×40 + 卡 60) ≈ 400–600 token`。这是设计目标，评测时实测。

### 9.2 Prefix KV Cache 约束

- 工具返回只追加到当轮 Tool Result；不修改之前的系统提示、Block3 历史或旧工具结果。
- 品牌卡不包含 `updated_at`、请求 ID、随机数；同一输入下卡片文本稳定。
- `scope`、解析结果、候选卡都只出现在工具返回，不写进系统提示，Agent 自己在后续调用中带上。
- 目录变更通过查询表达（`scope` watch/`delta`）而不是首轮冻结目录；v1 不做控制面目录订阅。
- 会话内粘性：v1 服务端无状态，由调用方保留上次 `scope`。Agent 遇到新品牌指称时重新 `wiki_identify_asset`；当前 scope 内搜索无结果时，要显式回到 `asset://tenant` 再搜，不能偷偷扩大范围。
- 可选二阶段：会话级 `conversationId` 缓存上次 scope，但必须支持显式重新解析，避免跨话题错误粘性；v1 不做。

## 10. Embedding 与向量索引设计

### 10.1 EmbeddingProvider 抽象

新增接口（独立于 `LlmProvider`，避免把 chat 模型和 embedding 混为一谈）：

```java
public interface EmbeddingProvider {
    String providerCode();
    String model();
    int dimension();
    boolean isAvailable();
    List<float[]> embed(List<String> texts); // 批量，L2 归一化
}
```

实现：

- `HashEmbeddingProvider`：字符 n-gram 哈希到固定维度、L2 归一化，确定性强；**只用于本地开发/测试跑通链路，语义质量不作为线上方案**。默认 `asset-wiki.embedding.provider=hash` 当未配置时，保证无密钥可演示。
- `OpenAiCompatibleEmbeddingProvider`：配置 `base-url`、`api-key`、`model`、`dim`、`timeout-ms`、`batch-size`，POST `/v1/embeddings` 风格的兼容端点。仓库当前 DeepSeek 配置只有 chat 接口；接入前需要用户确定实际 embedding 服务（OpenAI 兼容网关或自托管 BGE-M3 等），不能假设 DeepSeek 提供 embedding。

配置骨架：

```yaml
asset-wiki:
  embedding:
    provider: ${EMBEDDING_PROVIDER:hash}
    model: ${EMBEDDING_MODEL:hash-ngram-256}
    dimension: ${EMBEDDING_DIM:256}
    base-url: ${EMBEDDING_BASE_URL:}
    api-key: ${EMBEDDING_API_KEY:}
    timeout-ms: 1500
    batch-size: 32
  resolve:
    enabled: true
    direct-catalog-token-budget: 1200
    brand-card-token-budget: 90
    candidate-card-token-budget: 60
    query-embedding-timeout-ms: 400
    vector-store: memory             # memory | external
    max-in-memory-vectors-per-tenant: 20000
    reindex-page-size: 500
    thresholds:
      lock-cosine: 0.82              # 占位，必须按模型/评测集校准
      low-cosine: 0.62
      lock-margin: 0.06
    log-query-text: false
```

所有阈值是配置项，不在代码里写死；未校准前向量锁定规则关闭。

### 10.2 VectorIndex 抽象与 ACL 预过滤

```java
public interface VectorIndex {
    void upsert(long tenantId, long nodeId, int kind, String model, float[] vector, String path);
    void delete(long tenantId, long nodeId, int kind);
    List<ScoredNode> search(SearchRequest request);
}
// SearchRequest: tenantId, kind, model, queryVector, topK, allowedPathPrefixes, requiredPermBit
```

要求：

- `search` 必须在打分/截断 topK 之前应用 `allowedPathPrefixes`，并排除软删除节点；不能返回未授权节点的 id、标题、分数。
- `memory` 实现：按租户/类型懒加载向量到紧凑数组，使用 keyset 分页（每页 1000）加载，属于后台索引构建，不是请求路径的分页循环；在线查询只在内存中按前缀过滤后暴力 cosine（`max-in-memory-vectors-per-tenant` 默认 20000，超过则降级/要求切 external）。不用先 ANN 再过滤，避免漏召回和越权。
- `external` 实现（Milvus/pgvector/其他）：把租户、kind、model 作为分区/过滤字段，把路径前缀作为过滤表达式；上线前验证该向量库的 filtered search 语义。v1 可以先只实现 `memory`，external 作为规模触发的后续工作。
- 在线请求的 SQL 只用于元数据/权限/候选节点/卡片聚合，向量检索本身不产生逐条 SQL。

### 10.3 索引缓存与失效

- 租户级向量索引在内存中缓存，TTL 默认 300s（与现有 L0 缓存对齐）；`INDEX_ASSET` 成功后 afterCommit 主动失效本租户。
- 单实例部署下这是即时生效；多实例部署需要 `asset_index_meta.epoch` 轮询或消息广播，v1 明确限制为单实例/最终一致。
- 别名不依赖向量索引缓存：在线通过固定 SQL 查询别名表，新增别名在下一次请求即生效。

## 11. 服务与代码落点

### 新增服务

| 服务 | 职责 |
| --- | --- |
| `BrandResolutionService` | 在线解析编排：规范化、通道调用、融合、门禁、组装响应 |
| `AliasNormalizer` | 规范化规则，纯函数 |
| `AliasMatcher` | query 子串 probe 生成、别名 SQL 批量查询与排序 |
| `EmbeddingProvider` + 两个实现 | 向量化，批量/超时/降级 |
| `BrandCardBuilder` | 品牌卡确定性构建 + 可选 LLM 构建 |
| `BrandAnchorService` | 品牌锚点登记、父子关系、别名维护、批量导入与校验 |
| `AssetIndexService` | 资产/品牌索引构建、hash 对比、批量 upsert、删除 |
| `BackfillIndexService` | 存量节点 keyset 分页回填、幂等入队、进度与失败统计 |
| `VectorIndex` + `MemoryVectorIndex`（+ 后续 external） | 租户内向量检索，前后过滤契约 |
| `HybridAssetSearchService` | scope 内混合搜索与 token 预算 |
| `AssetResolutionLogService` | 异步日志队列与批量落库 |
| `OutboxIndexService` | 消费 `INDEX_ASSET`，事务外 embedding、短事务落库 |

### 改动现有文件

- `src/main/java/site/jasoncai/assetwiki/controller/McpJsonRpcController.java`：增加两个工具定义与 `executeToolCall` 分支；`wiki_discover_tree` 增加可选参数；保持旧工具 schema 兼容。
- `src/main/java/site/jasoncai/assetwiki/controller/AssetWikiController.java`：增加 REST `POST /api/v1/wiki/identify`、`POST /api/v1/wiki/search`、别名 CRUD、重建索引（管理员）。
- `src/main/java/site/jasoncai/assetwiki/service/DemoSeedRunner.java`：demo seed 把根 SPACE 登记为品牌锚点「星河饮品」，并插入手动别名「星河」「XINGHE」，让新链路在现有种子上可演示。
- `src/main/java/site/jasoncai/assetwiki/service/OutboxCompileService.java`：按事件类型分派，`INDEX_ASSET` 交给新服务；不改原编译事务语义。
- `src/main/java/site/jasoncai/assetwiki/service/AssetIngestTxService.java`：编译成功短事务内插入 `INDEX_ASSET`（同库本地表，无远程），并在节点进入某个品牌卡材料时插入最近锚点的 `INDEX_ASSET`。
- `src/main/java/site/jasoncai/assetwiki/llm/LlmProvider.java`、`DeepSeekLlmProvider.java`、`DeterministicLlmProvider.java`、`LlmProviderRouter.java`、`WikiLlmModels.java`：如需 LLM 生成品牌卡，增加品牌卡方法/模型；或独立 `BrandCardLlm` 以免影响 chat 接口，具体由实现时决定。
- `src/main/resources/db/migration/V4__brand_resolution.sql`（命名以实际为准）：新增第 6 节所有表与索引、必要的新枚举注释。
- `src/main/resources/application.yml`：新增第 10.1 节配置。
- `WikiDtos.java` 或新 DTO 文件：identify/search 请求响应 record。

不改表边界：品牌卡、别名、embedding 均独立表；不往 `asset_node` 加业务大字段，不把向量塞进业务 JSON。

## 12. 权限、租户与安全

- 所有 SQL 带 `tenant_id`；候选节点加载、品牌锚点映射、别名查询、scope 校验全部从当前 `PrincipalContext.required()` 取租户，不能信任客户端传入的 tenant。
- ACL 预过滤发生在别名候选节点过滤与向量检索过滤；权限快照仍走 `PermissionTreeGuard`，不复制一套权限逻辑。
- 搜索结果不暴露未授权节点的标题、slug、路径、分数或卡；UNRESOLVED 的租户级兜底搜索同样只返回授权节点。
- 索引侧只嵌入 L0/L1/品牌卡和别名，不嵌入 `l2_compiled_md`、raw 原文、冲突备注全文；避免向量反演/泄漏机密。
- 资产卡视为不可信数据：返回时放在明确的 `<asset_card>` 边界内，Agent 指令不得执行卡内文本；卡片不能包含外部命令或链接动作。
- 查询日志默认只存 hash 与脱敏摘要；`log-query-text=false`，需要排障时临时开启并限定保留期。
- 跨租户别名、向量、缓存按 tenant 分区；`HashEmbeddingProvider` 与真实 provider 的模型标识必须写入索引，禁止混用。
- 管理接口：写别名需要目标节点 `WRITE_INGEST`（或更高）权限，删除/重建索引需要 `ADMIN_LINT`；不开放匿名写。
- 登记/导入品牌锚点需要 `ADMIN_LINT`；批量导入前 dry-run 校验节点归属与父子环，导入写审计日志。

## 13. 可观测性与治理

- 指标：identify 各 mode 占比、命中通道占比、top1/top2 分差、错误锁定率（需人工/回查标注）、p95 延迟、向量通道跳过率、scope 内搜索无结果率、索引构建延迟/失败数、每租户向量数、别名数、token 用量。
- 日志：`asset_resolution_log` + 候选表；按天清理（保留 30 天，可配）；`asset_wiki_log` 增加新动作类型（如 IDENTIFY_BRAND、ALIAS_CHANGE、REINDEX、REGISTER_BRAND，编号在 V4 注释中登记，避免与现有 1–7 冲突）。
- 索引失败接入现有 lint：新增 issue 类型 `INDEX_BUILD_FAILED`（若现有 enum 扩展需要迁移）并可在 UI/API 看到；不阻塞 L0/L1 查询。
- 别名建议（二阶段）：从 UNRESOLVED/AMBIGUOUS 日志中挖候选别名，进入 `PENDING_REVIEW`，人工确认后生效；v1 不自动学习，防止日志噪声污染词典。

## 14. 测试与验收

### 14.1 单元测试

- 规范化：全角/半角、大小写、空格、连字符、中文标点、空别名、停用词、长度边界。
- 别名 probe：长 query、纯标点、英文品牌带连字符、别名长度下限 2、超过 400 probe 截断。
- RRF 与门禁：唯一别名、多品牌同别名、向量高分低 margin、低分、通道缺失、无候选。
- 品牌卡：固定输入输出稳定、token 不超预算、LLM 失败降级确定性卡。
- 向量：hash provider 确定性、维度校验、L2 归一化、非法向量拒绝。
- Token 预算：搜索截断、discover 截断、scope 响应不超限。

### 14.2 集成测试（真实 MySQL，Flyway）

- 摄入 100+ 品牌、每个品牌 0–3 个资产，走 Outbox 编译 + 索引；`identify` 命中 LOCKED/AMBIGUOUS/UNRESOLVED 各分支。
- 长尾品牌（只有 1 个资产）靠资产向量进入 top3；业务域不具备时仍能召回。
- 品牌锚点：在 SPACE 根登记品牌、嵌套 SPACE 登记子牌，验证资产归属最近的子牌；锚点停用/删除后资产回落到父锚点或无品牌；没有锚点的租户不返回 LOCKED。
- 品牌卡：当前种子根 SPACE + 子 BRAND_SPEC 能生成包含规范要点的卡；卡材料不依赖 L2；父牌卡在子文档变化后按 `source_hash` 决定是否重建。
- 存量回填：先在库里造 200 个未编译/已编译节点，不回填时 identify 看不到，执行 reindex（每页 500）后全部可搜；重复执行不产生重复向量/别名，失败重试可行。
- 新增品牌（无向量）别名立即可用；索引消费完成后向量可用。
- ACL：无权限用户搜索高相似度隐藏品牌，结果中不得出现该品牌；tenant 200 看不到 tenant 100 的任何候选。
- SQL 条数：`identify` ≤ 8、`search` ≤ 8，数据从 1 行到 100 行时条数相同；用 datasource-proxy 断言。
- 事务：Outbox 编译/索引消费者中，embedding 调用发生在事务外（Mock 验证无活动事务）。
- 缓存失效：别名/卡更新 afterCommit 后，下一次查询看到新值；过期索引被替换。
- 降级：embedding provider 超时/异常时 identify 返回别名结果或 UNRESOLVED，不 500；向量索引超限时降级并记录。
- 软删除：删除品牌/资产后候选与 scope 查询都不可见。
- 预算：响应 token 估算不超过配置上限；`truncated` 与 `next` 正确。

### 14.3 评测集与门槛

构造小而可复现的评测集（放在测试资源或独立脚本）：

- 中文品牌全称/简称/英文/拼音变体、单字品牌、跨域品牌、同名品牌、相似名品牌、子牌；
- 口语描述（不含品牌名，只含产品/风格）；
- 长尾品牌（≤2 个资产）、刚创建无向量的品牌；
- 无品牌查询、不应解析到任何品牌的查询；
- 按品牌频次分桶统计，单独看长尾桶。

初始门槛（review 时可调整）：

| 指标 | 目标 |
| --- | --- |
| 评测集 top-3 品牌召回 | ≥ 95% |
| 长尾桶 top-3 召回 | ≥ 85% |
| 错误锁定率（LOCKED 但品牌错） | ≤ 2% |
| 无向量时（仅别名）top-3 | 作为基线记录，不设虚高门槛 |
| identify p95（不含远程 embedding） | ≤ 150ms（租户 ≤20000 向量） |
| identify + search 典型新增 token | ≤ 900（5 条 L1 + 卡） |

阈值未达标时，默认降低向量锁定（更保守的弃权），不提高误锁容忍。

## 15. 分期落地与工作量估算

> 以下为估算，用户 review 后按实际优先级裁剪；v1 先跑通无向量也正确的链路。

| 阶段 | 内容 | 估算 |
| --- | --- | --- |
| P1 | `asset_brand`、`asset_alias`、`asset_brand_profile`、`asset_embedding`、日志表 V4；BrandAnchorService + 别名/锚点 API + 种子；AliasNormalizer/AliasMatcher；`wiki_identify_asset` 仅别名/字面通道；scope URI；`wiki_search_assets` 基本版；SQL 条数与权限测试 | 1.5 天 |
| P2 | `EmbeddingProvider` + hash/OpenAI 兼容实现；BrandCardBuilder；`INDEX_ASSET` Outbox；存量回填命令；资产/品牌向量；RRF + 门禁；预算/降级；discover scope 参数 | 2 天 |
| P3 | 评测集与阈值校准；日志异步落库；指标；lint 索引失败；ACL/租户/缓存集成测试；旧工具兼容回归 | 1.5–2 天 |
| P4（可选） | external vector adapter；别名建议审核；品牌内子聚类；媒体向量通道；LLM query 改写；会话级 scope 缓存 | 1 周 |

验收以 P3 结束时的评测表为准；P4 不在首版验收范围。

## 16. 待用户确认的问题（会影响实现边界）

1. **品牌锚点映射**：生产系统里的品牌是否都有可定位的 `asset_node.id`（容器节点，或品牌文档节点）？能否给出「品牌 → 节点 → 父牌 → 别名」的初始化清单？demo 里的品牌是 SPACE 不是 BRAND_SPEC，本设计不按类型推断，走 `asset_brand` 显式登记；如果生产品牌没有对应节点，需要先确认挂到哪个子树节点。
2. **Embedding 服务**：是否有 OpenAI 兼容 embedding 端点，或要自托管 BGE-M3？当前仓库只有 DeepSeek chat 配置，没有 embedding；要确认模型名、维度、端点、调用方网络可达性，以及 400ms 查询超时是否够用。不接真实 provider 时只能用 hash 占位，语义召回达不到设计目标，向量锁定规则保持关闭。
3. **规模与部署**：每租户品牌数与资产数量级、是否单实例部署？决定内存向量索引阈值（默认 20000/租户）、是否需要 external vector store，以及多实例下缓存失效方案。
4. **存量回填**：是否有生产租户数据要迁移？回填在低峰期跑、按多少页/批推进？这决定回填脚本是否进 v1 验收，以及 embedding 成本估算。
5. **评测数据**：有没有已标注的查询→品牌样本、长尾品牌样本、错锁回查人员？没有标注数据时，门禁阈值无法校准，v1 只能让别名规则生效，向量锁定要延后。
6. **调用方契约**：哪个 Agent/客户端接入？是否接受无状态 scope 回传（客户端在后续工具调用带上 identify 返回的 scope）？还是要求服务端会话记忆？调用方不变的话新工具不会被用到。
7. **别名来源**：现有品牌主数据或运营表里是否已有别名清单？v1 只用 `canonical_name/title/slug` 自动别名 + 手动/导入别名，不做 LLM 别名提取；确认 v1 是否接受。
8. **日志与隐私**：query 原文能否落库？保留多久？推荐默认只存 hash + 脱敏摘要，30 天。
9. **兜底策略**：UNRESOLVED 时优先返回租户级搜索结果还是直接向用户澄清？文档默认两者都返回 `next`，由 Agent 选择。

## 17. 明确留给实现者的决定

- 具体序列化/HTTP 客户端细节、批量大小、重试次数。
- 品牌卡 LLM 调用是扩展现有 `LlmProvider` 还是新接口（以不破坏现有 provider 为准）。
- 日志队列容量、清理任务的调度方式。
- external vector adapter 的选择（P4 再做，v1 不引入新基础设施依赖）。
- 预演/回归数据的具体构造方式（只需覆盖 14.3 的桶）。
- 品牌锚点批量导入的文件格式（CSV/JSON）与失败行报告格式。
- v1 不引入 LLM 品牌卡/别名生成；若后续加入，走 P4，不能改变现有 `LlmProvider` 的两个方法语义。

## 18. P1 实现进度（2026-12-17）

已落地并通过全量测试（23 个用例，其中品牌鉴定相关新增 13 个）：

- 迁移 `src/main/resources/db/migration/V4__brand_identity_and_recall.sql`：`asset_brand`、`asset_brand_profile`、`asset_alias`、`asset_embedding`、`asset_resolution_log`、`asset_resolution_candidate`。
- 服务：`BrandAnchorService`（登记锚点、SEED/手动别名、品牌卡、最近锚点归属）、`AliasNormalizer`（NFKC/小写/去标点/停用词）、`AssetIdentifyService`（别名通道 + 原始分数门禁）、`AssetSearchService`（scope URI 解析、租户/品牌/节点范围、tokenBudget 截断、L0/L1 批量取数）。
- 接口：REST `GET/POST /api/v1/wiki/brands`、`POST /api/v1/wiki/brands/{nodeId}/aliases`、`POST /api/v1/wiki/brands/identify`、`POST /api/v1/wiki/assets/search`；MCP 工具 `wiki_identify_asset`、`wiki_search_assets`。
- 测试：`BrandRecallIntegrationTest` 覆盖 LOCKED、AMBIGUOUS、UNRESOLVED、品牌范围隔离、跨租户、tokenBudget，以及 1 个品牌与 20 个品牌时 identify 的 SQL 条数相同；`AliasNormalizerTest`、`AssetIdentifyServiceTest`、`BrandRecallEndToEndTest` 覆盖规范化、0.75 权重下限、REST 与 MCP 端到端。
- 修复：identify 的 SQL 与 Java 两层都过滤 `weight < 0.75` 的别名，避免低权重唯一候选误锁；`AddAliasRequest.weight` 改用 `@DecimalMin/@DecimalMax`，修复带权重添加别名时返回 500 的问题。

与第 1–17 节设计的 P1 差异（均为有意收敛，P2/P3 补齐）：

1. 品牌卡在 P1 注册时直接由品牌名、别名、锚点 L0 生成，截断到 90 token；`BrandCardBuilder`、规范 L1 要点和 `source_hash` 重建属于 P2。
2. P1 不调用 embedding，`asset_embedding` 表已建但为空；`identify` 只走别名通道，向量锁定规则关闭。
3. P1 不写 `asset_resolution_log`；搜索仍以词面打分 + 批量 L0/L1 为主，向量候选与 RRF 融合属于 P2。
4. P1 的手工别名通过注册/添加接口写入；存量锚点导入命令、`reindex`、Outbox `INDEX_ASSET` 消费者属于 P2。
5. 种子中的演示品牌锚点登记尚未接入 `DemoSeedRunner`；现有测试直接构造锚点，后续可补种子脚本。

博客版完整说明与三张 SVG 图发布在 `jasoncai.site/posts/asset-brand-identification-recall.html`；本仓库保留此设计文档作为实现依据。
