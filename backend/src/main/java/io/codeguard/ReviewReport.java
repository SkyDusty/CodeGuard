package io.codeguard;

import java.util.List;
import java.util.Comparator;

/** ID 和定位由 Java 回填；模型只提交语义判断，不提交测试状态。 */
record ReviewReport(String reviewId, String repository, String baseCommit, String targetCommit,
                    String outcome, String summary, List<GitReview.Change> changes,
                    List<String> otherChangedPaths, List<EvidenceStore.Evidence> evidence, List<Finding> findings,
                    List<VerificationView> verifications, String coverageNote, List<String> limitations,
                    List<EvidenceStore.Evidence> diffEvidence, List<CodeCoverage> codeCoverage, AgentAnalysis agentAnalysis) {
    enum Severity { LOW, MEDIUM, HIGH, CRITICAL }
    enum Validation { STATIC_ONLY, TEST_PASSED, TEST_FAILURE_OBSERVED, VERIFICATION_INCONCLUSIVE }
    record Submission(String summary, List<FindingInput> findings, String coverageNote) {}
    /** 模型自述只作为分析说明，不能作为 Java 已验证的覆盖事实。 */
    record AgentAnalysis(String summary, String coverageNote, boolean coverageClaimsVerified) {}
    record CodeRead(String evidenceId, int startLine, int endLine, boolean truncated, boolean partialLastLine) {}
    record CodeCoverage(GitReview.Side side, String commit, String path, int fileLineCount,
                        List<CodeRead> reads, boolean completeFile) {
        static CodeCoverage from(GitReview.Source source, List<EvidenceStore.Evidence> evidence) {
            var reads = evidence.stream().map(item -> {
                String completeLines = String.join("\n", source.lines().subList(item.startLine() - 1, item.endLine()));
                return new CodeRead(item.evidenceId(), item.startLine(), item.endLine(), item.truncated(),
                        !item.snippet().equals(completeLines));
            }).sorted(Comparator.comparingInt(CodeRead::startLine).thenComparingInt(CodeRead::endLine)
                    .thenComparing(CodeRead::evidenceId)).toList();
            // 合并同版本的真实读取范围；有缺口或末行仅前缀时，不能宣称完整文件。
            int through = 0;
            for (var read : reads) {
                if (read.startLine() <= through + 1) {
                    through = Math.max(through, read.endLine() - (read.partialLastLine() ? 1 : 0));
                }
            }
            var first = evidence.get(0);
            return new CodeCoverage(first.side(), first.commit(), source.path(), source.lines().size(), reads,
                    !reads.isEmpty() && through == source.lines().size());
        }
    }
    record FindingInput(String title, Severity severity, String description, List<String> changeEvidenceIds,
                        List<String> codeEvidenceIds, List<String> verificationIds, Rationale rationale) {}
    /** 这是模型的风险依据，结构有效不意味着语义已由 Java 证明。 */
    record Rationale(String triggerCondition, String expectedBehavior, String actualBehavior, String uncertainty) {}
    record Finding(String title, Severity severity, String description,
                   List<EvidenceStore.Evidence> changeEvidence, List<EvidenceStore.Evidence> codeEvidence,
                   List<String> verificationIds, Validation validationStatus, Rationale rationale) {}
    record VerificationView(String verificationId, String targetCommit, List<String> selectedTestIds,
                            VerificationResult.Status status, int exitCode, long elapsedMillis,
                            List<VerificationResult.TestClass> classes, String reason, String limitation) {
        static VerificationView from(VerificationResult result) {
            return new VerificationView(result.verificationId(), result.targetCommit(), result.selectedTestIds(),
                    result.status(), result.exitCode(), result.elapsedMillis(), result.classes(), result.reason(),
                    "仅运行 Target；通过只覆盖所选测试，失败不单独证明由本次提交引入");
        }
    }

    String markdown() {
        var text = new StringBuilder("# CodeGuard 审查报告\n\n");
        text.append("- 任务：`").append(reviewId).append("`\n- 仓库：`").append(safe(repository))
                .append("`\n- Base：`").append(baseCommit).append("`\n- Target：`").append(targetCommit)
                .append("`\n- 结果：").append(outcome).append("\n\n## Java 事实摘要\n\n").append(safe(summary)).append("\n\n");
        text.append("## 变更范围\n\n");
        for (var change : changes) {
            text.append("- ").append(change.type()).append(" `").append(safe(change.path()))
                    .append("` Base ").append(change.baseRange()).append(" → Target ")
                    .append(change.targetRange()).append('\n');
        }
        text.append("\n其他变更路径（最多 100 项）：").append(safe(otherChangedPaths.toString())).append("\n\n");
        text.append("## Git Diff 片段（不计入源码读取）\n\n");
        for (var item : diffEvidence) { appendEvidence(text, "变更", item); }
        text.append("\n## Java 已验证的源码读取范围\n\n").append(safe(coverageNote)).append("\n\n");
        if (codeCoverage.isEmpty()) { text.append("没有通过 inspectCode 成功返回的源码。\n\n"); }
        for (var file : codeCoverage) {
            text.append("- ").append(file.side()).append(" `").append(file.commit()).append("` · `")
                    .append(safe(file.path())).append("` · 文件总行数：").append(file.fileLineCount())
                    .append(" · ").append(file.completeFile() ? "完整文件" : "局部文件").append('\n');
            for (var read : file.reads()) {
                text.append("  - `").append(read.evidenceId()).append("`：").append(read.startLine()).append("–")
                        .append(read.endLine()).append(" 行；范围裁剪=").append(read.truncated())
                        .append("；末行仅前缀=").append(read.partialLastLine()).append('\n');
            }
        }
        text.append("\n## Agent 风险判断（语义需复核）\n\n");
        if (findings.isEmpty()) {
            text.append("本次未提交有足够证据的风险发现，不能据此保证所有改动无风险。\n\n");
        }
        for (var finding : findings) {
            text.append("### ").append(finding.severity()).append(" · ").append(safe(finding.title()))
                    .append("\n\n").append(safe(finding.description())).append("\n\n验证状态：`")
                    .append(finding.validationStatus()).append("`\n\n");
            for (var evidence : finding.changeEvidence()) { appendEvidence(text, "变更", evidence); }
            if (finding.rationale() != null) {
                var r = finding.rationale();
                text.append("\n风险依据（模型分析，语义需复核）：\n\n- 触发条件：").append(safe(r.triggerCondition()))
                    .append("\n- 预期行为：").append(safe(r.expectedBehavior()))
                    .append("\n- 实际行为：").append(safe(r.actualBehavior()))
                    .append("\n- 不确定性：").append(safe(r.uncertainty())).append('\n');
            }
            for (var evidence : finding.codeEvidence()) { appendEvidence(text, "源码", evidence); }
            text.append("\n验证 ID：").append(finding.verificationIds()).append("\n\n");
        }
        text.append("## 实际测试观察\n\n");
        if (verifications.isEmpty()) { text.append("未执行测试。\n\n"); }
        for (var verification : verifications) {
            text.append("- `").append(verification.verificationId()).append("`：").append(verification.status())
                    .append("，选中 ").append(verification.selectedTestIds()).append("，")
                    .append(verification.elapsedMillis()).append(" ms；").append(safe(verification.reason())).append('\n');
            for (var test : verification.classes()) {
                text.append("  - `").append(test.testId()).append("` tests=").append(test.tests())
                        .append(" failures=").append(test.failures()).append(" errors=").append(test.errors())
                        .append(" skipped=").append(test.skipped()).append("；")
                        .append(safe(test.failureSummaries().toString())).append('\n');
            }
        }
        if (agentAnalysis != null) {
            text.append("\n## Agent 分析说明（未经核实）\n\n")
                    .append("以下是模型原始摘要和覆盖自述，不作为已验证的读取或测试事实；请以上方 Java 记录为准。\n\n")
                    .append("摘要：\n\n").append(quote(agentAnalysis.summary())).append("\n\n覆盖自述：\n\n")
                    .append(quote(agentAnalysis.coverageNote())).append("\n\n");
        }
        text.append("## 固定限制\n\n");
        for (String limitation : limitations) { text.append("- ").append(limitation).append('\n'); }
        return text.toString();
    }

    private static void appendEvidence(StringBuilder text, String kind, EvidenceStore.Evidence evidence) {
        text.append("- ").append(kind).append(" `").append(evidence.evidenceId()).append("`：`")
                .append(safe(evidence.path())).append(":").append(evidence.startLine()).append("-")
                .append(evidence.endLine()).append("`，").append(evidence.side()).append(" `")
                .append(evidence.commit()).append("`\n");
    }

    // Markdown 是本地阅读产物，避免模型文本被当作原始 HTML。
    private static String safe(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String quote(String value) {
        return "> " + safe(value).replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\n> ");
    }
}
