#!/usr/bin/env python3
r"""CodeGuard 审查回放页生成器（零依赖，纯标准库）。

用法:
    python build_replay.py <任务数据目录> [--out out.html] [--title 标题]

任务数据目录 = 一次审查的数据目录（含 job.json / tool-trace.jsonl /
report.json / evidence/ / verifications/ 等），例如:
    ..\..\eval\results\ast-real\C01\agent
    ..\..\eval\contract\results\frozen-live\6-contract-v1\runs\C07\agent

生成的 HTML 是自包含单文件：全部数据内联、无外部资源、无后端、无 Key，
可直接放到 GitHub Pages / 任意静态托管上给人点开看。
"""

import argparse
import json
import os
import re
import sys
from datetime import datetime, timezone


# --------------------------------------------------------------------------
# 数据读取（所有读取都容错：文件缺失就跳过，不中断生成）
# --------------------------------------------------------------------------

def read_json(path):
    if not os.path.isfile(path):
        return None
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except Exception as e:
        return {"_readError": f"{os.path.basename(path)}: {e}"}


def read_jsonl(path):
    out = []
    if not os.path.isfile(path):
        return out
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                out.append(json.loads(line))
            except Exception:
                out.append({"_badLine": line[:200]})
    return out


# --------------------------------------------------------------------------
# 脱敏：去掉本机绝对路径（push 到 GitHub 前必须做）
# --------------------------------------------------------------------------

def redact_text(s):
    if not isinstance(s, str):
        return s
    if "\\" in s:
        s = s.replace("\\", "/")
    # 工作区根：C:/Users/<user>/work/xm/ -> （相对路径）
    s = re.sub(r"C:/Users/[^/]+/work/xm/", "", s)
    # 其余用户目录：C:/Users/<user>/ -> ~/
    s = re.sub(r"C:/Users/[^/]+/", "~/", s)
    return s


def redact(obj):
    if isinstance(obj, str):
        return redact_text(obj)
    if isinstance(obj, list):
        return [redact(x) for x in obj]
    if isinstance(obj, dict):
        return {k: redact(v) for k, v in obj.items()}
    return obj


# --------------------------------------------------------------------------
# 时间线归一化
# --------------------------------------------------------------------------

def ts_key(ts):
    return ts if isinstance(ts, str) else str(ts)


def build_timeline(tool_trace, agent_trace):
    """合并 Java 工具 Trace 与 Node 模型事件，按时间排序。"""
    events = []

    # Java 侧工具事件（tool-trace.jsonl）：event=tool_start / tool_end
    for e in tool_trace:
        if not isinstance(e, dict):
            continue
        events.append({
            "ts": e.get("ts"),
            "kind": "tool",
            "event": e.get("event"),
            "callId": e.get("callId"),
            "tool": e.get("tool"),
            "args": e.get("args"),
            "result": e.get("result"),
            "elapsedMillis": e.get("elapsedMillis"),
        })

    # Node 侧模型事件（agent-trace.jsonl）
    seen_tool_calls = set()
    for e in tool_trace:
        if isinstance(e, dict) and e.get("callId"):
            seen_tool_calls.add(e.get("callId"))

    for e in agent_trace:
        if not isinstance(e, dict):
            continue
        ev = e.get("event")
        if ev == "model_request":
            events.append({
                "ts": e.get("ts"), "kind": "model", "event": "model_request",
                "request": e.get("request"),
            })
        elif ev == "model_turn_end":
            events.append({
                "ts": e.get("ts"), "kind": "model", "event": "model_turn_end",
                "request": e.get("request"), "stopReason": e.get("stopReason"),
                "usage": e.get("usage"),
            })
        elif ev == "tool_start" and e.get("callId") not in seen_tool_calls:
            # 仅当 Java 侧没有该 callId 时才用 Node 侧事件兜底
            events.append({
                "ts": e.get("ts"), "kind": "tool", "event": "tool_start",
                "callId": e.get("callId"), "tool": e.get("name"),
                "args": None, "argsSummary": e.get("argsSummary"),
                "result": None, "elapsedMillis": None,
            })
        elif ev == "runtime_end":
            events.append({
                "ts": e.get("ts"), "kind": "runtime", "event": "runtime_end",
                "reason": e.get("reason"), "accepted": e.get("accepted"),
                "success": e.get("success"),
            })

    events.sort(key=lambda x: ts_key(x.get("ts") or ""))
    return events


# --------------------------------------------------------------------------
# 报告归一化：evidence / findings / verifications 统一成方便渲染的结构
# --------------------------------------------------------------------------

def normalize_finding(f):
    def ids(v):
        if v is None:
            return []
        out = []
        for x in v:
            out.append(x if isinstance(x, str) else (x.get("evidenceId") or x.get("verificationId") or str(x)))
        return out

    return {
        "title": f.get("title", ""),
        "severity": f.get("severity", "UNKNOWN"),
        "description": f.get("description", ""),
        "changeEvidence": ids(f.get("changeEvidence")),
        "codeEvidence": ids(f.get("codeEvidence")),
        "verificationIds": ids(f.get("verificationIds")),
        "validationStatus": f.get("validationStatus"),
        "rationale": f.get("rationale"),
    }


def build_payload(task_dir, meta=None, redact_flag=False):
    job = read_json(os.path.join(task_dir, "job.json"))
    report = read_json(os.path.join(task_dir, "report.json")) or \
        read_json(os.path.join(task_dir, "candidate-report.json"))
    runtime_stats = read_json(os.path.join(task_dir, "runtime-stats.json"))
    initial_summary = read_json(os.path.join(task_dir, "initial-summary.json"))
    agent_process = read_json(os.path.join(task_dir, "agent-process.json"))
    report_md = None
    md_path = os.path.join(task_dir, "report.md")
    if os.path.isfile(md_path):
        with open(md_path, encoding="utf-8") as f:
            report_md = f.read()

    tool_trace = read_jsonl(os.path.join(task_dir, "tool-trace.jsonl"))
    agent_trace = read_jsonl(os.path.join(task_dir, "agent-trace.jsonl"))
    workflow_trace = read_jsonl(os.path.join(task_dir, "workflow-trace.jsonl"))

    evidence_map = {}
    verif_map = {}
    if report:
        for ev in report.get("evidence", []) or []:
            if isinstance(ev, dict) and ev.get("evidenceId"):
                evidence_map[ev["evidenceId"]] = ev
        for v in report.get("verifications", []) or []:
            if isinstance(v, dict) and v.get("verificationId"):
                verif_map[v["verificationId"]] = v

    ev_dir = os.path.join(task_dir, "evidence")
    if os.path.isdir(ev_dir):
        for name in os.listdir(ev_dir):
            if name.endswith(".json"):
                d = read_json(os.path.join(ev_dir, name))
                if isinstance(d, dict) and d.get("evidenceId") and d["evidenceId"] not in evidence_map:
                    evidence_map[d["evidenceId"]] = d
    vf_dir = os.path.join(task_dir, "verifications")
    if os.path.isdir(vf_dir):
        for name in os.listdir(vf_dir):
            if name.endswith(".json"):
                d = read_json(os.path.join(vf_dir, name))
                if isinstance(d, dict) and d.get("verificationId") and d["verificationId"] not in verif_map:
                    verif_map[d["verificationId"]] = d

    findings = [normalize_finding(f) for f in (report or {}).get("findings", []) or []]

    # 案例元信息：按 reviewId 从 cases-meta.json 匹配
    meta_entry = None
    review_id = None
    if isinstance(job, dict):
        review_id = job.get("reviewId")
    if not review_id and isinstance(report, dict):
        review_id = report.get("reviewId")
    if meta and review_id:
        meta_entry = meta.get(review_id)

    payload = {
        "meta": {
            "generatedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "generator": "build_replay.py",
        },
        "metaEntry": meta_entry,
        "job": job,
        "report": report,
        "reportMd": report_md,
        "runtimeStats": runtime_stats,
        "initialSummary": initial_summary,
        "agentProcess": agent_process,
        "timeline": build_timeline(tool_trace, agent_trace),
        "workflowTrace": workflow_trace,
        "evidence": evidence_map,
        "verifications": verif_map,
        "findings": findings,
    }
    # 默认保留原始路径以保真；仅当显式传 --redact 时才脱敏（可选）
    return redact(payload) if redact_flag else payload


# --------------------------------------------------------------------------
# HTML 模板（自包含：内联 CSS + JS，无外部资源）
# --------------------------------------------------------------------------

TEMPLATE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>__TITLE__</title>
<style>
:root{
  --bg:#0f1420; --panel:#171e2e; --panel2:#1d2638; --border:#2a3550;
  --text:#e6ebf5; --muted:#8fa0bf; --accent:#4c8dff; --green:#3fce8f;
  --red:#ff6b6b; --amber:#ffc069; --mono:Consolas,"SF Mono",Menlo,monospace;
}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--text);
  font-family:-apple-system,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif;
  line-height:1.6;font-size:14px}
a{color:var(--accent);text-decoration:none}
a:hover{text-decoration:underline}
header{padding:20px 24px;border-bottom:1px solid var(--border);background:linear-gradient(180deg,#141b2d,#0f1420)}
header h1{margin:0 0 4px;font-size:20px}
header .sub{color:var(--muted);font-size:13px;word-break:break-all}
.layout{display:grid;grid-template-columns:430px 1fr;gap:16px;padding:16px 24px 40px;max-width:1500px;margin:0 auto}
@media(max-width:980px){.layout{grid-template-columns:1fr}}
.card{background:var(--panel);border:1px solid var(--border);border-radius:10px;margin-bottom:16px;overflow:hidden}
.card h2{margin:0;padding:10px 14px;font-size:14px;background:var(--panel2);border-bottom:1px solid var(--border)}
.card .body{padding:12px 14px}
.badge{display:inline-block;padding:1px 8px;border-radius:99px;font-size:11px;font-weight:600;letter-spacing:.3px}
.b-HIGH{background:rgba(255,107,107,.15);color:var(--red);border:1px solid rgba(255,107,107,.4)}
.b-MEDIUM{background:rgba(255,192,105,.15);color:var(--amber);border:1px solid rgba(255,192,105,.4)}
.b-LOW{background:rgba(76,141,255,.15);color:var(--accent);border:1px solid rgba(76,141,255,.4)}
.b-ok{background:rgba(63,206,143,.15);color:var(--green);border:1px solid rgba(63,206,143,.4)}
.b-fail{background:rgba(255,107,107,.15);color:var(--red);border:1px solid rgba(255,107,107,.4)}
.b-mut{background:rgba(143,160,191,.12);color:var(--muted);border:1px solid var(--border)}
.metastrip{display:flex;flex-wrap:wrap;gap:4px 14px;align-items:center;padding:10px 24px;border-bottom:1px solid var(--border);background:var(--panel2);font-size:13px}
.metastrip .mt{color:var(--muted)}
.metastrip .mv{font-weight:600}
.casebadge{padding:1px 10px;border-radius:6px;background:var(--accent);color:#fff;font-weight:700;font-size:12px}
table.kv{width:100%;border-collapse:collapse;font-size:13px}
table.kv td{padding:4px 6px;border-bottom:1px solid var(--border);vertical-align:top}
table.kv td:first-child{color:var(--muted);white-space:nowrap;width:110px}
.mono{font-family:var(--mono);font-size:12px;word-break:break-all}
.hash{font-family:var(--mono);font-size:12px;color:var(--accent)}
.timeline{display:flex;flex-direction:column;gap:8px}
.evt{background:var(--panel2);border:1px solid var(--border);border-radius:8px;padding:8px 10px;cursor:pointer}
.evt:hover{border-color:var(--accent)}
.evt .top{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.evt .time{color:var(--muted);font-size:11px;font-family:var(--mono)}
.evt .detail{display:none;margin-top:8px;border-top:1px dashed var(--border);padding-top:8px}
.evt.open .detail{display:block}
.icon{width:18px;text-align:center}
pre.code{background:#0a0e18;border:1px solid var(--border);border-radius:6px;padding:10px;overflow:auto;font-family:var(--mono);font-size:12px;line-height:1.5;margin:6px 0}
pre.code .ln{color:#5a6b8c;user-select:none;display:inline-block;width:34px;text-align:right;margin-right:12px}
pre.code .hl{background:rgba(255,192,105,.12);display:block}
.statebar{display:flex;flex-wrap:wrap;gap:6px;align-items:center}
.statechip{padding:2px 10px;border-radius:6px;font-size:12px;border:1px solid var(--border);background:var(--panel2)}
.statechip.s-COMPLETED{color:var(--green);border-color:rgba(63,206,143,.5)}
.statechip.s-FAILED{color:var(--red);border-color:rgba(255,107,107,.5)}
.statechip.s-VERIFYING{color:var(--amber);border-color:rgba(255,192,105,.5)}
.arrow{color:var(--muted)}
.chip{cursor:pointer;font-family:var(--mono);font-size:11px;padding:1px 7px;border-radius:5px;border:1px solid var(--accent);color:var(--accent);background:rgba(76,141,255,.08)}
.chip:hover{background:rgba(76,141,255,.2)}
.chip.v{color:var(--amber);border-color:var(--amber);background:rgba(255,192,105,.08)}
.chip.d{color:var(--muted);border-color:var(--border)}
.findings .f{border:1px solid var(--border);border-radius:8px;padding:12px;margin-bottom:12px;background:var(--panel2)}
.findings .f h3{margin:0 0 6px;font-size:14px}
.rationale td{font-size:13px}
.rationale td:first-child{color:var(--muted);white-space:nowrap;width:96px}
.limits{color:var(--muted);font-size:12px}
dialog{border:1px solid var(--border);border-radius:10px;background:var(--panel);color:var(--text);max-width:820px;width:92%}
dialog::backdrop{background:rgba(0,0,0,.55)}
dialog h3{margin:0 0 8px;font-size:14px}
dialog .close{float:right;cursor:pointer;color:var(--muted)}
summary{cursor:pointer;color:var(--accent)}
details{margin:6px 0}
</style>
</head>
<body>
<header>
  <h1>__TITLE__</h1>
  <div class="sub">CodeGuard 审查回放 · 数据由 build_replay.py 从历史任务目录生成 · 静态页面，无后端、无 API Key</div>
</header>
<div class="metastrip" id="metastrip" style="display:none"></div>
<div class="layout">
  <div>
    <div class="card"><h2>📋 任务概况</h2><div class="body" id="overview"></div></div>
    <div class="card"><h2>🔁 状态时间线</h2><div class="body" id="states"></div></div>
    <div class="card"><h2>🧭 模型请求与工具调用</h2><div class="body"><div class="timeline" id="timeline"></div></div></div>
  </div>
  <div>
    <div class="card"><h2>📝 审查结论</h2><div class="body" id="summary"></div></div>
    <div class="card"><h2>🚨 风险发现</h2><div class="body"><div class="findings" id="findings"></div></div></div>
    <div class="card"><h2>🧪 实际测试观察</h2><div class="body" id="verifications"></div></div>
    <div class="card"><h2>📖 真实取证索引</h2><div class="body" id="evidence"></div></div>
    <div class="card"><h2>🗒️ 报告原文 (report.md)</h2><div class="body" id="reportmd"></div></div>
  </div>
</div>
<dialog id="dlg"><span class="close" onclick="document.getElementById('dlg').close()">✕</span><h3 id="dlgTitle"></h3><div id="dlgBody"></div></dialog>

<script>
const DATA = __DATA__;

const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const short = (s, n=12) => s ? (s.length > n ? s.slice(0, n) + '…' : s) : '';
const fmtTime = ts => {
  if (!ts) return '';
  const d = new Date(ts);
  if (isNaN(d)) return esc(ts);
  return d.toLocaleTimeString('zh-CN', {hour12:false}) + '.' + String(d.getMilliseconds()).padStart(3,'0');
};
const dur = ms => {
  if (ms == null) return '';
  if (ms < 1000) return ms + ' ms';
  return (ms/1000).toFixed(1) + ' s';
};

function openDlg(title, bodyHtml) {
  document.getElementById('dlgTitle').textContent = title;
  document.getElementById('dlgBody').innerHTML = bodyHtml;
  document.getElementById('dlg').showModal();
}

function renderSnippet(ev, extra) {
  const lines = (ev.snippet || '').split('\n');
  const start = ev.startLine || 1;
  return '<pre class="code">' + lines.map((l, i) => {
    const isKey = extra && extra.keyLines && extra.keyLines.includes(start + i);
    return '<span class="' + (isKey ? 'hl' : '') + '"><span class="ln">' + (start + i) + '</span>' + esc(l) + '</span>';
  }).join('\n') + '</pre>';
}

function evidenceCardHtml(id) {
  const ev = DATA.evidence[id];
  if (!ev) return '<span class="mono">' + esc(id) + '</span> <span class="badge b-mut">记录缺失</span>';
  const range = (ev.startLine != null && ev.endLine != null) ? (ev.startLine + '-' + ev.endLine) : '—';
  const keyLines = ev.keyLines || [];
  return '<div style="margin-bottom:10px"><table class="kv"><tbody>'
    + '<tr><td>side</td><td><span class="badge ' + (ev.side === 'TARGET' ? 'b-ok' : 'b-mut') + '">' + esc(ev.side) + '</span></td></tr>'
    + '<tr><td>commit</td><td class="hash">' + esc(short(ev.commit, 40)) + '</td></tr>'
    + '<tr><td>path</td><td class="mono">' + esc(ev.path) + '</td></tr>'
    + '<tr><td>行范围</td><td class="mono">L' + esc(range) + (ev.truncated ? ' <span class="badge b-mut">截断</span>' : '') + '</td></tr>'
    + '<tr><td>blobId</td><td class="hash">' + esc(short(ev.blobId, 40)) + '</td></tr>'
    + '</tbody></table></div>' + renderSnippet(ev, {keyLines}) + (ev.fileLineCount ? '<div class="limits">文件总行数：' + esc(ev.fileLineCount) + '</div>' : '');
}

function verifCardHtml(id) {
  const v = DATA.verifications[id];
  if (!v) return '<span class="mono">' + esc(id) + '</span> <span class="badge b-mut">记录缺失</span>';
  const stCls = {PASSED:'b-ok', TEST_FAILED:'b-fail', TIMEOUT:'b-fail', INCONCLUSIVE:'b-mut'}[v.status] || 'b-mut';
  let rows = '';
  for (const c of v.classes || []) {
    rows += '<tr><td class="mono">' + esc(c.testId) + '</td><td>' + esc(c.tests) + '</td><td>' + esc(c.failures) + '</td><td>' + esc(c.errors) + '</td><td>' + esc(c.skipped) + '</td><td>' + esc((c.failureSummaries || []).join('；')) + '</td></tr>';
  }
  return '<div style="margin-bottom:8px"><span class="badge ' + stCls + '">' + esc(v.status) + '</span> '
    + '<span class="mono">' + esc(short(id, 18)) + '</span></div>'
    + '<table class="kv"><tbody>'
    + '<tr><td>选中测试</td><td class="mono">' + esc((v.selectedTestIds || []).join(', ')) + '</td></tr>'
    + '<tr><td>Target</td><td class="hash">' + esc(short(v.targetCommit, 40)) + '</td></tr>'
    + '<tr><td>耗时</td><td>' + esc(dur(v.elapsedMillis)) + '</td></tr>'
    + '<tr><td>原因</td><td>' + esc(v.reason) + '</td></tr>'
    + (v.limitation ? '<tr><td>限制说明</td><td class="limits">' + esc(v.limitation) + '</td></tr>' : '')
    + '</tbody></table>'
    + (rows ? '<table style="width:100%;border-collapse:collapse;font-size:12px;margin-top:8px"><thead><tr style="color:var(--muted)"><th style="text-align:left">测试类</th><th>tests</th><th>fail</th><th>err</th><th>skip</th><th style="text-align:left">失败摘要</th></tr></thead><tbody>' + rows + '</tbody></table>' : '')
    + (v.log ? '<details><summary>容器日志尾部</summary><pre class="code">' + esc(String(v.log).slice(-3000)) + '</pre></details>' : '');
}

// ---- 案例元信息 strip ----
(function renderMeta() {
  const m = DATA.metaEntry;
  const el = document.getElementById('metastrip');
  if (!m) return;
  el.style.display = 'flex';
  const vCls = {hit:'b-ok', miss:'b-fail', fp:'b-fail', ok:'b-ok'}[m.verdictClass] || 'b-mut';
  const rs = DATA.runtimeStats || {};
  let html = '<span class="casebadge">' + esc(m.caseId) + '</span>'
    + '<span style="font-weight:700">' + esc(m.title) + '</span>';
  if (m.taskType) html += '<span class="mt">任务类型：</span><span class="mv">' + esc(m.taskType) + '</span>';
  if (m.expectation) html += '<span class="mt">期望：</span><span class="mv">' + esc(m.expectation) + '</span>';
  if (m.verdict) html += '<span class="mt">结果：</span><span class="mv"><span class="badge ' + vCls + '">' + esc(m.verdict) + '</span></span>';
  if (m.judgment) html += '<span class="mt">' + esc(m.judgment) + '</span>';
  if (m.group) html += '<span class="mt">组别：</span><span class="mv">' + esc(m.group) + '</span>';
  if (rs.requests != null) {
    html += '<span class="mt">' + esc(rs.requests) + ' 次模型请求 · ' + (rs.toolCalls != null ? esc(rs.toolCalls) + ' 次工具调用 · ' : '') + (rs.elapsedMillis != null ? (rs.elapsedMillis/1000).toFixed(1) + ' s' : '') + '</span>';
  }
  if (m.link) html += '<span class="mt">原始数据：</span><span class="mono">' + esc(m.link) + '</span>';
  el.innerHTML = html;
})();

// ---- 概况 ----
(function renderOverview() {
  const job = DATA.job || {};
  const input = job.input || {};
  const rs = DATA.runtimeStats || {};
  const el = document.getElementById('overview');
  const state = job.state || (DATA.report && DATA.report.outcome) || '—';
  el.innerHTML = '<table class="kv"><tbody>'
    + '<tr><td>reviewId</td><td class="hash">' + esc(job.reviewId || (DATA.report && DATA.report.reviewId)) + '</td></tr>'
    + '<tr><td>状态</td><td><span class="badge ' + (state === 'COMPLETED' ? 'b-ok' : 'b-mut') + '">' + esc(state) + '</span>'
    + (job.failureReason ? ' <span class="limits">' + esc(job.failureReason) + '</span>' : '') + '</td></tr>'
    + '<tr><td>仓库</td><td class="mono">' + esc(input.repoPath || (DATA.report && DATA.report.repository)) + '</td></tr>'
    + '<tr><td>Base</td><td class="hash">' + esc(short(input.baseSha || (DATA.report && DATA.report.baseCommit), 40)) + '</td></tr>'
    + '<tr><td>Target</td><td class="hash">' + esc(short(input.targetSha || (DATA.report && DATA.report.targetCommit), 40)) + '</td></tr>'
    + '<tr><td>开始 / 完成</td><td class="mono">' + esc(fmtTime(job.startedAt)) + ' → ' + esc(fmtTime(job.finishedAt)) + '</td></tr>'
    + (rs.requests != null ? '<tr><td>模型请求 / 工具调用</td><td class="mono">' + esc(rs.requests) + ' / ' + esc(rs.toolCalls) + '</td></tr>' : '')
    + (rs.inputTokens != null ? '<tr><td>输入 / 输出 Token</td><td class="mono">' + esc(rs.inputTokens) + ' / ' + esc(rs.outputTokens) + '</td></tr>' : '')
    + (rs.elapsedMillis != null ? '<tr><td>总耗时</td><td>' + esc(dur(rs.elapsedMillis)) + '</td></tr>' : '')
    + '</tbody></table>';
})();

// ---- 状态时间线 ----
(function renderStates() {
  const wt = DATA.workflowTrace || [];
  const el = document.getElementById('states');
  if (!wt.length) { el.innerHTML = '<span class="limits">无 workflow-trace.jsonl</span>'; return; }
  let html = '<div class="statebar">';
  wt.forEach((e, i) => {
    if (i) html += '<span class="arrow">→</span>';
    html += '<span class="statechip s-' + esc(e.state) + '" title="' + esc(fmtTime(e.ts)) + '">' + esc(e.state) + '</span>';
  });
  html += '</div>';
  el.innerHTML = html;
})();

// ---- 时间线 ----
(function renderTimeline() {
  const el = document.getElementById('timeline');
  const tl = DATA.timeline || [];
  if (!tl.length) { el.innerHTML = '<span class="limits">无工具 Trace</span>'; return; }
  const icons = {
    model_request: '🤖', model_turn_end: '✅', tool_start: '🔧', tool_end: '⬅️', runtime_end: '🏁',
  };
  el.innerHTML = tl.map((e, i) => {
    const ico = icons[e.event] || '•';
    let title = '';
    if (e.kind === 'model') {
      if (e.event === 'model_request') title = '<b>模型请求 #' + esc(e.request) + '</b>';
      else title = '<b>第 ' + esc(e.request) + ' 轮结束</b> · stopReason=<span class="mono">' + esc(e.stopReason) + '</span>'
        + (e.usage ? ' · in=' + esc(e.usage.input) + ' out=' + esc(e.usage.output) : '');
    } else if (e.kind === 'tool') {
      title = '<b>' + esc(e.tool) + '</b> <span class="badge ' + (e.event === 'tool_start' ? 'b-mut' : 'b-ok') + '">' + esc(e.event) + '</span>';
      if (e.elapsedMillis != null) title += ' <span class="time">' + esc(dur(e.elapsedMillis)) + '</span>';
    } else {
      title = '<b>Runtime 退出</b> accepted=' + esc(e.accepted) + ' success=' + esc(e.success);
    }
    let detail = '';
    if (e.kind === 'tool') {
      if (e.args || e.argsSummary) {
        detail += '<div style="color:var(--muted);margin-bottom:4px">入参</div><pre class="code">' + esc(JSON.stringify(e.args || JSON.parse(e.argsSummary || '{}'), null, 1)) + '</pre>';
      }
      if (e.result) {
        const r = e.result;
        detail += '<div style="color:var(--muted);margin-bottom:4px">返回</div>';
        if (r.evidenceId) {
          detail += '<div class="chip" onclick="openDlg(\'Evidence ' + esc(short(r.evidenceId, 18)) + '\', evidenceCardHtml(\'' + esc(r.evidenceId) + '\'))">📄 ' + esc(r.path) + ' L' + esc(r.startLine) + '-' + esc(r.endLine) + '</div><br><br>';
        }
        if (r.verificationId) {
          detail += '<div class="chip v" onclick="openDlg(\'Verification ' + esc(short(r.verificationId, 18)) + '\', verifCardHtml(\'' + esc(r.verificationId) + '\'))">🧪 ' + esc(r.status) + '</div><br><br>';
        }
        if (r.accepted != null) {
          detail += '<span class="badge b-ok">报告已接受</span><br>';
        }
        detail += '<details><summary>完整返回 JSON</summary><pre class="code">' + esc(JSON.stringify(r, null, 2)) + '</pre></details>';
      }
    } else if (e.kind === 'model' && e.event === 'model_turn_end') {
      if (e.usage) detail = '<details><summary>usage JSON</summary><pre class="code">' + esc(JSON.stringify(e.usage, null, 2)) + '</pre></details>';
    }
    return '<div class="evt" onclick="this.classList.toggle(\'open\')"><div class="top"><span class="icon">' + ico + '</span>' + title + '<span class="time" style="margin-left:auto">' + esc(fmtTime(e.ts)) + '</span></div><div class="detail">' + detail + '</div></div>';
  }).join('');
})();

// ---- 结论 ----
(function renderSummary() {
  const el = document.getElementById('summary');
  const r = DATA.report || {};
  if (r.summary) {
    el.innerHTML = '<p style="margin:0 0 8px">' + esc(r.summary) + '</p>';
  } else {
    el.innerHTML = '<span class="limits">无结论文本</span>';
  }
  if (r.agentAnalysis) {
    el.innerHTML += '<details><summary>模型自述（agentAnalysis · 未核实）</summary>'
      + '<table class="kv"><tbody>'
      + '<tr><td>summary</td><td>' + esc(r.agentAnalysis.summary || '') + '</td></tr>'
      + '<tr><td>coverageNote</td><td>' + esc(r.agentAnalysis.coverageNote || '') + '</td></tr>'
      + '</tbody></table></details>';
  }
  if (r.changes && r.changes.length) {
    el.innerHTML += '<details><summary>变更范围（' + r.changes.length + ' 项）</summary><pre class="code">'
      + esc(r.changes.map(c => (c.type + ' ' + (c.path || '') + (c.baseRange ? '  Base L' + c.baseRange.startLine + '-' + c.baseRange.endLine : '') + (c.targetRange ? '  Target L' + c.targetRange.startLine + '-' + c.targetRange.endLine : '')).trim()).join('\n'))
      + '</pre></details>';
  }
  if (r.limitations && r.limitations.length) {
    el.innerHTML += '<div style="margin-top:8px" class="limits">⚠️ ' + esc(r.limitations.join('；')) + '</div>';
  }
})();

// ---- 风险发现 ----
(function renderFindings() {
  const el = document.getElementById('findings');
  const fs = DATA.findings || [];
  if (!fs.length) { el.innerHTML = '<span class="badge b-ok">零发现</span>'; return; }
  el.innerHTML = fs.map((f, i) => {
    let html = '<div class="f"><h3>' + esc(i + 1) + '. ' + esc(f.title) + ' &nbsp;<span class="badge b-' + esc(f.severity) + '">' + esc(f.severity) + '</span></h3>';
    html += '<p>' + esc(f.description) + '</p>';
    if (f.rationale && typeof f.rationale === 'object') {
      const rl = f.rationale;
      html += '<table class="kv rationale"><tbody>';
      for (const k of ['triggerCondition', 'expectedBehavior', 'actualBehavior', 'uncertainty', 'evidenceNote']) {
        if (rl[k]) html += '<tr><td>' + esc({triggerCondition:'触发条件', expectedBehavior:'预期行为', actualBehavior:'实际行为', uncertainty:'不确定性', evidenceNote:'证据说明'}[k] || k) + '</td><td>' + esc(rl[k]) + '</td></tr>';
      }
      const extra = Object.keys(rl).filter(k => !['triggerCondition','expectedBehavior','actualBehavior','uncertainty','evidenceNote'].includes(k));
      for (const k of extra) html += '<tr><td>' + esc(k) + '</td><td>' + esc(typeof rl[k] === 'string' ? rl[k] : JSON.stringify(rl[k])) + '</td></tr>';
      html += '</tbody></table>';
    }
    html += '<div style="margin:8px 0 4px;color:var(--muted);font-size:12px">变更证据：';
    html += (f.changeEvidence || []).map(id => '<span class="chip" onclick="openDlg(\'Evidence ' + esc(short(id,18)) + '\', evidenceCardHtml(\'' + esc(id) + '\'))">' + esc(short(id, 18)) + '</span>').join(' ') || '—';
    html += '</div><div style="margin:4px 0;color:var(--muted);font-size:12px">代码证据：';
    html += (f.codeEvidence || []).map(id => '<span class="chip" onclick="openDlg(\'Evidence ' + esc(short(id,18)) + '\', evidenceCardHtml(\'' + esc(id) + '\'))">' + esc(short(id, 18)) + '</span>').join(' ') || '—';
    html += '</div><div style="margin:4px 0;color:var(--muted);font-size:12px">验证记录：';
    html += (f.verificationIds || []).map(id => '<span class="chip v" onclick="openDlg(\'Verification ' + esc(short(id,18)) + '\', verifCardHtml(\'' + esc(id) + '\'))">' + esc(short(id, 18)) + '</span>').join(' ') || '—';
    if (f.validationStatus) html += ' <span class="badge b-mut">' + esc(f.validationStatus) + '</span>';
    html += '</div></div>';
    return html;
  }).join('');
})();

// ---- 验证 ----
(function renderVerifications() {
  const el = document.getElementById('verifications');
  const vs = Object.values(DATA.verifications || {});
  if (!vs.length) { el.innerHTML = '<span class="limits">本次审查未运行测试</span>'; return; }
  el.innerHTML = vs.map(v => verifCardHtml(v.verificationId)).join('<hr style="border:none;border-top:1px dashed var(--border);margin:12px 0">');
})();

// ---- 取证索引 ----
(function renderEvidence() {
  const el = document.getElementById('evidence');
  const evs = Object.values(DATA.evidence || {});
  if (!evs.length) { el.innerHTML = '<span class="limits">无证据记录</span>'; return; }
  evs.sort((a, b) => (a.path || '').localeCompare(b.path || '') || (a.side === b.side ? 0 : a.side === 'BASE' ? -1 : 1));
  el.innerHTML = '<table class="kv"><tbody>' + evs.map(ev =>
    '<tr><td>' + esc(short(ev.evidenceId, 18)) + '</td><td><span class="badge ' + (ev.side === 'TARGET' ? 'b-ok' : 'b-mut') + '">' + esc(ev.side) + '</span> <span class="mono">' + esc(ev.path) + ' L' + esc(ev.startLine) + '-' + esc(ev.endLine) + '</span> <span class="chip" style="float:right" onclick="openDlg(\'Evidence ' + esc(short(ev.evidenceId,18)) + '\', evidenceCardHtml(\'' + esc(ev.evidenceId) + '\'))">查看</span></td></tr>'
  ).join('') + '</tbody></table>';
})();

// ---- report.md ----
(function renderMd() {
  const el = document.getElementById('reportmd');
  if (!DATA.reportMd) { el.innerHTML = '<span class="limits">无 report.md</span>'; return; }
  el.innerHTML = '<pre class="code" style="white-space:pre-wrap">' + esc(DATA.reportMd) + '</pre>';
})();
</script>
</body>
</html>
"""


def main():
    ap = argparse.ArgumentParser(description="CodeGuard 审查回放页生成器")
    ap.add_argument("task_dir", help="任务数据目录（含 job.json / tool-trace.jsonl 等）")
    ap.add_argument("--out", default=None, help="输出 HTML 路径（默认：<task_dir>/replay.html）")
    ap.add_argument("--title", default="CodeGuard 审查回放", help="页面标题")
    ap.add_argument("--meta", default=None, help="cases-meta.json：按 reviewId 匹配的案例元信息")
    ap.add_argument("--redact", action="store_true", help="可选：脱敏本机绝对路径（默认关闭，保真优先）")
    args = ap.parse_args()

    task_dir = os.path.abspath(args.task_dir)
    out_path = args.out or os.path.join(task_dir, "replay.html")

    meta = None
    if args.meta:
        loaded = read_json(args.meta)
        if isinstance(loaded, dict):
            meta = loaded

    payload = build_payload(task_dir, meta, args.redact)
    data_json = json.dumps(payload, ensure_ascii=False, indent=0).replace("</", "<\\/")

    html = (TEMPLATE
            .replace("__TITLE__", args.title)
            .replace("__DATA__", data_json))

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as f:
        f.write(html)

    n_evt = len(payload["timeline"])
    n_ev = len(payload["evidence"])
    n_vf = len(payload["verifications"])
    n_f = len(payload["findings"])
    print(f"生成完成: {out_path}")
    print(f"  时间线事件 {n_evt} | 证据 {n_ev} | 验证记录 {n_vf} | 发现 {n_f} | 大小 {os.path.getsize(out_path)} B")


if __name__ == "__main__":
    main()
