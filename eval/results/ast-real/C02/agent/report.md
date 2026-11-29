# CodeGuard 审查报告

- 任务：`2becede1-6713-4cde-a9c2-f9cd7e8d9047`
- 仓库：`C:\Users\skydusty\work\xm\eval\work\scenarios`
- Base：`d8beef332276335e1e98619247652032fba3c3bc`
- Target：`a90e4c3064b07e93560441a3e42e409256151495`
- 结果：COMPLETED

本次提交修改了 `CustomerNames.displayName` 方法，移除了对输入参数 `raw` 的 null 检查（`raw == null ||`）。在 Base 版本中，null 输入会被安全处理并返回 "guest"；而在 Target 版本中，直接调用 `raw.isBlank()` 会在输入为 null 时抛出 `NullPointerException`。现有测试 `CustomerNamesTest.nullUsesGuest` 明确期望 null 输入返回 "guest"，验证结果显示该测试在 Target 版本中因 NPE 而报错。这是一个明显的行为回归风险。

## 变更范围

- MODIFY `src/main/java/example/CustomerNames.java` Base LineRange[startLine=5, endLine=5] → Target LineRange[startLine=5, endLine=5]

其他变更路径（最多 100 项）：[]

## 真实取证索引

- 取证 `06be5007-0ba6-4179-bade-71a40909559c`：`src/test/java/example/CustomerNamesTest.java:1-8`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 取证 `38bdf219-d19a-4b89-a0bf-075029d77460`：`src/main/java/example/CustomerNames.java:5-5`，BASE `d8beef332276335e1e98619247652032fba3c3bc`
- 取证 `3e7c7bc3-7f81-457d-bf94-70bb7e102daf`：`src/main/java/example/CustomerNames.java:1-20`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 取证 `8150129e-f66b-4a9a-b9b3-b5fe8631062a`：`src/main/java/example/CustomerNames.java:5-5`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 取证 `9640db39-2c85-4d4c-b29b-cb619c3e1dee`：`src/main/java/example/CustomerNames.java:1-20`，BASE `d8beef332276335e1e98619247652032fba3c3bc`

## 风险发现

### HIGH · 移除 null 检查导致 NullPointerException

在 `displayName` 方法中移除了 `raw == null` 检查。当传入 null 时，Target 代码执行 `raw.isBlank()` 会抛出 NullPointerException，而 Base 代码会返回 "guest"。这破坏了原有的空值安全契约，并导致现有单元测试失败。

验证状态：`TEST_FAILURE_OBSERVED`

- 变更 `8150129e-f66b-4a9a-b9b3-b5fe8631062a`：`src/main/java/example/CustomerNames.java:5-5`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`
- 源码 `3e7c7bc3-7f81-457d-bf94-70bb7e102daf`：`src/main/java/example/CustomerNames.java:1-20`，TARGET `a90e4c3064b07e93560441a3e42e409256151495`

验证 ID：[20160370-3961-420d-9dfe-7d3ff5a6d7bb]

## 实际测试观察

- `20160370-3961-420d-9dfe-7d3ff5a6d7bb`：TEST_FAILED，选中 [example.CustomerNamesTest]，5873 ms；选中测试的 XML 记录了失败
  - `example.CustomerNamesTest` tests=3 failures=0 errors=1 skipped=0；[nullUsesGuest: Cannot invoke "String.isBlank()" because "raw" is null]

## 覆盖与限制

已审查 `CustomerNames.java` 的完整上下文及变更行。已搜索并运行了相关的单元测试类 `CustomerNamesTest`。验证结果显示 `nullUsesGuest` 测试失败，证实了行为差异。未检查 `displayName` 方法在其他非测试源码中的调用情况（未使用 findReferences），因此无法评估对生产环境其他模块的具体影响范围，但基于单元测试的失败和公共方法的语义变化，判定为高风险。

- 在线验证仅运行 Target；测试失败不单独证明由本次提交引入。
- 测试通过只覆盖所选测试；静态判断和严重程度仍需人工复核。
- 仅支持 Java 17 标准源码布局；引用可能是候选，片段可能裁剪；不审查 POM / 配置构建语义。
- 其他变更路径最多列出 100 项。
