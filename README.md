# CodeGuard —— Java 代码审查 Agent

> 面向 **Java Git 提交**的代码审查与回归验证项目：给定本机仓库和两个 Commit（Base / Target），
> 由 Agent 自主决定读哪些代码、追哪些调用方、跑哪些已有测试，在隔离容器里真实验证 Target 版本，
> 最后产出一份**可逐条回查到「提交 + 路径 + 行号 + 代码片段 + 测试结果」的报告**。
>
> 它不是"单次 LLM 总结 diff"，而是：**Agent 选行动，Java 定边界，Docker 给真结果。**

**技术栈**：`Java 17` · `Spring Boot 3.5` · `JGit` · `JavaParser/SymbolSolver` · `Node.js 24` · `TypeScript` · `Pi Agent Core` · `百炼 Qwen` · `Docker` · `Maven/JUnit`

**演示**：[🖥 落地页（docs/index.html）](docs/index.html) ｜ [📄 项目展示四件套](docs/项目展示.md) ｜ [🔁 C01 回放](docs/c01.html) ｜ [🔁 C07 回放](docs/c07.html)

## 🎬 在线演示

真实历史审查的静态回放页，点开即可看一次完整审查过程：

| 案例 | 内容 | 回放 |
|---|---|---|
| C01 · 金额阈值边界回归 | `amount >= 100` 改成 `> 100`，Agent 自己读到测试、在 Docker 里跑出 `expected: <true> but was: <false>` | [c01.html](docs/c01.html) |
| C07 · 跨文件契约审查 | 默认值变更破坏调用方契约，Agent 沿调用方取证并组织风险依据（contract-v1 策略） | [c07.html](docs/c07.html) |

每个回放页顶部带案例元信息条（考什么 / 期望 / 判分 / 请求数），正文包含：任务概况、状态时间线、
模型请求与 6 类工具调用的完整时间线（可展开入参/返回）、风险发现（可点击 Evidence ID 查看代码片段原文）、
真实测试执行记录、取证索引与报告原文。

> 🔧 **当前版本新增能力**（历史回放为 M6 / CR 时期的真实运行，未包含）：
> - **自研轻量会话树**：按文件级改动点分支调查，Branch Summary 与异常降级摘要回流主线（单改动点自动短路、验证收归主线）。[设计方案](docs/project/CodeGuard-SessionTree会话树与BranchSummary-设计方案.md) · [off/on 对比记录](docs/project/CodeGuard-SessionTree-对比记录.md)
> - **Steering / Follow-up 软引导**：轮次边界注入预算预警与重复检索纠偏，收敛后交付门禁补漏。[设计方案](docs/project/CodeGuard-Pi-Steering与FollowUp控制器-设计方案.md)

> 回放页由 [`replay/build_replay.py`](replay/build_replay.py) 从任务数据目录一键生成（见下文），数据全部内联在单个 HTML 里。

> 📦 完整展示材料（架构图 Mermaid / 真实报告样例 / 评测结果表 / 复现步骤）见 [docs/项目展示.md](docs/项目展示.md)。

## 它解决什么问题

普通 code review 靠人肉读 diff；单次 LLM 总结看不到 diff 之外的调用方和测试，还会"幻觉"自己验证过。
CodeGuard 把审查变成**可复现、可回查、带真实测试证据**的流程：

1. **按需取证** —— 模型看到上一步结果后，继续决定"读这个方法的实现 / 谁在调它 / 有没有相关测试"；
2. **受控验证** —— 模型选中的已有测试，在断网 Docker 容器里**真实执行**，拿到的是实际断言结果；
3. **可回查证据** —— 每条结论绑定 Evidence ID（commit + blob + 路径 + 行号），能一路追回代码原文。

## 架构

```mermaid
flowchart LR
    User["用户 / PowerShell"] --> API["Spring Boot 后端"]
    subgraph Local["本机"]
        subgraph Java["Java 17 后端"]
            API --> WF["ReviewWorkflow · 状态机与有界队列"]
            WF --> GIT["JGit 提交树取证"]
            WF -->|"每任务启动一个子进程"| Node["Node.js 24 子进程\nPi Agent Core + Pi AI"]
            Node -->|"本机 HTTP 工具回调"| TC["ReviewTools · 工具白名单与参数校验"]
            TC --> GIT
            TC --> IDX["JavaParser / SymbolSolver\n方法定位与引用查询"]
            TC --> VR["VerificationRunner\n有界测试队列"]
            VR --> DOCK["Docker 隔离容器\n离线 Maven / JUnit"]
            TC --> STORE["任务目录\n证据 / Trace / 报告"]
            WF --> STORE
            VR --> STORE
        end
    end
    Node <-->|"Chat Completions"| QW["百炼 Qwen（远端）"]
```

- **Java 是唯一常驻服务**：管任务、代码、证据、测试与报告校验；Node 是随任务启动的子进程，只跑 Agent 循环。
- **模型只决定"下一步查什么"，不决定"能执行什么"**：工具白名单、路径、testId、预算、超时全部由 Java 校验。
- **测试执行与审查解耦**：独立测试 worker 排队执行，审查 worker 不会循环等待。

## 六个工具

| 工具 | 职责 | 关键边界 |
|---|---|---|
| `getChangeSummary` | 分页查看变更文件与 diff | Java 分页，首页随任务下发 |
| `inspectCode` | 读 Base / Target 指定范围的代码片段 | 限路径、行数、字节；标注截断 |
| `findReferences` | 查某方法的调用点 | 输出 RESOLVED / CANDIDATE，不假装完整调用图 |
| `searchEvidence` | 在源码 / 测试中字面检索 | 限定标准源码根 |
| `runVerification` | 执行模型选中的已有测试 | **只能运行 Java 已返回的 testId**，固定 argv，容器断网 |
| `submitReview` | 提交结论与证据引用 | Java 校验结构、ID 真实性后才接受 |

> 会话树开启时，分支调查使用其中**四个只读工具 + `submitBranchSummary`**（结构化分支小结，branchId 由 Java 预分配并校验），验证统一由主线执行。

## 五个工程亮点

| 方向 | 解决的问题 |
|---|---|
| **Agent 自主审查** | 下一步查什么不能预先写死；模型按前一步结果选择行动 |
| **Context Engineering** | 全仓库太大、一页 diff 不够；方法/行窗口按需裁剪 + 自研会话树按文件级改动点分支调查、Branch Summary 回流主线，Evidence 保留可回查来源 |
| **Agent Harness** | 模型建议不能变成任意执行权；白名单 + 参数校验 + Docker 隔离 + 分层超时 + Steering 软预警纠偏 + Follow-up 交付门禁 |
| **异步 Workflow** | 长任务要可查询、可中断；状态机 + 幂等 + 两个有界 worker + 重启中断识别 |
| **Agent Evaluation** | 能跑通 ≠ 审查有用；固定 Git 夹具 + 同模型基线对照 + 保留误报/漏检与 Token/Trace 记录 |

## 评测结果（小样本，诚实口径）

6 个固定 Git 夹具案例，同一 Qwen 模型下对比"单次 LLM 基线"与"完整 Agent"（M6 记录）：

| 案例 | 预期事实 | 基线 | Agent |
|---|---|---|---|
| C01 金额阈值边界回归 | 等值测试在 Target 失败 | 检出 | 检出（真实跑出断言失败） |
| C02 删除空值短路 | 调用方可传空值 → NPE | 检出 | 检出（3 项测试 1 error） |
| C03 跨类默认值变化 | 静态跨类契约被破坏 | 漏检 | 漏检（探索不足） |
| C04 方法安全重命名 | 调用点同步修改、无缺陷 | 误报 | 零发现 |
| C05 等价条件重构 | 边界语义保持 | 零发现 | 零发现 |
| C06 仅测试重排 | 生产行为不变 | 零发现 | 零发现 |

- 严格缺陷检出 **2/3 vs 2/3**；正常误报 **1/3 vs 0/3**（小样本，不宣传为通用准确率）。
- Agent 主实验 6/6 完成、5 组测试真实执行、28/28 Evidence ID 可回查、11/11 finding 引用有效。
- 最新 CR 强化（contract-v1 策略）新增跨文件契约调查与风险依据结构化，历史最近一次回归：
  **Java 75 项 / Node 11 项 / 评测统计 6 项**全部通过。

> 逐案判分理由、每案 Token/耗时、AST vs FULL_FILE 对照与 CR 新四案（C07–C10）完整表格见 [docs/项目展示.md](docs/项目展示.md#3-评测结果表)。

## 仓库结构

```text
backend/           Java 17 + Spring Boot 后端（io.codeguard 包）
agent-runtime/     Node.js 24 + TypeScript Agent Runtime（Pi Agent Core）
runner/            Docker 测试镜像（离线 Maven/JUnit，run-tests.sh）
eval/              评测入口：夹具 bundle、案例/标签/判分、结果归档与统计脚本
docs/              GitHub Pages 根目录：index.html 落地页、c01/c07 回放页、
                   项目展示.md 与 project/（设计、实现记录与学习手册）
replay/            回放页生成器 build_replay.py 与案例元信息 cases-meta.json
scripts/           本机操作脚本（codeguard.ps1、prepare-cr.ps1）
```

## 范围与限制

- **只读**：不修改代码、不生成测试；只审查**标准单模块 Java 17 + Maven/JUnit 5** 仓库。
- 只运行 **Target 上已有的测试**；失败观察不单独归因于该提交（成对双版本验证是后续方向）。
- 引用解析是**有限静态分析**：动态派发、反射、Lombok、生成代码、外部依赖可能超出范围。
- 不做 RAG、长期 Memory、Agent 断点续跑；单实例部署，本机 token 不是多租户权限系统。
- 容器是执行隔离，不是对任意恶意仓库的形式化安全证明。

## 说明

- 模型：百炼 Qwen（OpenAI 兼容 Chat Completions），Agent 循环复用 [Pi Agent Core](https://github.com/earendil-works/pi) v1.5.1。
- 项目按 M1–M6 里程碑推进；设计、实现与验证记录见 `docs/project/`。
- 回放页与评测数据来自真实历史运行，**保留原始本机路径以保真**；不含任何密钥。
- 评测判分经作者逐案复核，绑定报告哈希；小样本，不宣传通用准确率。
