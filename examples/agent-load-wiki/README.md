# Agent 加载 LLM Wiki 示例

这个示例让一个外部 Agent 通过 AssetWiki 的 MCP 工具（或 REST API）按 `L0 -> L1 -> L2` 渐进加载知识，而不是把整棵资产树一次性塞进模型上下文。

适合用来观察三件事：

- Agent 如何从 L0 目录摘要里挑候选；
- 只有被选中的节点才进入 L1，只有最相关的节点才进入 L2；
- 冲突边、`STALE` 节点和 `CONTRADICTS` 告警如何进入最终 prompt。

## 文件

- `agent.py`：零第三方依赖的 Python 3.9+ 示例，包含 MCP JSON-RPC 客户端、候选打分、预算控制、可选 DeepSeek 调用。
- `README.md`：本说明。

## 运行

先启动 AssetWiki：

```bash
# 仓库根目录
mvn spring-boot:run
```

另开一个终端：

```bash
# 默认走 MCP，连接 http://127.0.0.1:18080
python3 examples/agent-load-wiki/agent.py \
  --question "春季主力瓶标应该使用什么主色？"
```

如果你的服务不在 18080：

```bash
python3 examples/agent-load-wiki/agent.py \
  --base-url http://127.0.0.1:18081 \
  --question "春季主力瓶标应该使用什么主色？"
```

### 走 REST 而不是 MCP

```bash
python3 examples/agent-load-wiki/agent.py \
  --transport rest \
  --question "春季主力瓶标应该使用什么主色？"
```

两种 transport 的加载顺序一致，区别只是调用路径：

| 阶段 | MCP 工具 | REST |
| --- | --- | --- |
| L0 | `wiki_discover_tree` | `GET /api/v1/wiki/discover` |
| L1 | `wiki_activate_nodes` | `POST /api/v1/wiki/activate` |
| L2 | `wiki_execute_read` | `GET /api/v1/wiki/nodes/{id}/execute` |

### 验证权限隔离

```bash
python3 examples/agent-load-wiki/agent.py \
  --principal lovart-contractor \
  --question "联名素材可以用哪些规范？"
```

`lovart-contractor` 只能看到公开素材与联名子目录，L0 节点数会明显少于 `lovart-owner`。

### 调用 DeepSeek

```bash
DEEPSEEK_API_KEY="sk-..." \
python3 examples/agent-load-wiki/agent.py \
  --llm \
  --question "春季主力瓶标应该使用什么主色？"
```

未设置 Key 时不会失败，示例会打印实际注入的上下文预览。可用 `--full-context` 查看完整上下文，或用 `--json` 输出结构化结果。

## Agent 实际做了什么

1. **MCP 握手**：`initialize`，再 `tools/list`，确认 `wiki_discover_tree`、`wiki_activate_nodes`、`wiki_execute_read` 存在。
2. **L0 发现**：分页拉取可见节点摘要，只读标题、类型、状态、一句话摘要和 token 估算。
3. **本地选候选**：对问题做 ASCII 词与中文 2/3-gram 切分，给标题、slug、摘要打分，过滤掉 `SPACE` 目录，取 `--top-k` 个节点。
4. **L1 激活**：批量调用 `wiki_activate_nodes`，只取选中节点的结构化大纲和双向关系边。
5. **L2 执行**：按 token budget 选择最相关且装得下的节点，调用 `wiki_execute_read` 取完整编译 Markdown；`--include-raw` 时附带一段原始资料摘录。
6. **组装 prompt**：把 L0 摘要、L1 大纲、关系边、L2 正文和治理告警拼成消息；如果传了 `--llm` 且存在 `DEEPSEEK_API_KEY`，调用 `deepseek-chat`。

示例中的关键词打分是故意做小的。真实 Agent 可以把这一步换成模型工具调用、向量召回或业务规则，但加载层仍然建议保持 `L0 发现 -> L1 激活 -> L2 执行` 的顺序。

## 示例输出

以下输出来自本地演示库，token 数字会随数据变化：

```text
[agent] MCP ready: wiki_discover_tree, wiki_activate_nodes, wiki_execute_read, wiki_ingest_raw, wiki_progressive_query, wiki_run_lint
[agent] transport=mcp principal=lovart-owner base=http://127.0.0.1:18080
[agent] L0: 13 visible nodes
[agent] selected: #8 spring-bottle-pack score=31, #11 brand-spec-v2 score=4
[agent] L1: 2 nodes, ~273 tokens, 7 links
[agent] L2: #8 spring-bottle-pack ~303 tokens

=== Agent load trace ===
transport: mcp   principal: lovart-owner
selected:
  #8 spring-bottle-pack score=31 status=STALE
  #11 brand-spec-v2 score=4 status=CONFLICT_DETECTED
budget: L0=94 L1=273 L2=303 total=670 vs full L2=3231 saved=79.3%
warnings:
  - 2026春季主力瓶标与海报素材包 is STALE; downstream use must be confirmed.
  - 星河饮品品牌视觉规范 v2 (2026夏季焕新版) is CONFLICT_DETECTED; downstream use must be confirmed.
  - CONTRADICTS: 11 -> 5 主色定义冲突: #00C896 vs #0044CC
```

这次加载只注入了约 670 token，而不是把 3231 token 的完整 L2 语料全部放进上下文。最终回答仍然能看到冲突边和两个不健康节点，避免把 `STALE` 素材当成可用规范。

## 接入自己的 Agent

- **MCP**：把 `/mcp` 暴露给支持 HTTP JSON-RPC 的 Agent 宿主，或参考 `agent.py` 用官方 MCP SDK 建客户端。工具参数与返回结构见 `McpJsonRpcController`。
- **REST**：直接复用 `/api/v1/wiki/discover`、`/activate`、`/nodes/{id}/execute`；服务端已经有 `POST /api/v1/wiki/query` 可以一次完成 `L0 -> L1 -> L2`，适合不想自己控制加载策略的 Agent。
- **身份**：`X-Demo-Principal` 只用于演示。生产环境应由网关注入可信身份，不要在客户端保存真实租户或权限位。
- **写操作**：本示例只读。需要回写产物时，用 `POST /api/v1/wiki/artifacts` 或 MCP 的 `wiki_progressive_query`（`commitAsArtifact=true`），不要直接写数据库。

## 边界

- 候选打分是词面匹配，不理解同义词；演示库问题足够，生产应替换为模型或检索排序。
- `--token-budget` 使用服务端返回的 token 估算，不是精确 tokenizer 计数；预算很紧时会跳过 L2。
- 示例默认信任本地 HTTP 服务，没有做 TLS、重试和熔断；生产接入应放在服务端网关之后。
