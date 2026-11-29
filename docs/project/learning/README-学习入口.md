# CodeGuard 完整学习资料入口

更新：2026-11-22。面向已有 Java/Spring 基础、由 Codex 协助完成主体开发、需要独立讲解和维护项目的读者。

这套教材覆盖当前系统的主链路与核心模块，不要求背下每个工具参数。学习是否完成，用“能解释、能回查、能复现、能定位问题”衡量。推荐每章先读原理，再在 IDE 打开指定文件，最后做练习；不要连续背诵所有面试答案。

## 1. 版本与证据约定

当前服务默认使用 **contract-v1**；Pi 原生循环、六工具、HTTP 回调、Docker Runner、文件持久化保持原架构。报告包含 P1 修复后的事实覆盖字段，以及 CR 强化增加的 `rationale`。

资料中的证据分三类：

- **当前源码**：证明程序怎样实现，不自动证明每次模型都能正确使用。
- **确定性测试**：稳定验证边界、并发和异常；受控模型不能冒充真实 Qwen。
- **历史真实运行**：证明当时发生过什么。M6 与后来的 CR 实验分开，不把新代码套进旧报告。

本次编写教材只读取源码和既有记录，没有重跑付费模型、Docker 评测，也没有修改业务代码或标签。历史最近一次 CR 验证为 Java 75 项、Node 11 项、评测统计 6 项通过，详见 [CR 实现记录](C:/Users/skydusty/work/xm/docs/CodeGuard-CR强化实现与验证记录.md)。这些不是本次文档工作的新增测试结果。

## 2. 阅读顺序

| 顺序 | 教材 | 学完后应能完成 |
|---|---|---|
| 1 | [00 项目全景与学习导航](C:/Users/skydusty/work/xm/docs/learning/00-项目全景与学习导航.md) | 不看类图讲清用户输入、模型、工具、测试、报告 |
| 2 | [01 Agent 原理与系统主链路](C:/Users/skydusty/work/xm/docs/learning/01-Agent原理与系统主链路.md) | 沿一次 Tool Calling 解释 Java → Node/Pi → Qwen → Java |
| 3 | [02 Git、AST、Context 与证据](C:/Users/skydusty/work/xm/docs/learning/02-Git变更分析与上下文证据.md) | 解释提交一致性、方法定位、候选引用、P1 覆盖事实 |
| 4 | [03 Harness 与隔离验证](C:/Users/skydusty/work/xm/docs/learning/03-Harness与Docker测试验证.md) | 解释 testId 为什么安全、测试通过为什么不能只看退出码 |
| 5 | [04 异步 Workflow 与可靠性](C:/Users/skydusty/work/xm/docs/learning/04-异步Workflow与任务可靠性.md) | 画等待图，解释幂等、发布顺序和重启中断 |
| 6 | [07 跨文件契约审查专题](C:/Users/skydusty/work/xm/docs/learning/07-跨文件契约审查策略与真实案例.md) | 用 C07 讲成功机制，用 C09 讲误报边界 |
| 7 | [05 Agent Evaluation](C:/Users/skydusty/work/xm/docs/learning/05-Agent评测与效果解读.md) | 区分完成率、检出、证据有效率和 Token 口径 |
| 8 | [08 动手复现与排障](C:/Users/skydusty/work/xm/docs/learning/08-动手复现与调试排障.md) | 独立提交、查询、回查，并定位一类失败 |
| 9 | [06 简历逐条讲解与追问](C:/Users/skydusty/work/xm/docs/learning/06-CodeGuard简历逐条讲解与面试追问.md) | 将机制、记录和边界压缩成自己的表达 |

编号 06 保留已有文件名；07 是后续 CR 强化专题，因此建议在 05 前阅读。00/01/06 已补充版本说明，历史 C01 和 M6 统计仍按原实验解释。

```mermaid
flowchart LR
    A["00 全景"] --> B["01 Agent 主链路"]
    B --> C["02 提交与证据"]
    C --> D["03 受控执行"]
    B --> E["04 任务可靠性"]
    C --> F["07 契约调查"]
    D --> F
    F --> G["05 评测"]
    E --> H["08 动手复现"]
    G --> H
    H --> I["06 面试表达"]
```

## 3. 一张调用地图

```text
用户 / PowerShell
  ReviewJobController.submit
    ReviewWorkflow.submit → JobStore.create → 审查线程池
      ReviewWorkflow.run
        M2Review.open → GitReview.load → JavaCodeIndex
        ReviewSession.configureStrategy
        AgentProcess.run → Node full-review-main
          runFullReview → Pi Agent → Pi AI → Qwen
            模型提出工具调用
              requestReviewTool → ReviewToolsController.execute
                ReviewWorkflow.execute → ReviewSession.execute
                  取证：M2Review / EvidenceStore
                  验证：VerificationTasks → VerificationRunner → Docker
                  提交：ReviewSession.submit → candidate-report.json
          Runtime 成功退出
        ReviewSession.publish → report.md / report.json
        ReviewJob.complete → job.json=COMPLETED
用户查询 report / evidence / verifications
```

注意：报告发布在 `AgentProcess.run` 成功分支中触发；图中顺序表示调用关系，不是 Workflow 再发布第二次。

## 4. 必须掌握、建议理解、了解即可

| 深度 | 要求 |
|---|---|
| 必须掌握 | 谁选工具；谁执行；版本绑定；证据与判断区别；测试状态与任务状态区别；三重完成门槛；为何线程池不循环等待；评测的分母 |
| 建议理解 | symbolId/testId 的产生；HTTP 错误如何回到模型；范围裁剪；Future 取消；原子文件替换；Prompt/schema 哈希 |
| 了解即可 | JGit pack 编码；JavaParser 全部 AST 节点；Pi SSE 解析；容器内核细节；不支持的复杂 Maven 布局 |

五个值得反复练习的案例：C01 学完整闭环；C02 学 null 风险与范围记录；C03 学探索不足；C07 学跨文件契约与测试；C09 学“读到反证仍会误报”。

## 5. 核心源码索引

| 模块 | 优先文件与方法 |
|---|---|
| 服务入口 | [ReviewJobController](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewJobController.java)：submit/status/report |
| Agent 生命周期 | [AgentProcess](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/AgentProcess.java)：run；[full-review.ts](C:/Users/skydusty/work/xm/agent-runtime/src/full-review.ts)：runFullReview |
| 策略与模型 | [review-prompt.ts](C:/Users/skydusty/work/xm/agent-runtime/src/review-prompt.ts)：reviewStrategy；[qwen.ts](C:/Users/skydusty/work/xm/agent-runtime/src/qwen.ts)：createQwen |
| 工具边界 | [ReviewSession](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewSession.java)：execute/verify/submit/publish |
| Git/AST | [GitReview](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/GitReview.java)：load；[JavaCodeIndex](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/JavaCodeIndex.java)：locate/references/search |
| 范围与证据 | [M2Review](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/M2Review.java)：inspect；[ReviewReport](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewReport.java)：CodeCoverage.from |
| 测试执行 | [VerificationRunner](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/VerificationRunner.java)：run；[SurefireReports](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/SurefireReports.java)：parse |
| 生命周期 | [ReviewWorkflow](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewWorkflow.java)：submit/run；[ReviewJob](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewJob.java)：move/complete |
| 评测 | [eval/run.mjs](C:/Users/skydusty/work/xm/eval/run.mjs)、[contract/summarize.mjs](C:/Users/skydusty/work/xm/eval/contract/summarize.mjs)、[contract/verify-results.mjs](C:/Users/skydusty/work/xm/eval/contract/verify-results.mjs) |

旧类名 M2/M4 表示演进来源，不意味着生产链路只停留在那个阶段。优先读生产入口，不必先重走全部历史里程碑。

## 6. 交给导师的学习成果

不要只交“已读完”。每轮带一份可检查的成果：

1. 一张标明线程/进程和决策者的调用图。
2. 一条 callId 从模型工具事件到 Java 结果的回查。
3. 一份 Evidence 的 Commit 原文核对。
4. 一份 TEST_FAILED 但任务 COMPLETED 的解释。
5. C07 与 C09 的判断对照，包括支持证据和反证。
6. 一次自己运行的日志与失败排查记录；没有运行就标“阅读历史记录”。

达到以上六点后，再用自己的语言讲简历。项目已有能力不等于个人已经掌握，不必声称全部独立编码。

