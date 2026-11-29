# CodeGuard 审查报告

- 任务：`6d7e6d3c-0ccf-4b95-975f-289a548c7815`
- 仓库：`C:\Users\skydusty\work\xm\eval\work\scenarios`
- Base：`d8beef332276335e1e98619247652032fba3c3bc`
- Target：`a90e4c3064b07e93560441a3e42e409256151495`
- 结果：COMPLETED

本次提交修改了 `CustomerNames.displayName` 方法，移除了对输入参数 `raw` 的 null 检查（`raw == null ||`）。在 Base 版本中，null 输入会被安全处理并返回 "guest"；而在 Target 版本中，直接调用 `raw.isBlank()` 会在输入为 null 时抛出 `NullPointerException`。现有的单元测试 `nullUsesGuest` 明确期望 null 输入返回 "guest"，但在 Target 环境下运行失败，证实了这一行为回归。这是一个高风险变更，破坏了方法的空值安全性契约。

## 变更范围

- MODIFY `src/main/java/example/CustomerNames.java` Base LineRange[startLine=5, endLine=5] → Target LineRange[startLine=5, endLine=5]

其他变更路径（最多 100 项）：[]

## 真实取证索引

- 取证 `3c22dc37-5407-41ee-9abc-70897328a652`：`src/test/java/example/CustomerNamesTest.java:1-8`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 取证 `66d13b86-689a-49ba-bbc6-6340e8a79dee`：`src/main/java/example/CustomerNames.java:5-5`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 取证 `8e6fda05-0950-448b-b8be-b8cf280a1291`：`src/main/java/example/CustomerNames.java:1-63`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 取证 `b33e2e42-347d-41e3-af1b-fb188c8f549d`：`src/main/java/example/CustomerNames.java:1-63`，BASE `d8beef332276335e1e98619247652032fba3c3bc`
- 取证 `d20b01a1-b6d4-4248-a04a-e21a9f37bfa6`：`src/main/java/example/CustomerNames.java:5-5`，BASE `d8beef332276335e1e98619247652032fba3c3bc`

## 风险发现

### CRITICAL · 移除 null 检查导致 NullPointerException

在 `CustomerNames.displayName` 中移除了 `raw == null` 检查。当传入 null 时，Target 代码执行 `raw.isBlank()` 抛出 NPE，而 Base 代码返回 "guest"。这违反了方法的健壮性设计，并导致现有测试 `nullUsesGuest` 失败。

验证状态：`TEST_FAILURE_OBSERVED`

- 变更 `d20b01a1-b6d4-4248-a04a-e21a9f37bfa6`：`src/main/java/example/CustomerNames.java:5-5`，BASE `d8beef332276335e1e98619247652032fba3c3bc`
- 变更 `66d13b86-689a-49ba-bbc6-6340e8a79dee`：`src/main/java/example/CustomerNames.java:5-5`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 源码 `b33e2e42-347d-41e3-af1b-fb188c8f549d`：`src/main/java/example/CustomerNames.java:1-63`，BASE `d8beef332276335e1e98619247652032fba3c3bc`
- 源码 `8e6fda05-0950-448b-b8be-b8cf280a1291`：`src/main/java/example/CustomerNames.java:1-63`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`

验证 ID：[9da31d2b-050a-4a4c-9d1c-2ba546bd8c7c]

## 实际测试观察

- `9da31d2b-050a-4a4c-9d1c-2ba546bd8c7c`：TEST_FAILED，选中 [example.CustomerNamesTest]，5847 ms；选中测试的 XML 记录了失败
  - `example.CustomerNamesTest` tests=3 failures=0 errors=1 skipped=0；[nullUsesGuest: Cannot invoke "String.isBlank()" because "raw" is null]

## 覆盖与限制

已审查 `CustomerNames.java` 的完整源码及变更行。已搜索并运行了相关的单元测试类 `CustomerNamesTest`。未检查其他可能调用 `displayName` 的地方，因为当前的单元测试失败已经足以证明行为回归。未覆盖范围：项目中其他可能依赖 `displayName` 处理 null 值的模块。

- 在线验证仅运行 Target；测试失败不单独证明由本次提交引入。
- 测试通过只覆盖所选测试；静态判断和严重程度仍需人工复核。
- 仅支持 Java 17 标准源码布局；引用可能是候选，片段可能裁剪；不审查 POM / 配置构建语义。
- 其他变更路径最多列出 100 项。
