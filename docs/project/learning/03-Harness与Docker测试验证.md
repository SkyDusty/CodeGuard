# 03｜Harness、受控选测与 Docker 隔离验证

前置：01 的工具调用和 02 的版本证据。目标：从“模型说运行测试”走到“Java 能解释实际运行了什么、结果为什么这样分类”。

## 1. 为什么 Maven 也属于不可信代码执行【必须掌握】

JUnit 测试可读文件、联网、创建进程；Maven 构建插件也可以在测试开始前执行代码。因此仅限制测试类名，不能保证整个构建安全。把未知仓库的 `mvn test` 放在宿主运行，再解析结果，是把执行权限交给仓库。

CodeGuard 将控制面留在宿主：Java 确定任务、选择、容器参数和结果。仓库构建在隔离容器内执行。它是单机项目的受控执行边界，不是可抵御所有恶意代码的企业级沙箱。

## 2. Harness 有三层，不是一个神奇类【必须掌握】

| 层 | 机制 | 原生能力与自研职责 |
|---|---|---|
| Pi/Node | schema、beforeToolCall、finishTurn、AbortSignal、事件 | SDK 调用与循环原生；项目定义工具、预算、终止条件 |
| Java | 工具分发、任务绑定、参数/ID 校验、testId 集合、截止时间 | CodeGuard 业务约束；不能只相信模型或 TS 类型 |
| Docker/操作系统 | 用户、挂载、网络、资源、进程和容器终止 | 真实执行隔离；提示词不提供这些保障 |

`review-tools.ts` 只暴露六工具，无 shell、任意网络、任意任务切换工具。`requestReviewTool` 将当前 reviewId 绑定在 URL，参数不能覆盖它。Spring 监听 127.0.0.1，接口校验本机 token；工具白名单最终由 Java switch 执行路径限制。

这是本机信任边界，不是多用户权限系统：操作者拥有本机 token，本地文件也不是防操作者篡改的加密审计账本。

## 3. 为什么只接受 testId【必须掌握】

模型可提议“运行这个测试”，不能提议“执行这段命令”。

调用路径：

```text
searchEvidence(TESTS)
  → ReviewSession.returnedTests 登记真正返回过的测试类
runVerification(testIds, hypothesis, evidenceIds)
  → 检查 returnedTests、证据类型与任务
  → 排序去重 testIds，查同任务结果缓存
  → M2Review.verificationInput 再检查 Target 和测试发现
  → VerificationRunner 固定 Docker 命令
```

[ReviewSession.verify](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/ReviewSession.java) 的关键限制：

```java
if (!returnedTests.containsAll(tests)) {
    throw new IllegalArgumentException("testId 必须先由 TESTS 检索返回");
}
List<String> key = tests.stream().distinct().sorted().toList();
VerificationResult result = runs.get(key);
```

最多一次选 3 个类、一个任务验证 3 组不同选择。重复同一集合复用已保存结果；顺序改变不重复运行。hypothesis 用于说明为什么选测，不参与命令拼接，也不证明测试与风险真的相关。

`M2Review.verificationInput` 限制类名格式、检查发现集合、Target SHA 和快照完整性。两次检查目的不同：Session 保证“模型见过的候选”，Runner 输入边界保证“提交中真实存在的测试”。测试发现只支持有限 JUnit 5 `@Test` 类，不是全生态测试发现器。

## 4. 容器究竟怎样运行【必须掌握】

入口：[VerificationRunner.run/createCommand](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/VerificationRunner.java)。

1. 先校验输入，再创建 verificationId 和初始执行记录。
2. 解析本地镜像到 image ID，运行时 `--pull=never`，不临时下载。
3. 创建专属容器，用只读 bind mount 把当前 Target 快照挂到 /input。
4. 容器入口将 pom/src 复制到 /work/project，将预热依赖复制到 /work/m2。
5. 执行固定离线 Maven 测试。
6. stdout 返回 XML 的 TAR 数据，stderr 返回日志。
7. Java 有界解析、分类，finally 清理容器，保存最终 VerificationResult。

```mermaid
flowchart LR
    J["Java：testId / Target"] --> R["Runner"]
    S["本任务 Target snapshot"] -->|只读挂载| I["/input"]
    I -->|容器内复制| W["/work/project tmpfs"]
    M["镜像预热依赖"] --> K["/work/m2"]
    W --> T["离线 Maven / JUnit"]
    K --> T
    T -->|stdout TAR XML| P["Java SurefireReports"]
    T -->|stderr| L["有界日志"]
    P --> V["VerificationResult"]
    R --> C["finally 清理"]
```

[run-tests.sh](C:/Users/skydusty/work/xm/runner/run-tests.sh) 中的实际命令：

```sh
mvn -B -o -N -s /opt/codeguard/settings.xml \
    -Dmaven.repo.local=/work/m2 "-Dtest=$1" \
    -Dsurefire.failIfNoSpecifiedTests=true -DfailIfNoTests=true \
    -Dmaven.test.skip=false -DskipTests=false test >&2 || status=$?
```

`$1` 来自 Java 校验过的类名列表，不是模型给的 shell 文本；-o 是离线，-N 是非递归构建。当前支持预热依赖覆盖的标准单模块夹具；缺新依赖应返回受限，不偷偷联网或改在宿主执行。

镜像由 [Dockerfile](C:/Users/skydusty/work/xm/runner/Dockerfile) 的受控 seed POM 预热。**构建镜像可以联网下载可信依赖，执行被审查仓库时断网**，这两个时间点不要混淆。

## 5. 隔离参数各解决什么问题【建议理解】

| 实际参数/实现 | 目的与限制 |
|---|---|
| `--user 1000:1000` | 非 root 运行；宿主 Docker daemon 仍由可信 Java 操作 |
| `--network none` | 不给容器外部网络；容器内部 loopback 不是外网 |
| `--read-only`、/input readonly | 镜像根与原始快照不可写 |
| /work 512m、/tmp 64m tmpfs | 为构建提供有限可写空间，退出即消失 |
| `--cpus 2 --memory 2g --memory-swap 2g --pids-limit 128` | 控制计算、内存与进程数量 |
| cap-drop ALL、no-new-privileges | 减少权限与提权机会 |
| 固定挂载、无 socket/用户目录 | 不向仓库暴露 Docker 控制面和本地凭证 |
| 不传 Key/token；Docker CLI 环境还主动移除两者 | 模型凭证不是测试所需输入 |
| 执行 timeout，finally rm --force --volumes | 无论成功、失败或超时都尝试回收 |

Docker CLI 进程继承宿主环境，不等于容器自动继承所有环境；当前也不通过 -e 传模型 Key。不要简化成“只要断网就不会泄密”，挂载限制同样关键。

## 6. 退出码为什么不够【必须掌握】

退出码 0 只能说明进程自称成功。它可能没有找到测试、所有测试 skipped，或者报告来自错误的类。非 0 也可能是编译失败或依赖缺失，而非业务断言失败。

[SurefireReports.parse](C:/Users/skydusty/work/xm/backend/src/main/java/io/codeguard/SurefireReports.java) 检查：

- 有界 TAR 直接在内存解析，拒绝非法路径/链接，不解压到宿主。
- XML 禁 DTD/外部实体，避免把报告解析变成额外文件或网络访问。
- 报告类集合必须**恰好等于**选择集合，无重复、无额外测试类。
- tests/failures/errors/skipped 与 testcase 子节点计数相符。
- 每个选中类确实执行 tests>0，且没有 skipped。
- 最后与退出码联合判定。

| XML 与退出事实 | 状态 |
|---|---|
| 所选类实际执行，无失败/错误，退出0 | PASSED |
| 所选类实际执行，有 failure/error，且退出非0 | TEST_FAILED |
| 执行超过时限 | TIMEOUT |
| 无报告、缺类、全跳过/部分跳过、依赖/编译失败、计数或退出码冲突等 | INCONCLUSIVE |

目前采取保守策略：如果一个选择集合只执行到部分测试，即使已有某个失败，也优先归为无法可靠完成这组验证。清理失败也会使结果降为 INCONCLUSIVE。

**诚实边界：** XML 和日志仍由容器里的构建产生，不是对蓄意伪造测试报告的独立证明；JUnit 断言也不证明产品需求正确。该机制解决当前项目中的常见判定错误，不是通用形式化验证。

## 7. 超时与清理为什么分开【建议理解】

杀掉宿主的 `docker start --attach` 客户端，不保证容器停止。因此超时后必须按已登记的专属容器名执行清理。

Runner 在容器创建前写初始记录，避免服务崩溃后完全不知道资源名字。finally 暂时清除线程中断标志以尝试清理，再恢复标志；重复打断清理线程可能让回收也失败，故上层取消路径避免反复中断。

总任务时限默认 240 秒；Runner 的执行上限 120 秒；验证 HTTP 等待至多 200 秒并受任务剩余时间限制。镜像检查、创建、读输出、清理还有各自短时限。**120 秒不是从提交 API 起算的总耗时 SLA。**

## 8. 一份真实失败怎样成为报告【必须掌握】

[C07 验证记录](C:/Users/skydusty/work/xm/eval/contract/results/frozen-live/6-contract-v1/runs/C07/agent/verifications/07fe48ac-0100-40a4-9441-46a1731b760f.json) 对应：

- reviewId：`8490c494-da3b-49f7-8dbe-7c5ae1159e19`。
- 选择 `example.CapacityServiceTest`。
- 当前 Target 测试 1 项，failure 1 项。
- 风险机制：默认2改4，3件批次需要12槽，超过10槽契约。
- Java 报告为当前版本观察到失败，而不是声称在线已验证 Base。

[新夹具真值](C:/Users/skydusty/work/xm/eval/contract/truth) 的 Base PASSED 来自独立评测标签建立；不能混进在线工具的执行历史。

测试失败是审查获得了有效观察，Agent 可以据此完成报告。所以 `TEST_FAILED` 与任务 `COMPLETED` 并不矛盾。

## 9. 测试、练习与表达

优先打开：

- [VerificationSelectionTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/VerificationSelectionTest.java)：非法选择在启动前拒绝。
- [SurefireReportsTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/SurefireReportsTest.java)：缺失选择、构建失败、冲突退出码、XML 边界。
- [VerificationRunnerDockerTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/VerificationRunnerDockerTest.java)：真实正常/缺陷、未选中测试、隔离、超时清理。
- [ReviewSessionTest](C:/Users/skydusty/work/xm/backend/src/test/java/io/codeguard/ReviewSessionTest.java)：任务证据绑定与验证复用。

小练习：读 `requiresActualSelectedTestsAndConsistentExitCode` 和 `distinguishesAssertionFailureFromBuildFailureAndConflictingSuccess`，分别写出退出0、退出非0仍不能判定通过/业务缺陷的例子。

面试表达要点：模型决定验证假设与候选选择；Java 将选择变为固定权限；Docker 隔离执行；XML 与退出码给出运行观察；报告保留不能证明的部分。不要只背“Docker 更安全”。

