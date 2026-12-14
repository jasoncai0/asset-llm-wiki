# AssetWiki OS — 围绕资产的渐进式 LLM Wiki 系统 (Java Demo)

结合 **编译优先（Compilation-First）LLM Wiki 范式** 与 **租户统一资产权限树 + L0/L1/L2 渐进上下文加载 + Outbox 异步编译复利闭环** 的企业级 Java 参考实现。

## 1. 核心架构特性

- **统一资产与权限树**：基于物化路径（Materialized Path）在同一棵树承载空间目录、品牌规范、IP 角色、产品档案、创意素材、概念页与 Agent 回写产物；服务端按 `租户 -> 物化路径前缀继承 -> 权限位掩码` 三层校验。
- **三级渐进式上下文加载（Discovery -> Activation -> Execution）**：
  - `L0 Discovery`：只扫主表 `asset_node` 一句话摘要与 Token 预估，配合带随机抖动 TTL 的 Cache-Aside 目录缓存；
  - `L1 Activation`：按需批量拉取 `asset_node_content.l1_outline` 与显式双向关系边 `asset_wiki_link`（物理不拉 `MEDIUMTEXT l2_compiled_md`），固定 **4 条 SQL**（1 节点与 50 节点 SQL 条数严格一致）；
  - `L2 Execution`：仅对核心命中节点按主键读取完整编译 Markdown 及只读原始资产 `asset_raw_source`。
- **可插拔 LLM Provider（一期支持 DeepSeek）**：
  - `DeepSeekLlmProvider`：固定 `Schema` 系统提示词前缀以亲和 DeepSeek Prompt Cache，内置 HTTPS SSRF 防护、显式连接/读超时与指数退避抖动重试；
  - `DeterministicLlmProvider`：未配置 `DEEPSEEK_API_KEY` 时自动无缝回退，离线即可完整演示色值提取、双向建边、新旧规范冲突拦截与产物复利回写。
- **严格遵循后端规范红线**：
  - 零业务 JSON 列、主表与大文本物理拆表、无物理外键、`UNION` 替代 `OR` 保索引；
  - 事务内零远程调用：入库写本地 `outbox_event` 后立即提交，在事务外调用 DeepSeek 编译，再以 `version` 乐观锁短事务落库并在 `afterCommit` 失效缓存；
  - `datasource-proxy` 全链路统计每次请求的真实 SQL 条数，并在控制台顶部与集成测试中实时断言。

## 2. 快速启动与测试

### 前置依赖
- JDK 21+（本机 JDK 23 直接兼容运行）
- Maven 3.9+
- MySQL 8.0+ / 9.x，默认连接 `127.0.0.1:3306`，可用 `DB_HOST`、`DB_PORT`、`DB_USER`、`DB_PASSWORD`、`DB_NAME`、`TEST_DB_NAME` 覆盖

### 初始化数据库
```sql
CREATE DATABASE IF NOT EXISTS asset_llm_wiki DEFAULT CHARSET utf8mb4;
CREATE DATABASE IF NOT EXISTS asset_llm_wiki_test DEFAULT CHARSET utf8mb4;
```

### 运行真实 MySQL 红线集成测试
```bash
mvn test
```

首次启动前同样需要先建好 `asset_llm_wiki` 库，表结构由 Flyway 自动迁移。

### 启动服务与可视化控制台
```bash
# 方式 A：零配置直接启动（未设置 DEEPSEEK_API_KEY 时自动回退确定性引擎，也可在控制台右上角动态填入 Key 切换 DeepSeek）
mvn spring-boot:run

# 方式 B：携带 DeepSeek API Key 启动
DEEPSEEK_API_KEY="sk-your-key" mvn spring-boot:run
```

启动后浏览器访问：`http://127.0.0.1:18080`

## 3. 控制台 3 分钟走查剧本

1. **权限树隔离验证**：在顶部切换「星河品牌主理人」与「外包视觉设计师」，观察左侧可见子树从全空间（含内部绝密配方）收敛至 `/外部联名与视觉素材库/`。
2. **入库预编译与冲突拦截**：切回主理人，点击左侧 **「一键演示：入库 v2 规范触发冲突」**，系统自动编译出极光薄荷绿 `#00C896`，检出与 v1 深海星蓝 `#0044CC` 的事实冲突（`CONTRADICTS`），并将下游《春季主力瓶标素材包》自动标为 `STALE`（上游变更待重编）。
3. **渐进检索与产物复利回写**：切到中间「Agent 渐进推理与产物回写」页签，点击执行，查看 `L0 -> L1 -> L2` Token 节省比例账单及自动回写至资产树的 `AGENT_ARTIFACT` 节点。
4. **MCP 工具协议验证**：切到「MCP 工具协议调试 (`/mcp`)」页签，一键发送 `tools/list` 与 `tools/call` 请求。
