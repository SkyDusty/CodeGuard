# CodeGuard · Session Tree 对比记录（off / on）

> 用途：sessionTree 关闭/开启的真实模型对照，供面试复盘。**3–5 案不做显著性结论**，只记录"链路跑通 + 观察 + 边界"。
> 跑法：同一终端先后执行（`-SessionTree` 开关已显式落值，无环境变量残留）：

```powershell
# off（基线）
.\eval\Invoke-Evaluation.ps1 -Mode agent -Variant AST -Strategy contract-v1 -Cases 'C01,C03,C07,C09,C10' -Out eval/results/sessiontree-off
# on
.\eval\Invoke-Evaluation.ps1 -Mode agent -Variant AST -Strategy contract-v1 -Cases 'C01,C03,C07,C09,C10' -SessionTree -Out eval/results/sessiontree-on
```

## 逐案对照表

| 案例 | 文件改动数 | 分支数 | 是否短路 | 降级/skipped | 完成 | 检出/漏检/误报 | 请求 | 工具 | 输入 Token | 耗时 | 备注 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| C01 金额阈值 | 3 | | | | | | | | | | Policy + Added/Removed 噪声 |
| C03 探索不足 | 1 | | | | | | | | | | 单文件，短路 |
| C07 跨文件契约 | 1 | | | | | | | | | | 单文件，短路（**不练分支**） |
| C09 正常反例 | 1 | | | | | | | | | | 单文件，短路 |
| C10 重命名 | 2 | | | | | | | | | | 唯一"真"多文件案例 |

> 「分支数 / 是否短路 / 降级或 skipped」从各 run 的 `agent-trace.jsonl` 里 `branch_start / branch_skipped / branch_end` 事件统计；「完成/检出/请求/工具/token/耗时」从 `runtime-stats.json` 与判分记录取。

## 关键发现（如实记录）

- **单文件提交会短路**：C03/C07/C09 的文件改动数均为 1，`changePoints.length<=1` 自动走单线——on 与 off 行为一致，**不触发分支**。它们只能验证"短路正确 + 无回归"，证明不了分支价值。
- **C01 有 3 个文件（含 2 个 ADD/DELETE 噪声空类）**：on 会开 3 个分支，其中 2 个调查的是与风险无关的空类增删——能练分支调度与降级，但"分支数与有效调查数"不相等。
- **C10 是唯一"真"多文件案例**（LeasePolicy + LeaseService 2 文件同步改名）：2 个分支，正常零发现。
- **结论性观察**：现有 fixture 的缺陷模式是"单文件改动 + 风险在调用方"，而"按文件级改动点开分支"天然只对多文件提交有意义。要真正展示分支的调查价值，需要一个**多文件缺陷 fixture**（如一个 commit 改 2–3 个文件、各自有独立风险且带跨文件影响），见"后续"。

## 结论与边界

- 完成率：off ___/N，on ___/N（链路跑通与否）。
- 检出/误报：off ___，on ___（**样本太小，不写"检出率提升"**）。
- Token/耗时：on 相比 off 约 ____（分支 system prompt 重发 + 小结生成的预期成本，如实报）。
- 边界：单文件案例 off==on 是**预期行为**（短路），不是分支失效；分支收益未在本 fixture 集上被证明。

## 后续（可选）

新增一个多文件缺陷 fixture（建议 `eval/fixtures/multi.bundle`，2–3 个文件各自改动 + 一处跨文件契约破坏），补进 `eval/cases.json` 与 labels，再跑 off/on 对比——只有这样的案例能证明"分支枚举改动点 → 逐点调查 → 减少漏检"的价值，支撑简历里"会话树"一句的可信度。
