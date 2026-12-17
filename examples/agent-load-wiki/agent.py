#!/usr/bin/env python3
"""Minimal external agent that loads AssetWiki progressively over MCP or REST.

The agent does not dump the whole asset tree into the model. It:
1. reads L0 catalog summaries,
2. scores candidates locally and picks top-k,
3. activates only those nodes for L1 outlines and graph links,
4. reads L2 compiled markdown only for the best node that fits the budget.

No third-party Python packages are required.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from typing import Any

DEFAULT_BASE_URL = "http://127.0.0.1:18080"
DEFAULT_PRINCIPAL = "lovart-owner"
MCP_TOOLS = {
    "wiki_discover_tree",
    "wiki_activate_nodes",
    "wiki_execute_read",
}


class WikiError(RuntimeError):
    """Any HTTP, JSON-RPC, or contract error surfaced to the operator."""


def log(message: str) -> None:
    print(f"[agent] {message}", file=sys.stderr, flush=True)


class WikiClient:
    """Tiny MCP JSON-RPC / REST client; swap this for an MCP SDK in production."""

    def __init__(
        self,
        base_url: str,
        principal: str,
        transport: str,
        timeout: float = 30.0,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.principal = principal
        self.transport = transport
        self.timeout = timeout
        self._rpc_id = 0
        self._mcp_ready = False

    # --- transport primitives -------------------------------------------------

    def _headers(self) -> dict[str, str]:
        return {
            "Accept": "application/json",
            "Content-Type": "application/json",
            "X-Demo-Principal": self.principal,
        }

    def _http_json(
        self,
        method: str,
        path: str,
        params: dict[str, Any] | None = None,
        payload: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        url = f"{self.base_url}{path}"
        if params:
            url = f"{url}?{urllib.parse.urlencode(params)}"
        data = None
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(
            url,
            data=data,
            headers=self._headers(),
            method=method,
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                body = response.read().decode("utf-8")
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", "replace")
            raise WikiError(f"{method} {path} -> HTTP {exc.code}: {detail[:500]}") from exc
        except urllib.error.URLError as exc:
            raise WikiError(f"{method} {path} -> {exc.reason}") from exc

        try:
            parsed = json.loads(body)
        except json.JSONDecodeError as exc:
            raise WikiError(f"{method} {path} -> non-JSON response: {body[:300]}") from exc
        if not isinstance(parsed, dict):
            raise WikiError(f"{method} {path} -> unexpected response type")
        return parsed

    def _rest_data(
        self,
        method: str,
        path: str,
        params: dict[str, Any] | None = None,
        payload: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        response = self._http_json(method, path, params=params, payload=payload)
        if response.get("code") != 0:
            raise WikiError(
                f"REST {path} -> code={response.get('code')} "
                f"message={response.get('message')}"
            )
        data = response.get("data")
        if not isinstance(data, dict):
            raise WikiError(f"REST {path} -> missing object data")
        return data

    def _rpc_raw(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        self._rpc_id += 1
        response = self._http_json(
            "POST",
            "/mcp",
            payload={
                "jsonrpc": "2.0",
                "id": self._rpc_id,
                "method": method,
                "params": params,
            },
        )
        error = response.get("error")
        if isinstance(error, dict):
            raise WikiError(f"MCP {method} -> {error.get('message', 'unknown error')}")
        result = response.get("result")
        if not isinstance(result, dict):
            raise WikiError(f"MCP {method} -> missing object result")
        return result

    def initialize(self) -> list[str]:
        """Perform the MCP handshake and fail fast if the required tools are absent."""
        if self.transport != "mcp" or self._mcp_ready:
            return []
        self._rpc_raw(
            "initialize",
            {
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": "assetwiki-load-example", "version": "0.1.0"},
            },
        )
        result = self._rpc_raw("tools/list", {})
        tools = [tool.get("name", "") for tool in result.get("tools", [])]
        missing = sorted(MCP_TOOLS - set(tools))
        if missing:
            raise WikiError(f"MCP server is missing required tools: {', '.join(missing)}")
        self._mcp_ready = True
        return tools

    def _tool(self, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        if not self._mcp_ready:
            self.initialize()
        result = self._rpc_raw("tools/call", {"name": name, "arguments": arguments})
        if result.get("isError"):
            raise WikiError(f"MCP tool {name} returned isError=true")
        text = "\n".join(
            item.get("text", "")
            for item in result.get("content", [])
            if item.get("type") == "text"
        )
        if not text:
            raise WikiError(f"MCP tool {name} returned no text content")
        try:
            payload = json.loads(text)
        except json.JSONDecodeError as exc:
            raise WikiError(f"MCP tool {name} returned non-JSON text") from exc
        if not isinstance(payload, dict):
            raise WikiError(f"MCP tool {name} returned unexpected payload")
        return payload

    # --- wiki operations ------------------------------------------------------

    def discover_page(self, after_id: int, limit: int) -> dict[str, Any]:
        if self.transport == "mcp":
            return self._tool(
                "wiki_discover_tree",
                {"afterId": after_id, "limit": limit, "bypassCache": False},
            )
        return self._rest_data(
            "GET",
            "/api/v1/wiki/discover",
            params={"afterId": after_id, "limit": limit, "bypassCache": "false"},
        )

    def discover_all(self, limit: int = 100) -> list[dict[str, Any]]:
        nodes: list[dict[str, Any]] = []
        cursor = 0
        while True:
            page = self.discover_page(cursor, limit)
            nodes.extend(page.get("nodes") or [])
            next_cursor = int(page.get("nextCursorId") or 0)
            if not next_cursor or next_cursor <= cursor:
                break
            cursor = next_cursor
        return nodes

    def activate(self, node_ids: list[int]) -> dict[str, Any]:
        if not node_ids:
            return {"nodes": [], "bidirectionalLinks": [], "activatedL1Tokens": 0}
        if self.transport == "mcp":
            return self._tool("wiki_activate_nodes", {"nodeIds": node_ids})
        return self._rest_data(
            "POST", "/api/v1/wiki/activate", payload={"nodeIds": node_ids}
        )

    def execute(self, node_id: int, include_raw: bool) -> dict[str, Any]:
        if self.transport == "mcp":
            return self._tool(
                "wiki_execute_read",
                {"nodeId": node_id, "includeRaw": include_raw},
            )
        return self._rest_data(
            "GET",
            f"/api/v1/wiki/nodes/{node_id}/execute",
            params={"includeRaw": "true" if include_raw else "false"},
        )


CJK_RE = re.compile(r"[\u4e00-\u9fff]+")
WORD_RE = re.compile(r"[a-zA-Z0-9_]+")


def _terms(text: str) -> set[str]:
    """Cheap bilingual term extraction: ASCII words plus CJK 2/3-grams."""
    terms = set(WORD_RE.findall(text.lower()))
    for chunk in CJK_RE.findall(text):
        if len(chunk) == 1:
            terms.add(chunk)
        for size in (2, 3):
            terms.update(chunk[i : i + size] for i in range(len(chunk) - size + 1))
    return terms


def score_node(question: str, node: dict[str, Any]) -> int:
    haystack = " ".join(
        str(node.get(key) or "")
        for key in ("title", "slug", "l0Summary", "assetTypeLabel", "compileStatusLabel")
    ).lower()
    question_lower = question.lower()
    score = sum(3 if len(term) > 1 else 1 for term in _terms(question) if term in haystack)
    slug = str(node.get("slug") or "").lower()
    if slug and slug in question_lower:
        score += 20
    if node.get("compileStatus") in {"CONFLICT_DETECTED", "STALE"}:
        # Surface unhealthy nodes instead of hiding them from the agent.
        score += 1
    return score


@dataclass
class LoadedContext:
    question: str
    selected: list[dict[str, Any]] = field(default_factory=list)
    activated: list[dict[str, Any]] = field(default_factory=list)
    links: list[dict[str, Any]] = field(default_factory=list)
    executed: dict[str, Any] | None = None
    warnings: list[str] = field(default_factory=list)
    l0_tokens: int = 0
    l1_tokens: int = 0
    l2_tokens: int = 0
    full_l2_tokens: int = 0
    context: str = ""
    messages: list[dict[str, str]] = field(default_factory=list)

    @property
    def injected_tokens(self) -> int:
        return self.l0_tokens + self.l1_tokens + self.l2_tokens

    @property
    def saved_pct(self) -> float:
        if self.full_l2_tokens <= 0:
            return 0.0
        return max(0.0, (1 - self.injected_tokens / self.full_l2_tokens) * 100)


def build_context(
    question: str,
    selected: list[dict[str, Any]],
    activated: list[dict[str, Any]],
    links: list[dict[str, Any]],
    executed: dict[str, Any] | None,
    include_raw: bool,
) -> str:
    lines: list[str] = ["### L0 selected catalog summaries"]
    for node in selected:
        lines.append(
            f"- [id={node.get('id')}] {node.get('title')} "
            f"(slug={node.get('slug')}, type={node.get('assetType')}, "
            f"status={node.get('compileStatus')})\n"
            f"  {node.get('l0Summary') or ''}"
        )

    lines.append("\n### L1 activated outlines and graph links")
    for node in activated:
        lines.append(
            f"- [id={node.get('id')}] {node.get('title')} "
            f"(slug={node.get('slug')}, status={node.get('compileStatus')})\n"
            f"  outline: {node.get('l1Outline') or '(empty)'}"
        )
    for edge in links[:30]:
        lines.append(
            f"  link: {edge.get('sourceNodeId')} -> {edge.get('targetNodeId')} "
            f"{edge.get('linkType')} {edge.get('relationNote') or ''}"
        )

    if executed:
        lines.append("\n### L2 execution page")
        lines.append(
            f"- [id={executed.get('id')}] {executed.get('title')} "
            f"(slug={executed.get('slug')}, status={executed.get('compileStatus')})\n"
            f"{executed.get('l2CompiledMd') or ''}"
        )
        if include_raw and executed.get("rawText"):
            raw = str(executed["rawText"])
            lines.append("\n#### raw source excerpt\n" + raw[:1200])
    else:
        lines.append("\n### L2 execution page\n(skipped: no node fit the token budget)")

    lines.append(f"\n### Question\n{question}")
    return "\n".join(lines)


def build_messages(question: str, context: str) -> list[dict[str, str]]:
    system = (
        "你是企业资产 Wiki 助手。只根据给定的 L0/L1/L2 上下文回答。"
        "引用资产时使用 slug 或标题。若上下文出现 STALE、CONFLICT_DETECTED "
        "或 CONTRADICTS 关系，必须在答案中说明风险和需要人工确认的点。"
    )
    return [
        {"role": "system", "content": system},
        {"role": "user", "content": f"问题：{question}\n\n{context}"},
    ]


def call_deepseek(messages: list[dict[str, str]]) -> str:
    api_key = os.getenv("DEEPSEEK_API_KEY", "").strip()
    if not api_key:
        raise WikiError("DEEPSEEK_API_KEY is not set")
    base_url = os.getenv("DEEPSEEK_BASE_URL", "https://api.deepseek.com").rstrip("/")
    model = os.getenv("DEEPSEEK_MODEL", "deepseek-chat")
    payload = {
        "model": model,
        "messages": messages,
        "temperature": 0.2,
        "max_tokens": 800,
    }
    request = urllib.request.Request(
        f"{base_url}/chat/completions",
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            body = json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace")
        raise WikiError(f"DeepSeek HTTP {exc.code}: {detail[:300]}") from exc
    except urllib.error.URLError as exc:
        raise WikiError(f"DeepSeek request failed: {exc.reason}") from exc
    try:
        return body["choices"][0]["message"]["content"]
    except (KeyError, IndexError, TypeError) as exc:
        raise WikiError("DeepSeek returned an unexpected response") from exc


def load_context(
    client: WikiClient,
    question: str,
    top_k: int,
    token_budget: int,
    include_raw: bool,
) -> LoadedContext:
    nodes = client.discover_all()
    if not nodes:
        raise WikiError("L0 discovery returned no visible nodes")
    log(f"L0: {len(nodes)} visible nodes")

    candidates = [node for node in nodes if node.get("assetType") != "SPACE"]
    if not candidates:
        candidates = nodes

    ranked = sorted(
        candidates,
        key=lambda node: (-score_node(question, node), int(node.get("id") or 0)),
    )
    selected = ranked[: max(1, top_k)]
    log(
        "selected: "
        + ", ".join(
            f"#{node.get('id')} {node.get('slug')} score={score_node(question, node)}"
            for node in selected
        )
    )

    activation = client.activate([int(node["id"]) for node in selected])
    activated = list(activation.get("nodes") or [])
    links = list(activation.get("bidirectionalLinks") or [])
    l0_tokens = sum(int(node.get("tokenEstimateL0") or 0) for node in selected)
    l1_tokens = int(
        activation.get("activatedL1Tokens")
        or sum(int(node.get("tokenEstimateL1") or 0) for node in activated)
    )
    log(f"L1: {len(activated)} nodes, ~{l1_tokens} tokens, {len(links)} links")

    warnings: list[str] = []
    for node in activated:
        status = node.get("compileStatus")
        if status in {"STALE", "CONFLICT_DETECTED"}:
            warnings.append(
                f"{node.get('title')} is {status}; downstream use must be confirmed."
            )
    for edge in links:
        if edge.get("linkType") == "CONTRADICTS":
            warnings.append(
                f"CONTRADICTS: {edge.get('sourceNodeId')} -> "
                f"{edge.get('targetNodeId')} {edge.get('relationNote') or ''}".strip()
            )

    executed: dict[str, Any] | None = None
    l2_tokens = 0
    for node in activated:
        estimate = int(node.get("tokenEstimateL2") or 0)
        if l0_tokens + l1_tokens + estimate <= token_budget:
            executed = client.execute(int(node["id"]), include_raw)
            l2_tokens = int(executed.get("tokenEstimateL2") or estimate)
            if include_raw and executed.get("rawText"):
                l2_tokens += len(str(executed["rawText"])) // 4
            break
    if executed:
        log(
            f"L2: #{executed.get('id')} {executed.get('slug')} "
            f"~{l2_tokens} tokens"
        )
    else:
        warnings.append(f"L2 skipped: no activated node fit budget {token_budget}")
        log("L2: skipped (token budget)")

    context = build_context(question, selected, activated, links, executed, include_raw)
    messages = build_messages(question, context)
    full_l2_tokens = sum(int(node.get("tokenEstimateL2") or 0) for node in nodes)
    return LoadedContext(
        question=question,
        selected=[
            {
                "id": node.get("id"),
                "slug": node.get("slug"),
                "title": node.get("title"),
                "score": score_node(question, node),
                "compileStatus": node.get("compileStatus"),
            }
            for node in selected
        ],
        activated=activated,
        links=links,
        executed=executed,
        warnings=warnings,
        l0_tokens=l0_tokens,
        l1_tokens=l1_tokens,
        l2_tokens=l2_tokens,
        full_l2_tokens=full_l2_tokens,
        context=context,
        messages=messages,
    )


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Load AssetWiki progressively over MCP or REST."
    )
    parser.add_argument(
        "--question",
        default="春季主力瓶标应该使用什么主色？",
        help="Question the agent should answer.",
    )
    parser.add_argument(
        "--base-url",
        default=os.getenv("ASSET_WIKI_BASE_URL", DEFAULT_BASE_URL),
        help="AssetWiki base URL.",
    )
    parser.add_argument(
        "--principal",
        default=os.getenv("ASSET_WIKI_PRINCIPAL", DEFAULT_PRINCIPAL),
        help="Demo principal header: lovart-owner, lovart-contractor, other-tenant.",
    )
    parser.add_argument(
        "--transport",
        choices=("mcp", "rest"),
        default="mcp",
        help="Use MCP JSON-RPC (/mcp) or REST API.",
    )
    parser.add_argument("--top-k", type=int, default=2, help="L1 candidates to activate.")
    parser.add_argument(
        "--token-budget",
        type=int,
        default=1600,
        help="Maximum tokens for L0 + L1 + L2 context.",
    )
    parser.add_argument(
        "--include-raw",
        action="store_true",
        help="Include a short raw-source excerpt in the L2 context.",
    )
    parser.add_argument(
        "--llm",
        action="store_true",
        help="Call DeepSeek when DEEPSEEK_API_KEY is set; otherwise print context.",
    )
    parser.add_argument("--json", action="store_true", help="Print a JSON result.")
    parser.add_argument(
        "--full-context",
        action="store_true",
        help="Print the full injected context instead of a 2400-char preview.",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if args.top_k < 1 or args.top_k > 10:
        log("--top-k must be between 1 and 10")
        return 2
    if args.token_budget < 200:
        log("--token-budget must be >= 200")
        return 2

    client = WikiClient(args.base_url, args.principal, args.transport)
    try:
        if args.transport == "mcp":
            tools = client.initialize()
            log(f"MCP ready: {', '.join(tools)}")
        log(f"transport={args.transport} principal={args.principal} base={args.base_url}")
        loaded = load_context(
            client,
            args.question,
            args.top_k,
            args.token_budget,
            args.include_raw,
        )
    except WikiError as exc:
        log(f"ERROR: {exc}")
        return 2

    answer: str | None = None
    if args.llm:
        try:
            answer = call_deepseek(loaded.messages)
            log("DeepSeek answer received")
        except WikiError as exc:
            log(f"LLM fallback: {exc}")

    if args.json:
        print(
            json.dumps(
                {
                    "question": loaded.question,
                    "transport": args.transport,
                    "principal": args.principal,
                    "selected": loaded.selected,
                    "activated": [
                        {
                            "id": node.get("id"),
                            "slug": node.get("slug"),
                            "title": node.get("title"),
                            "compileStatus": node.get("compileStatus"),
                        }
                        for node in loaded.activated
                    ],
                    "executedNode": (
                        {
                            "id": loaded.executed.get("id"),
                            "slug": loaded.executed.get("slug"),
                            "title": loaded.executed.get("title"),
                            "compileStatus": loaded.executed.get("compileStatus"),
                        }
                        if loaded.executed
                        else None
                    ),
                    "warnings": loaded.warnings,
                    "budget": {
                        "l0Tokens": loaded.l0_tokens,
                        "l1Tokens": loaded.l1_tokens,
                        "l2Tokens": loaded.l2_tokens,
                        "injectedTokens": loaded.injected_tokens,
                        "fullCorpusL2Tokens": loaded.full_l2_tokens,
                        "savedPct": round(loaded.saved_pct, 1),
                    },
                    "context": loaded.context,
                    "answer": answer,
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return 0

    print("\n=== Agent load trace ===")
    print(f"transport: {args.transport}   principal: {args.principal}")
    print("selected:")
    for node in loaded.selected:
        print(
            f"  #{node['id']} {node['slug']} score={node['score']} "
            f"status={node['compileStatus']}"
        )
    print(
        f"budget: L0={loaded.l0_tokens} L1={loaded.l1_tokens} "
        f"L2={loaded.l2_tokens} total={loaded.injected_tokens} "
        f"vs full L2={loaded.full_l2_tokens} saved={loaded.saved_pct:.1f}%"
    )
    if loaded.warnings:
        print("warnings:")
        for warning in loaded.warnings:
            print(f"  - {warning}")
    if answer:
        print("\n=== Answer ===")
        print(answer)
    else:
        print("\n=== Injected context (no LLM call) ===")
        preview = loaded.context if args.full_context else loaded.context[:2400]
        print(preview)
        if not args.full_context and len(loaded.context) > len(preview):
            print("\n... (truncated; use --full-context)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
