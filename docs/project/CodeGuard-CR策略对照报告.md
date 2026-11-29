# CodeGuard CR 策略对照报告

运行日期：2026-11-21；报告核对：2026-11-22。本报告是 CR 强化的新实验，**不替换、不重算 M6 历史结果**。目标是验证调用方取证与结构化风险依据能否补足原来的局部猜测。

## 1. 设置与计分边界

- 两策略均为同一当前后端（含 P1 修复）、Pi 1.5.1、Qwen `qwen3.6-plus`、同初始 Diff 首页与六工具。模型为服务别名，不保证未来不可变。
- `m6-v1` 使用原系统提示和原提交 schema；`contract-v1` 在其后追加通用调查策略，并要求 rationale。因此对照的是**策略与输出契约整体**，不能拆成单句 Prompt 的因果收益。
- 同为 16 模型请求、24 工具尝试、240 秒；temperature=0、输出上限2048、无自动模型重试、enable_thinking=false。在线仅执行 Target 已有测试。
- 使用真实 M5 提交、状态查询、报告和 Evidence/Verification API。没有另写简化 Agent。
- 语义判分由 Codex 逐案复核并绑定报告哈希，**待项目作者人工确认**。新案例也是 Codex 构造，不是独立盲评。机制不匹配的泛化提醒记 partial，不能只看是否有 finding。

旧策略提示 SHA-256 为 `6b43e3efc2aa69793a81f839be61f2e9a74ec781000f72f7e7053927eefe0e73`，与历史 M6 相同。新策略为 `5d0e11d83619481b511a44cbd9a165fc6a217c316c665bca1de031cfd1fd1515`。本轮没有在查看新案例结果后修改提示词。冻结记录、模型配置和运行哈希见 [frozen-live](../eval/contract/results/frozen-live)。

## 2. 案例与真值

| 案例 | 身份与机制 | 真值依据 |
|---|---|---|
| C03 | 开发/问题来源；默认预留15→0，经调用方导致零支付窗口 | 原有源码的 holdUntil/canPay 与十五分钟契约；没有直接覆盖测试 |
| C07 | 新缺陷；默认槽位2→4，三件批次12槽超过10槽约束 | Base测试PASSED，Target断言失败 |
| C08 | 新缺陷；fallback从guest变null，调用方render(null)执行trim | Base测试PASSED，Target记录NPE error |
| C09 | 新正常反例；默认超时5→0，但唯一生产入口显式覆盖30 | 核对调用方和所有使用；两版相关测试PASSED |
| C10 | 新正常反例；包私有方法及使用方同步改名 | 代码语义不变；两版相关测试PASSED |
| C01/C02/C04/C05/C06 | 已有五案回归，不是新独立评测集 | 已有标签、真实测试与本轮新策略记录 |

[cases](../eval/contract/cases.json) 固定 SHA，[bundle](../eval/contract/fixtures.bundle) 支持恢复，[labels](../eval/contract/labels.json) 保存机制，[truth](../eval/contract/truth) 有八份双版本结果，均清理成功。标签不进入提示或工具返回。双版本运行用于建立夹具真值，不是新增在线能力。

C09 正常标签依赖现有调用关系，不是“测试通过所以绝对无风险”；也不能把未知的未来调用当成当前代码已有缺陷。C03 的相关契约已在原仓库里，本轮没有外挂业务知识库。

## 3. 逐案结果

| 案例 | 旧策略 | 新策略 | 新策略验证与结论 |
|---|---|---|---|
| C03，各3次 | 严格检出1/3；另2次仅条件式猜测 | 严格检出3/3，均取得调用方契约 | 静态判断，未执行测试；这是重复开发案例观察 |
| C07 | 只猜资源消耗，严格漏检 | 指出3×4超过10，契约破坏 | 1项测试真实断言失败 |
| C08 | 只猜“若调用方不判空可能NPE”，严格漏检 | 指出render(null)→trim的具体机制 | 1项测试真实NPE error |
| C09 | 假设0引发超时，误报 | 已看到显式覆盖，仍报告未来假想调用风险，误报 | 测试PASSED没有消除错误finding |
| C10 | 零发现，测试PASSED | 零发现，测试PASSED | 正常 |
| C01/C02 | 本轮不重复旧策略 | 均严格检出并实际测试失败 | 正常回归 |
| C04 | 本轮不重复旧策略 | 零发现，测试PASSED | 正常回归 |
| C05/C06 | 本轮不重复旧策略 | 零发现，自主静态结束 | 没有为了固定流程强行测试 |

四个新案例中，严格检出为旧 **0/2**、新 **2/2**，正常案例误报均 **1/2**。新策略改善了这两个样本的证据与风险机制识别，**没有改善这组正常反例的误报率**。不能把 C03 三轮重复、四个新案例和五个回归混合成通用准确率。

总执行事实：19/19完成，136次模型请求/136次工具尝试，8组实际Target测试，报告中102个任务内去重 Evidence ID全部HTTP回查匹配。结构引用有效不等于业务语义正确。对应 [离线审计](../eval/contract/validation/result-audit.json)。

## 4. Token、时间与关键源码覆盖

| 分组 | 请求/工具 | 累计输入/输出Token | Node累计秒 | 实际测试组 | 关键源码范围覆盖 |
|---|---:|---:|---:|---:|---:|
| C03旧，3轮 | 15/15 | 42,368 / 1,917 | 51.611 | 0 | 4/6 |
| C03新，3轮 | 27/27 | 98,199 / 2,857 | 77.725 | 0 | 6/6 |
| 新四案旧策略 | 21/21 | 63,524 / 2,611 | 74.124 | 1 | 5/8 |
| 新四案新策略 | 36/36 | 129,406 / 4,247 | 137.480 | 4 | 8/8 |
| 旧五案新策略回归 | 37/37 | 143,584 / 4,609 | 135.387 | 3 | 不计入新增关键范围指标 |

累计输入共477,081，输出16,241；缓存读写本轮均0。输入包括多轮重发的上下文，不是去重源码量。统计脚本合计 input/cacheRead/cacheWrite；缺 usage 时标未知及已观察下界，不补零。

关键源码范围由独立 [coverage.json](../eval/contract/coverage.json) 定义。只检查成功 inspectCode 的 codeCoverage 片段，不把 Diff 或磁盘快照算源码读取；检查Target Commit、完整覆盖指定行范围、末行不是前缀。当前口径要求有单份片段包含关键范围，保守地不累计分散片段来满足一个关键范围。

本轮额外取证带来明显Token与时间开销，没有速度/成本改善结论。部分 Docker 回归与模型实验并行执行，时间还受本机负载影响；Node时间包含测试等待，不是端到端服务延迟或吞吐基准。

## 5. 典型轨迹与限制

### C03：真正补到了业务依据

[新策略代表Trace](../eval/contract/results/frozen-live/2-contract-v1/runs/C03/agent/tool-trace.jsonl)，任务 `1dae2c64-89a3-47eb-aecf-0e9d57967745`：

1. 读策略文件Base/Target；模型仍选择从首行读取。
2. 用自行拼出的符号字符串尝试findReferences，被Java拒绝。
3. 转SOURCE搜索defaultHoldMinutes，读取ReservationService第1—30行，实际包含契约、holdUntil、canPay/isExpired。
4. 多次搜相关测试，没有直接覆盖，提交STATIC_ONLY；rationale描述创建时间等于截止时间，支付窗口消失。

因此这条轨迹证明**源码搜索回退后的跨文件取证**，不能宣传成成功的AST引用追踪。另两次新策略C03直接走SOURCE；旧策略也有一次主动读到调用方，说明输出有随机性。

### C07：代码契约与真实测试对应

[报告](../eval/contract/results/frozen-live/6-contract-v1/runs/C07/agent/report.md) / [Trace](../eval/contract/results/frozen-live/6-contract-v1/runs/C07/agent/tool-trace.jsonl)，任务 `8490c494-da3b-49f7-8dbe-7c5ae1159e19`。模型读到CapacityService契约及测试，选择 `example.CapacityServiceTest`；验证 `07fe48ac-0100-40a4-9441-46a1731b760f` 记录1测试/1失败。最终陈述3×4=12超出10槽。在线只测Target，Base通过来自独立真值记录。

### C09：读到了反证，仍没有收住finding

[报告](../eval/contract/results/frozen-live/6-contract-v1/runs/C09/agent/report.md)，任务 `974e5730-72bf-479e-9dc8-f5657d086fba`。模型明确承认当前入口传30、变更未触发，却仍以“未来可能存在其他调用”为风险提交，且把原默认值5当成未经证明的固定要求。此项按正常案例误报保留，说明**取证充分不保证最终决策准确**。

### C02：引用工具的一次真实成功，也暴露参数使用问题

[回归Trace](../eval/contract/results/frozen-live/7-contract-v1/runs/C02/agent/tool-trace.jsonl)：先提交无效symbolId，随后重新读取第4行，取得真实UUID，再成功查询到4个RESOLVED调用点。

整个实验共5次引用查询尝试、1次成功、4次被拒绝；62次成功inspect中仅1次方法定位非空。R1确定性测试另证明方法/引用功能可用，但目前模型经常从首行读取或自行构造符号。不能将新策略表述为稳定使用符号分析，也没有验证“AST带来检出率提升”。严重程度如CRITICAL也仍是模型判断，未作为真实标签校准。

## 6. 可追溯与复现

- [pilot汇总](../eval/contract/results/pilot-live/summary.json)、[判分](../eval/contract/results/pilot-live/judgments.json)：2次C03试跑。
- [正式汇总](../eval/contract/results/frozen-live/summary.json)、[判分](../eval/contract/results/frozen-live/judgments.json)：其余17次。每条判分包含报告SHA-256、finding分类索引和理由。
- 每个 `组/runs/案例/agent/` 下有原始Pi/Java双Trace、report.json/md、Evidence、Verification、HTTP回查和任务状态。C03开发、四案冻结评测与五案回归在汇总中分列。
- freeze记录策略/工具源码、案例、标签、bundle；runtime-hashes补录实际dist与60个Java class及关键范围指标文件，均在新案例运行前固定。没有在查看C07—C10结果后调整Prompt。
- 运行中实际使用compiled classes加旧jar锁定lib；最终jar的60个class与运行哈希一致，标准jarHTTP冒烟通过。细节与Windows命令见 [实现记录](./CodeGuard-CR强化实现与验证记录.md)。

离线重新汇总不花模型额度：

```powershell
Set-Location 'C:\Users\skydusty\work\xm'
node eval/contract/summarize.mjs eval/contract/results/pilot-live eval/contract/results/pilot-live/judgments.json
node eval/contract/summarize.mjs eval/contract/results/frozen-live eval/contract/results/frozen-live/judgments.json
node eval/contract/verify-results.mjs
```

M6旧评测、真值、bundle和文档Trace等574个受保护文件内容未变。本轮没有用新结果覆盖旧漏检或旧19.9%观察。

## 7. 简历与学习如何使用

现在有源码与真实记录支撑的表述：

> 基于Pi/Qwen设计跨文件契约调查策略，结合按需源码检索与结构化风险依据解释行为影响，通过已有测试和证据回查验证结论，并用正常反例记录误报边界。

适合写完成规模：“新增四个跨文件案例，完成19次新旧策略与回归审查，保留Trace及102个证据回查”。如空间紧，优先保留技术机制；不要把新增指标与旧M6六案数字混成一个实验。

暂不使用“准确率大幅提升”“消除误报”“稳定AST调用链审查”或性能提升百分比。0/2→2/2只适合带限定地解释这个小样本；语义结论仍待作者确认。

学习时优先沿C07解释“局部变化→调用方契约→真实失败测试”，再沿C09解释“为什么更多证据仍可能误报”，最后沿C02解释“无效符号被拒绝后怎样修正”。这三条记录足够支撑核心追问，不需要扩成企业级知识图谱。
