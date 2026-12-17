#!/usr/bin/env python3
"""External MCP Agent Demo: Enforcing Cross-Channel Generation Consistency via AssetWiki.

Connects to AssetWiki's MCP JSON-RPC endpoint (/mcp), invokes the progressive
consistency loop (L0 Discovery -> L1 Activation & SUPERSEDES filtering ->
Pre-generation Conflict Gate -> L2 Authority Contract Extraction ->
Multi-channel Generation + 4-Rule Deterministic Guardrail & Drift Auto-Repair),
and prints an A/B consistency scorecard.

Zero third-party Python dependencies required (Python 3.9+).
"""

from __future__ import annotations

import argparse
import json
import sys
import urllib.error
import urllib.request
from typing import Any

DEFAULT_BASE_URL = "http://127.0.0.1:18080"
DEFAULT_PRINCIPAL = "lovart-owner"


def mcp_call(base_url: str, principal: str, rpc_id: int, method: str, params: dict[str, Any]) -> dict[str, Any]:
    url = base_url.rstrip("/") + "/mcp"
    payload = json.dumps({"jsonrpc": "2.0", "id": rpc_id, "method": method, "params": params}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=payload,
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "X-Demo-Principal": principal,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=45.0) as resp:
            body = json.loads(resp.read().decode("utf-8"))
    except urllib.error.URLError as exc:
        raise SystemExit(f"[error] Cannot connect to {url}: {exc}") from exc

    if "error" in body and body["error"]:
        raise SystemExit(f"[error] MCP {method} failed: {body['error']}")
    return body


def main() -> int:
    parser = argparse.ArgumentParser(description="AssetWiki External MCP Consistency-Guarded Agent Demo")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="AssetWiki base URL")
    parser.add_argument("--principal", default=DEFAULT_PRINCIPAL, help="X-Demo-Principal role")
    parser.add_argument("--theme", default="2026夏季星河极光气泡水全渠道联名宣发", help="Campaign theme")
    parser.add_argument(
        "--channels",
        default="电商详情页首图 KV,限定瓶身标签与周边贴纸,线下商场灯箱海报",
        help="Comma-separated channel deliverables",
    )
    parser.add_argument("--no-strict-gate", action="store_true", help="Disable pre-generation conflict blocking gate")
    parser.add_argument("--no-simulate-drift", action="store_true", help="Disable simulated hallucination drift on channel #2")
    parser.add_argument("--commit", action="store_true", help="Write verified briefs back to AssetWiki as AGENT_ARTIFACT")
    parser.add_argument("--auto-resolve-if-blocked", action="store_true", help="Automatically resolve conflict via SUPERSEDE_PEER if blocked, then re-run")
    args = parser.parse_args()

    # 1. MCP Handshake & Tool Discovery
    mcp_call(args.base_url, args.principal, 1, "initialize", {"protocolVersion": "2025-03-26"})
    tools_resp = mcp_call(args.base_url, args.principal, 2, "tools/list", {})
    tool_names = [t["name"] for t in tools_resp.get("result", {}).get("tools", [])]
    print(f"[mcp-agent] Connected to {args.base_url}/mcp | tools={tool_names}")

    channels = [c.strip() for c in args.channels.split(",") if c.strip()]

    def invoke_consistency_run(rpc_id: int) -> dict[str, Any]:
        call_resp = mcp_call(
            args.base_url,
            args.principal,
            rpc_id,
            "tools/call",
            {
                "name": "wiki_agent_consistency_run",
                "arguments": {
                    "campaignTheme": args.theme,
                    "channels": channels,
                    "strictConflictGate": not args.no_strict_gate,
                    "simulateDriftAndAutoRepair": not args.no_simulate_drift,
                    "commitPassedArtifacts": args.commit,
                },
            },
        )
        sql_used = call_resp.get("_telemetry", {}).get("sqlCount", "?")
        text_payload = call_resp["result"]["content"][0]["text"]
        return json.loads(text_payload), sql_used

    report, sql_count = invoke_consistency_run(3)

    # 2. Check Pre-generation Conflict Gate
    if report["gateStatus"] == "BLOCKED_BY_ASSET_CONFLICT":
        print("\n=== [GATE BLOCKED] Pre-Generation Conflict Gate Triggered ===")
        print(f"Blocking Node : #{report['blockingConflictNodeId']} ({report['blockingConflictSlug']})")
        print(f"Reason        : {report['blockingConflictMessage']}")
        if not args.auto_resolve_if_blocked:
            print("Tip: Re-run with --auto-resolve-if-blocked or resolve in http://127.0.0.1:18080 Console.")
            return 2

        print(f"\n[mcp-agent] Calling MCP tool wiki_resolve_conflict (SUPERSEDE_PEER) on #{report['blockingConflictNodeId']}...")
        mcp_call(
            args.base_url,
            args.principal,
            4,
            "tools/call",
            {
                "name": "wiki_resolve_conflict",
                "arguments": {
                    "nodeId": report["blockingConflictNodeId"],
                    "strategy": "SUPERSEDE_PEER",
                    "healDownstreamStale": True,
                    "resolutionNote": "MCP Agent 自动确认启用新版规范替代旧版",
                },
            },
        )
        print("[mcp-agent] Conflict resolved! Re-running multi-channel consistency loop...")
        report, sql_count = invoke_consistency_run(5)

    # 3. Print Locked Authority Contract & A/B Consistency Scorecard
    contract = report["contract"]
    print(f"\n=== Locked AssetWiki Authority Contract (SQL executed={sql_count}, engine={report['providerUsed']}) ===")
    print(f"Authority Spec   : {contract['authorityBrandTitle']} [{contract['authorityBrandSlug']} v{contract['authorityBrandVersion']}]")
    print(f"Locked Color     : {contract['requiredPrimaryColorHex']}  (Forbidden/Superseded: {contract['forbiddenColors']})")
    print(f"Typography & WS  : {contract['requiredTypography']} | Whitespace >= {contract['minWhitespacePct']}%")
    print(f"Character Guard  : {contract['characterSlug']} | Required={contract['requiredCharacterAnchors']} | Forbidden={contract['forbiddenElements']}")

    print("\n=== Multi-Channel Deliverables & Deterministic Guardrail Audit ===")
    for d in report["deliverables"]:
        repair_tag = " [AUTO-REPAIRED AFTER DRIFT]" if d["autoRepairedByGuardrail"] else ""
        saved_tag = f" -> saved as {d['committedArtifactSlug']}" if d.get("committedArtifactSlug") else ""
        print(f"\n* Channel: {d['channelName']} | FinalConsistent={d['finalConsistent']} | Attempts={d['attemptCount']}{repair_tag}{saved_tag}")
        for att in d["attempts"]:
            status_str = "PASS (4/4)" if att["passedAllAssertions"] else "REJECTED BY GUARDRAIL"
            print(f"  - Attempt #{att['attemptNo']}: {status_str} | Color={att['appliedColorHex']} | WS={att['whitespacePct']}%")
            for ar in att["assertions"]:
                mark = "OK" if ar["passed"] else "FAIL"
                print(f"      [{mark}] {ar['ruleCode']}: {ar['diagnostic']} (observed: {ar['actualObserved']})")

    print("\n=== A/B Consistency Scorecard ===")
    print(f"AssetWiki-Constrained Agent : {report['constrainedConsistencyScorePct']}% consistent across {len(report['deliverables'])} channels")
    print(f"Unconstrained Baseline Agent: {report['unconstrainedConsistencyScorePct']}% consistent (colors drifted across {[b['driftedColorHex'] for b in report['unconstrainedBaseline']]})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
