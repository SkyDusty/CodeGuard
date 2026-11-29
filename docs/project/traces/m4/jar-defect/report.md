# CodeGuard 审查报告

- 任务：`89e7938e-69dd-4d07-bf37-df851054fabc`
- 仓库：`C:\Users\skydusty\work\xm\backend\target\m2-fixture-adb5fb9ca22c4604a0ce4366ea6df297`
- Base：`a94695d4ea50e518f9a73a777df652ae8a1daa7a`
- Target：`f670468194f98320d3843126e4ac89235a03d74d`
- 结果：COMPLETED

DiscountPolicy.eligible 方法的折扣资格阈值从 &gt;= 100 变更为 &gt; 100。这一变更导致输入为 100 时不再符合资格，与现有测试 DiscountPolicyTest.includesThreshold 的预期行为（期望为 true）冲突，导致测试失败。

## 变更范围

- MODIFY `src/main/java/example/DiscountPolicy.java` Base LineRange[startLine=4, endLine=4] → Target LineRange[startLine=4, endLine=4]
- ADD `src/main/java/example/Added.java` Base null → Target LineRange[startLine=1, endLine=1]
- DELETE `src/main/java/example/Removed.java` Base LineRange[startLine=1, endLine=1] → Target null

其他变更路径（最多 100 项）：[]

## 真实取证索引

- 取证 `17339afa-0454-4aac-bef2-c2993b3ed5a2`：`src/main/java/example/DiscountPolicy.java:1-6`，TARGET `f670468194f98320d3843126e4ac89235a03d74d`
- 取证 `369187a6-3e5d-4972-a1ec-acaf7f632dde`：`src/main/java/example/DiscountPolicy.java:1-6`，BASE `a94695d4ea50e518f9a73a777df652ae8a1daa7a`
- 取证 `3a08d6bd-5897-4938-9c34-87fd6cd8957d`：`src/main/java/example/DiscountPolicy.java:4-4`，TARGET `f670468194f98320d3843126e4ac89235a03d74d`
- 取证 `8c16771f-caf7-4b0a-b633-ae48aa003879`：`src/test/java/example/DiscountPolicyTest.java:1-8`，TARGET `f670468194f98320d3843126e4ac89235a03d74d`
- 取证 `c2558b75-c00c-4979-bead-3401c6b6504e`：`src/main/java/example/DiscountPolicy.java:4-4`，BASE `a94695d4ea50e518f9a73a777df652ae8a1daa7a`

## 风险发现

### HIGH · 折扣阈值逻辑变更导致测试失败

将 eligible 方法的判断条件从 amount &gt;= 100 修改为 amount &gt; 100，改变了业务语义：金额为 100 时由合格变为不合格。现有测试明确验证了 100 应为合格，因此该变更破坏了原有契约。

验证状态：`TEST_FAILURE_OBSERVED`

- 变更 `c2558b75-c00c-4979-bead-3401c6b6504e`：`src/main/java/example/DiscountPolicy.java:4-4`，BASE `a94695d4ea50e518f9a73a777df652ae8a1daa7a`
- 变更 `3a08d6bd-5897-4938-9c34-87fd6cd8957d`：`src/main/java/example/DiscountPolicy.java:4-4`，TARGET `f670468194f98320d3843126e4ac89235a03d74d`
- 源码 `17339afa-0454-4aac-bef2-c2993b3ed5a2`：`src/main/java/example/DiscountPolicy.java:1-6`，TARGET `f670468194f98320d3843126e4ac89235a03d74d`
- 源码 `369187a6-3e5d-4972-a1ec-acaf7f632dde`：`src/main/java/example/DiscountPolicy.java:1-6`，BASE `a94695d4ea50e518f9a73a777df652ae8a1daa7a`
- 源码 `8c16771f-caf7-4b0a-b633-ae48aa003879`：`src/test/java/example/DiscountPolicyTest.java:1-8`，TARGET `f670468194f98320d3843126e4ac89235a03d74d`

验证 ID：[78ad1b29-e735-445e-8322-7001c15b2cb3]

## 实际测试观察

- `78ad1b29-e735-445e-8322-7001c15b2cb3`：TEST_FAILED，选中 [example.DiscountPolicyTest]，5231 ms；选中测试的 XML 记录了失败
  - `example.DiscountPolicyTest` tests=1 failures=1 errors=0 skipped=0；[includesThreshold: expected: &lt;true&gt; but was: &lt;false&gt;]

## 覆盖与限制

已检查变更文件 src/main/java/example/DiscountPolicy.java 的完整源码及对应的测试类 src/test/java/example/DiscountPolicyTest.java。未检查该方法在其他地方的调用情况（findReferences 未执行），但测试失败已证实行为变更与现有预期不符。

- 在线验证仅运行 Target；测试失败不单独证明由本次提交引入。
- 测试通过只覆盖所选测试；静态判断和严重程度仍需人工复核。
- 仅支持 Java 17 标准源码布局；引用可能是候选，片段可能裁剪；不审查 POM / 配置构建语义。
- 其他变更路径最多列出 100 项。
