package io.codeguard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 一个前台审查任务的工具边界。Pi 决定调用顺序，Java 维护可引用的事实。 */
final class ReviewSession {
    private final M2Review review;
    private final EvidenceStore evidence;
    private final Path repository;
    private final VerificationRunner runner;
    private final int maxTools;
    private final Instant deadline;
    private final ObjectMapper json;
    private final VerificationTasks verificationTasks;
    private final ReviewJob job;
    private final Set<String> changeIds = new HashSet<>();
    private final Set<String> codeIds = new HashSet<>();
    private final Set<String> returnedTests = new HashSet<>();
    private final Map<List<String>, VerificationResult> runs = new LinkedHashMap<>();
    private final Set<String> verificationIds = new HashSet<>();
    private final Set<String> validBranchIds = new HashSet<>();
    private final Set<String> closedBranchIds = new HashSet<>();
    private final Object auditLock = new Object();
    private final Object cancellationLock = new Object();
    private volatile ReviewReport candidate;
    private volatile boolean closed;
    private volatile Thread verificationThread;
    private int calls;
    private String strategy = "m6-v1";

    // 必须在启动 Agent 前由服务端选择；工具参数不能改变策略。
    synchronized void configureStrategy(String value) {
        if (calls != 0 || accepted() || closed) { throw new IllegalStateException("REVIEW_ALREADY_STARTED"); }
        strategy = validateStrategy(value);
    }
    static String validateStrategy(String value) {
        if (!Set.of("m6-v1", "contract-v1").contains(value)) { throw new IllegalArgumentException("INVALID_REVIEW_STRATEGY"); }
        return value;
    }
    String strategy() { return strategy; }

    ReviewSession(M2Review review, EvidenceStore evidence, Path repository, VerificationRunner runner,
                  int maxTools, Instant deadline, ObjectMapper json) {
        this(review, evidence, repository, runner, maxTools, deadline, json, null, null);
    }

    ReviewSession(M2Review review, EvidenceStore evidence, Path repository, VerificationRunner runner,
                  int maxTools, Instant deadline, ObjectMapper json, VerificationTasks verificationTasks, ReviewJob job) {
        this.review = review;
        this.evidence = evidence;
        this.repository = repository.toAbsolutePath().normalize();
        this.runner = runner;
        this.maxTools = maxTools;
        this.deadline = deadline;
        this.json = json;
        this.verificationTasks = verificationTasks;
        this.job = job;
    }

    String id() { return review.id(); }
    String contextMode() { return review.contextMode(); }
    Path directory() { return evidence.task(id()); }
    Instant deadline() { return deadline; }
    boolean accepted() { return candidate != null; }
    boolean noJavaChanges() { return review.metadata().changes().isEmpty(); }

    synchronized Object initialSummary() throws IOException {
        var summary = (M2Review.Summary) review.execute("getChangeSummary", Map.of());
        registerChange(summary);
        return summary;
    }

    /** 会话树开启时下发文件级调查点；分支证据预登记，branchId 由 Java 固定分配。 */
    synchronized Object changePoints() throws IOException {
        List<M2Review.ChangePoint> points = review.changePoints();
        for (var point : points) {
            validBranchIds.add(point.branchId());
            if (point.base() != null) { changeIds.add(point.base().evidenceId()); }
            if (point.target() != null) { changeIds.add(point.target().evidenceId()); }
        }
        return points;
    }

    synchronized Object execute(String callId, String name, Map<String, Object> args) throws IOException {
        ensureOpen();
        if (++calls > maxTools) { throw new IllegalStateException("TOOL_BUDGET"); }
        long started = System.nanoTime();
        audit("tool_start", Map.of("callId", callId, "tool", name, "args", args));
        try {
            Object result;
            switch (name) {
                case "runVerification" -> result = verify(args);
                case "submitReview" -> result = submit(args);
                case "submitBranchSummary" -> result = branchSummary(args);
                default -> result = review.execute(name, args);
            }
            if (closed || Instant.now().isAfter(deadline)) { throw new IllegalStateException("TASK_DEADLINE"); }
            int limit = name.equals("runVerification") || (name.equals("inspectCode") && contextMode().equals("FULL_FILE")) ? 16_384 : 4_096;
            if (json.writeValueAsBytes(result).length > limit) { throw new IllegalArgumentException("RESULT_LIMIT"); }
            audit("tool_end", Map.of("callId", callId, "tool", name, "result", result,
                    "elapsedMillis", (System.nanoTime() - started) / 1_000_000));
            // 落盘片段不等于工具成功返回：通过时限、大小和审计检查后才登记可引用事实。
            if (result instanceof M2Review.Summary summary) { registerChange(summary); }
            if (result instanceof M2Review.Inspection inspection) { codeIds.add(inspection.evidenceId()); }
            if (name.equals("searchEvidence") && args.get("scope").equals("TESTS")) {
                for (var hit : ((JavaCodeIndex.Search) result).matches()) {
                    if (hit.testId() != null) { returnedTests.add(hit.testId()); }
                }
            }
            return result;
        } catch (IllegalArgumentException | IllegalStateException | java.util.NoSuchElementException | IOException failure) {
            audit("tool_error", Map.of("callId", callId, "tool", name,
                    "reason", failure instanceof IOException ? "TOOL_IO" : failure.getMessage()));
            throw failure;
        }
    }

    private Object verify(Map<String, Object> args) throws IOException {
        only(args, "testIds", "hypothesis", "evidenceIds");
        text(args.get("hypothesis"), 800, "hypothesis");
        List<String> tests = ids(args.get("testIds"), 1, 3);
        if (!returnedTests.containsAll(tests)) { throw new IllegalArgumentException("testId 必须先由 TESTS 检索返回"); }
        var known = new HashSet<>(changeIds);
        known.addAll(codeIds);
        readEvidence(ids(args.get("evidenceIds"), 1, 6), known);
        List<String> key = tests.stream().distinct().sorted().toList();
        VerificationResult result = runs.get(key);
        if (result == null) {
            if (runs.size() >= 3) { throw new IllegalArgumentException("最多验证三组测试"); }
            synchronized (cancellationLock) {
                if (closed || Instant.now().isAfter(deadline)) { throw new IllegalStateException("TASK_DEADLINE"); }
                verificationThread = Thread.currentThread();
            }
            try {
                result = verificationTasks == null ? runner.run(review, review.metadata().target(), key)
                        : verificationTasks.run(job, () -> runner.run(review, review.metadata().target(), key), deadline);
            } finally {
                synchronized (cancellationLock) { verificationThread = null; }
            }
            if (!result.reviewId().equals(id()) || !result.targetCommit().equals(review.metadata().target())) {
                throw new IOException("验证记录与任务不一致");
            }
            runs.put(key, result);
            verificationIds.add(result.verificationId());
        }
        return ReviewReport.VerificationView.from(result);
    }

    private Object submit(Map<String, Object> args) throws IOException {
        if (codeIds.isEmpty()) { throw new IllegalArgumentException("含 Java 变更的任务需要先 inspectCode 取证"); }
        ReviewReport.Submission submission;
        try {
            submission = json.readerFor(ReviewReport.Submission.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue((com.fasterxml.jackson.databind.JsonNode) json.valueToTree(args));
        } catch (IOException failure) {
            throw new IllegalArgumentException("submitReview 结构不合法，不接受自填验证状态");
        }
        text(submission.summary(), 1_000, "summary");
        text(submission.coverageNote(), 3_000, "coverageNote");
        if (submission.findings() == null || submission.findings().size() > 10) {
            throw new IllegalArgumentException("findings 需要数组，最多十项，可为空");
        }
        List<ReviewReport.Finding> findings = new ArrayList<>();
        for (var finding : submission.findings()) {
            if (finding == null || finding.severity() == null) { throw new IllegalArgumentException("需要有效 severity"); }
            text(finding.title(), 160, "title");
            text(finding.description(), 2_000, "description");
            var rationale = finding.rationale();
            if (strategy.equals("contract-v1") && rationale == null) { throw new IllegalArgumentException("需要 rationale 风险依据"); }
            if (rationale != null) {
                text(rationale.triggerCondition(), 800, "triggerCondition");
                text(rationale.expectedBehavior(), 800, "expectedBehavior");
                text(rationale.actualBehavior(), 800, "actualBehavior");
                text(rationale.uncertainty(), 800, "uncertainty");
            }
            var changes = readEvidence(ids(finding.changeEvidenceIds(), 1, 6), changeIds);
            var code = readEvidence(ids(finding.codeEvidenceIds(), 1, 6), codeIds);
            List<String> verification = finding.verificationIds() == null ? List.of() : ids(finding.verificationIds(), 0, 3);
            List<VerificationResult> actual = new ArrayList<>();
            for (String id : verification) { actual.add(verification(id)); }
            findings.add(new ReviewReport.Finding(finding.title(), finding.severity(), finding.description(),
                    changes, code, verification, validation(actual), rationale));
        }
        ReviewReport report = report("COMPLETED", submission.summary(), findings, submission.coverageNote());
        writeJson("candidate-report.json", report);
        // 候选报告一旦接受，同一轮后续工具也被关闭；最终发布还要等待 Node 正常退出。
        candidate = report;
        return Map.of("accepted", true, "reviewId", id());
    }

    record BranchSummary(String branchId, String goal, String conclusion, List<String> evidenceIds,
                         List<String> testsFound, String uncertainties) {}

    private Object branchSummary(Map<String, Object> args) throws IOException {
        only(args, "branchId", "goal", "conclusion", "evidenceIds", "testsFound", "uncertainties");
        String branchId = required(args, "branchId", 40);
        if (!validBranchIds.contains(branchId)) { throw new IllegalArgumentException("未知分支"); }
        if (closedBranchIds.contains(branchId)) { throw new IllegalStateException("分支已关闭"); }
        text(args.get("goal"), 200, "goal");
        text(args.get("conclusion"), 800, "conclusion");
        text(args.get("uncertainties"), 400, "uncertainties");
        var known = new HashSet<>(changeIds);
        known.addAll(codeIds);
        readEvidence(ids(args.get("evidenceIds"), 1, 6), known);
        List<String> tests = args.get("testsFound") == null ? List.of() : ids(args.get("testsFound"), 0, 3);
        if (!returnedTests.containsAll(tests)) { throw new IllegalArgumentException("testId 必须先由 TESTS 检索返回"); }
        var summary = new BranchSummary(branchId, (String) args.get("goal"), (String) args.get("conclusion"),
                ids(args.get("evidenceIds"), 1, 6), tests, (String) args.get("uncertainties"));
        closedBranchIds.add(branchId);
        Path summaries = directory().resolve("branch-summaries");
        Files.createDirectories(summaries);
        Path temporary = summaries.resolve(branchId + ".json.tmp");
        json.writeValue(temporary.toFile(), summary);
        Files.move(temporary, summaries.resolve(branchId + ".json"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return Map.of("accepted", true, "branchId", branchId);
    }

    synchronized VerificationResult verification(String verificationId) throws IOException {
        if (!verificationIds.contains(verificationId)) { throw new IllegalArgumentException("当前任务没有该 verificationId"); }
        Path record = directory().resolve("verifications").resolve(verificationId + ".json");
        var actual = json.readValue(record.toFile(), VerificationResult.class);
        if (!actual.reviewId().equals(id()) || !actual.targetCommit().equals(review.metadata().target())
                || !actual.verificationId().equals(verificationId)) {
            throw new IllegalArgumentException("验证记录与任务版本不一致");
        }
        return actual;
    }

    synchronized void publish() throws IOException {
        if (closed || candidate == null) { throw new IllegalStateException("没有可发布的合法报告"); }
        if (Instant.now().isAfter(deadline)) { throw new IllegalStateException("TASK_DEADLINE"); }
        Path temporary = directory().resolve("report.md.tmp");
        Files.writeString(temporary, candidate.markdown());
        Files.move(temporary, directory().resolve("report.md"), StandardCopyOption.ATOMIC_MOVE);
        writeJson("report.json", candidate);
        closed = true;
    }

    synchronized void publishNoJavaChanges() throws IOException {
        if (!noJavaChanges()) { throw new IllegalStateException("存在 Java 变更"); }
        candidate = report("NO_JAVA_CHANGES", "两个提交之间没有可审查的 Java 变更", List.of(),
                "仅列出其他变更路径，未审查 POM / 配置的构建语义。");
        publish();
    }

    void stop() {
        synchronized (cancellationLock) {
            if (closed) { return; }
            closed = true;
            // 第一次取消通知 Runner。后续 stop/fail 不再中断正在进行的 docker rm。
            if (verificationThread != null) { verificationThread.interrupt(); }
        }
    }

    void fail(String reason) throws IOException {
        stop();
        writeJson("failure.json", Map.of("reviewId", id(), "reason", reason, "at", Instant.now().toString()));
        audit("review_failed", Map.of("reason", reason));
    }

    private ReviewReport report(String outcome, String summary, List<ReviewReport.Finding> findings, String agentCoverage) throws IOException {
        var metadata = review.metadata();
        var known = new HashSet<>(changeIds);
        known.addAll(codeIds);
        // 空风险列表也保留 Java 已校验的规范证据索引，不依赖模型把 ID 填进自由文本。
        var collected = readEvidence(known.stream().sorted().toList(), known);
        var diff = readEvidence(changeIds.stream().sorted().toList(), changeIds);
        var groups = new java.util.TreeMap<String, List<EvidenceStore.Evidence>>();
        for (var item : readEvidence(codeIds.stream().sorted().toList(), codeIds)) {
            groups.computeIfAbsent(item.side() + ":" + item.path(), key -> new ArrayList<>()).add(item);
        }
        var coverage = groups.values().stream().map(items -> {
            var first = items.get(0);
            return ReviewReport.CodeCoverage.from(metadata.source(first.side(), first.path()), items);
        }).toList();
        long fullFiles = coverage.stream().filter(ReviewReport.CodeCoverage::completeFile).count();
        String verifiedSummary = outcome.equals("NO_JAVA_CHANGES") ? "两个提交之间没有可审查的 Java 变更"
                : "已返回 " + diff.size() + " 份 diff 片段、" + coverage.size() + " 个文件版本的源码范围（完整返回 "
                  + fullFiles + " 个）；Agent 提交风险 " + findings.size() + " 项，实际测试记录 " + runs.size() + " 组。";
        String verifiedCoverage = "Java 仅统计成功工具返回的源码范围；diff 片段和检索命中不计作 inspectCode 读取。"
                + "完整返回不等于完整理解或审查；POM / 配置构建语义未审查。";
        var analysis = outcome.equals("NO_JAVA_CHANGES") ? null : new ReviewReport.AgentAnalysis(summary, agentCoverage, false);
        return new ReviewReport(id(), repository.toString(), metadata.base(), metadata.target(), outcome, verifiedSummary,
                metadata.changes(), metadata.otherChangedPaths(), collected, List.copyOf(findings),
                runs.values().stream().map(ReviewReport.VerificationView::from).toList(), verifiedCoverage,
                List.of("在线验证仅运行 Target；测试失败不单独证明由本次提交引入。",
                        "测试通过只覆盖所选测试；静态判断和严重程度仍需人工复核。",
                        "仅支持 Java 17 标准源码布局；引用可能是候选，片段可能裁剪；不审查 POM / 配置构建语义。",
                        "其他变更路径最多列出 100 项。"), diff, coverage, analysis);
    }

    private List<EvidenceStore.Evidence> readEvidence(List<String> ids, Set<String> allowed) throws IOException {
        List<EvidenceStore.Evidence> result = new ArrayList<>();
        for (String id : ids) {
            if (!allowed.contains(id)) { throw new IllegalArgumentException("当前任务没有该类型的 Evidence ID"); }
            var item = evidence.read(id(), id);
            if (item == null || !item.commit().equals(review.metadata().sha(item.side()))) {
                throw new IllegalArgumentException("证据不存在或提交不匹配");
            }
            result.add(item);
        }
        return List.copyOf(result);
    }

    private void registerChange(M2Review.Summary summary) {
        if (summary.change() != null) {
            if (summary.change().base() != null) { changeIds.add(summary.change().base().evidenceId()); }
            if (summary.change().target() != null) { changeIds.add(summary.change().target().evidenceId()); }
        }
    }

    private void ensureOpen() {
        if (closed || accepted()) { throw new IllegalStateException("REVIEW_CLOSED"); }
        if (Instant.now().isAfter(deadline)) { throw new IllegalStateException("TASK_DEADLINE"); }
    }

    private static ReviewReport.Validation validation(List<VerificationResult> actual) {
        if (actual.isEmpty()) { return ReviewReport.Validation.STATIC_ONLY; }
        if (actual.stream().anyMatch(r -> r.status() == VerificationResult.Status.TEST_FAILED)) {
            return ReviewReport.Validation.TEST_FAILURE_OBSERVED;
        }
        return actual.stream().allMatch(r -> r.status() == VerificationResult.Status.PASSED)
                ? ReviewReport.Validation.TEST_PASSED : ReviewReport.Validation.VERIFICATION_INCONCLUSIVE;
    }

    private static void text(Object value, int max, String field) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > max) {
            throw new IllegalArgumentException(field + " 需要非空且有界的文本");
        }
    }

    private static String required(Map<String, Object> args, String key, int maxLength) {
        if (!(args.get(key) instanceof String value) || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException("无效参数 " + key);
        }
        return value;
    }

    private static List<String> ids(Object value, int min, int max) {
        if (!(value instanceof List<?> list) || list.size() < min || list.size() > max
                || list.stream().anyMatch(id -> !(id instanceof String text) || text.isBlank() || text.length() > 180)) {
            throw new IllegalArgumentException("ID 列表不合法");
        }
        return list.stream().map(String.class::cast).distinct().toList();
    }

    private static void only(Map<String, Object> args, String... allowed) {
        if (!Set.of(allowed).containsAll(args.keySet())) { throw new IllegalArgumentException("含未声明参数"); }
    }

    void writeJson(String filename, Object value) throws IOException {
        Path temporary = directory().resolve(filename + ".tmp");
        json.writeValue(temporary.toFile(), value);
        Files.move(temporary, directory().resolve(filename), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private void audit(String event, Map<String, Object> fields) throws IOException {
        var line = new LinkedHashMap<String, Object>();
        line.put("ts", Instant.now().toString());
        line.put("event", event);
        line.put("reviewId", id());
        line.putAll(fields);
        synchronized (auditLock) {
            Files.writeString(directory().resolve("tool-trace.jsonl"), json.writeValueAsString(line) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
