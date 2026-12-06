package io.codeguard;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.List;

import com.fasterxml.jackson.core.io.JsonStringEncoder;

/** 单个已登记的取证任务。模型入参无法选择本机仓库或覆盖提交版本。 */
final class M2Review {
    record Summary(String baseCommit, String targetCommit, int totalHunks, Integer nextCursor,
                   int skippedSnapshotEntries, ChangeDetails change) {}
    record ChangeDetails(String type, String path, GitReview.LineRange baseRange, GitReview.LineRange targetRange,
                         EvidenceStore.Evidence base, EvidenceStore.Evidence target) {}
    /** 文件级调查点：hunk 级 Change 按 path 聚合后的分支单元。branchId 由 Java 预分配。 */
    record ChangePoint(String branchId, String type, String path, List<String> files,
                       List<GitReview.LineRange> baseRanges, List<GitReview.LineRange> targetRanges,
                       EvidenceStore.Evidence base, EvidenceStore.Evidence target) {}
    // truncated 描述请求的方法/窗口是否再次裁剪；是否读完整文件应看 completeFile 和 fileLineCount。
    record Inspection(String evidenceId, GitReview.Side side, String commit, String path, int startLine, int endLine,
                      String snippet, boolean truncated, String className, String method, String symbolId,
                      int fileLineCount, boolean partialLastLine, boolean completeFile) {}
    private record Clip(int lastLine, String text, boolean partialLine) {}

    private final String id;
    private final GitReview git;
    private final JavaCodeIndex code;
    private final EvidenceStore evidence;
    private final Path snapshot;
    private final boolean fullFile;

    private M2Review(String id, GitReview git, JavaCodeIndex code, EvidenceStore evidence, Path snapshot, boolean fullFile) {
        this.id = id;
        this.git = git;
        this.code = code;
        this.evidence = evidence;
        this.snapshot = snapshot;
        this.fullFile = fullFile;
    }

    static M2Review open(String id, Path repo, String base, String target, EvidenceStore evidence) throws IOException {
        return open(id, repo, base, target, evidence, false);
    }

    static M2Review open(String id, Path repo, String base, String target, EvidenceStore evidence, boolean fullFile) throws IOException {
        Path snapshot = evidence.begin(id);
        try {
            GitReview git = GitReview.load(repo, base, target, snapshot);
            return new M2Review(id, git, new JavaCodeIndex(git, snapshot), evidence, snapshot, fullFile);
        } catch (IOException | RuntimeException failure) {
            try {
                evidence.discardUnpublished(id);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    String id() {
        return id;
    }

    String contextMode() { return fullFile ? "FULL_FILE" : "AST"; }

    static boolean fullFileMode(String mode) {
        if (!Set.of("AST", "FULL_FILE").contains(mode)) { throw new IllegalArgumentException("未知 Context 模式"); }
        return mode.equals("FULL_FILE");
    }

    GitReview metadata() {
        return git;
    }

    record VerificationInput(String reviewId, String targetCommit, Path snapshot,
                             List<String> testClasses, Path records) {}

    synchronized VerificationInput verificationInput(String targetCommit, List<String> testIds) {
        if (!git.target().equals(targetCommit) || git.skippedSnapshotEntries() != 0) {
            throw new IllegalArgumentException("Target Commit 不匹配或快照不完整");
        }
        if (testIds == null || testIds.isEmpty() || testIds.size() > 3) {
            throw new IllegalArgumentException("每次选择 1 至 3 个已发现测试类");
        }
        Set<String> discovered = code.testClasses();
        for (String id : testIds) {
            if (id == null || !id.matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
                    || !discovered.contains(id)) {
                throw new IllegalArgumentException("非法或未发现的 testId");
            }
        }
        return new VerificationInput(id, git.target(), snapshot,
                testIds.stream().distinct().sorted().toList(), snapshot.getParent().resolve("verifications"));
    }

    // 一个任务串行取证，避免并发修改 JavaParser 的内部解析缓存。
    synchronized Object execute(String name, Map<String, Object> args) throws IOException {
        return switch (name) {
            case "getChangeSummary" -> {
                only(args, "cursor");
                yield summary(integer(args, "cursor", 0, 0, git.changes().size()));
            }
            case "inspectCode" -> {
                only(args, "side", "path", "startLine", "lineCount");
                yield inspect(GitReview.Side.valueOf(required(args, "side", 6)), required(args, "path", 240),
                        integer(args, "startLine", 0, 1, Integer.MAX_VALUE), integer(args, "lineCount", 60, 1, 60));
            }
            case "findReferences" -> {
                only(args, "symbolId", "limit");
                yield code.references(required(args, "symbolId", 36), integer(args, "limit", 6, 1, 6));
            }
            case "searchEvidence" -> {
                only(args, "scope", "query", "limit");
                String scope = required(args, "scope", 6);
                if (!Set.of("SOURCE", "TESTS").contains(scope)) {
                    throw new IllegalArgumentException("scope 必须是 SOURCE 或 TESTS");
                }
                yield code.search(scope, required(args, "query", 120), integer(args, "limit", 6, 1, 6));
            }
            default -> throw new NoSuchElementException("未知的取证工具");
        };
    }

    private Summary summary(int cursor) throws IOException {
        int count = git.changes().size();
        ChangeDetails result = null;
        if (cursor < count) {
            var change = git.changes().get(cursor);
            result = new ChangeDetails(change.type(), change.path(), change.baseRange(), change.targetRange(),
                    diffEvidence(GitReview.Side.BASE, change.path(), change.baseRange()),
                    diffEvidence(GitReview.Side.TARGET, change.path(), change.targetRange()));
        }
        return new Summary(git.base(), git.target(), count, cursor + 1 < count ? cursor + 1 : null,
                git.skippedSnapshotEntries(), result);
    }

    /** 文件级调查点：按 path 聚合 hunk 级 Change，上限 4，超出合并为"其余变更"。分支证据预登记。 */
    synchronized List<ChangePoint> changePoints() throws IOException {
        var byPath = new LinkedHashMap<String, List<GitReview.Change>>();
        for (var change : git.changes()) {
            byPath.computeIfAbsent(change.path(), key -> new ArrayList<>()).add(change);
        }
        List<ChangePoint> points = new ArrayList<>();
        for (var entry : byPath.entrySet()) {
            String path = entry.getKey();
            List<GitReview.Change> hunks = entry.getValue();
            String type = hunks.get(0).type();
            List<GitReview.LineRange> baseRanges = hunks.stream().map(GitReview.Change::baseRange)
                    .filter(Objects::nonNull).toList();
            List<GitReview.LineRange> targetRanges = hunks.stream().map(GitReview.Change::targetRange)
                    .filter(Objects::nonNull).toList();
            var base = diffEvidence(GitReview.Side.BASE, path, hunks.get(0).baseRange());
            var target = diffEvidence(GitReview.Side.TARGET, path, hunks.get(0).targetRange());
            points.add(new ChangePoint("", type, path, List.of(path), baseRanges, targetRanges, base, target));
        }
        List<ChangePoint> limited = new ArrayList<>();
        if (points.size() <= 4) {
            for (int i = 0; i < points.size(); i++) {
                limited.add(withBranchId(points.get(i), "branch-" + (i + 1)));
            }
        } else {
            for (int i = 0; i < 3; i++) {
                limited.add(withBranchId(points.get(i), "branch-" + (i + 1)));
            }
            var rest = points.subList(3, points.size());
            List<String> files = rest.stream().map(ChangePoint::path).toList();
            List<GitReview.LineRange> baseRanges = rest.stream().flatMap(p -> p.baseRanges().stream()).toList();
            List<GitReview.LineRange> targetRanges = rest.stream().flatMap(p -> p.targetRanges().stream()).toList();
            limited.add(new ChangePoint("branch-4", "MIXED", rest.get(0).path(), files, baseRanges, targetRanges, null, null));
        }
        return List.copyOf(limited);
    }

    private static ChangePoint withBranchId(ChangePoint point, String branchId) {
        return new ChangePoint(branchId, point.type(), point.path(), point.files(),
                point.baseRanges(), point.targetRanges(), point.base(), point.target());
    }

    private EvidenceStore.Evidence diffEvidence(GitReview.Side side, String path, GitReview.LineRange range)
            throws IOException {
        if (range == null) {
            return null;
        }
        var source = git.source(side, path);
        int first = range.startLine();
        Clip snippet = clip(source, first, Math.min(range.endLine(), first + 5), 400);
        return evidence.save(id, side, git.sha(side), source, first, snippet.lastLine(), snippet.text(),
                snippet.partialLine() || snippet.lastLine() < range.endLine());
    }

    private Inspection inspect(GitReview.Side side, String path, int line, int count) throws IOException {
        var source = git.source(side, path);
        if (line > source.lines().size()) {
            throw new IllegalArgumentException("行号超出提交内文件范围");
        }
        var location = code.locate(side, path, line);
        // 评测对照仅改变候选文件的返回范围；提交绑定、工具集合和证据存储完全相同。
        if (fullFile) {
            int first = 1;
            Clip snippet = clip(source, first, Math.min(source.lines().size(), 350), 12_000);
            if (snippet.lastLine() < line) {
                first = line;
                snippet = clip(source, first, Math.min(source.lines().size(), first + 349), 12_000);
            }
            boolean truncated = first != 1 || snippet.lastLine() < source.lines().size() || snippet.partialLine();
            var saved = evidence.save(id, side, git.sha(side), source, first, snippet.lastLine(), snippet.text(), truncated);
            return new Inspection(saved.evidenceId(), side, saved.commit(), path, first, saved.endLine(), saved.snippet(),
                    truncated, location.className(), location.method(), location.symbolId(), source.lines().size(),
                    snippet.partialLine(), first == 1 && saved.endLine() == source.lines().size() && !snippet.partialLine());
        }
        int first = location.first();
        int last = location.method() == null ? Math.min(source.lines().size(), line + count - 1) : location.last();
        if (last - first + 1 > count) {
            first = line;
        }
        Clip snippet = clip(source, first, Math.min(last, first + count - 1), 1_600);
        if (snippet.lastLine() < line) {
            first = line;
            snippet = clip(source, first, Math.min(last, first + count - 1), 1_600);
        }
        boolean truncated = first != location.first() || snippet.lastLine() < last || snippet.partialLine();
        var saved = evidence.save(id, side, git.sha(side), source, first, snippet.lastLine(), snippet.text(), truncated);
        return new Inspection(saved.evidenceId(), side, saved.commit(), path, first, saved.endLine(), saved.snippet(),
                truncated, location.className(), location.method(), location.symbolId(), source.lines().size(),
                snippet.partialLine(), first == 1 && saved.endLine() == source.lines().size() && !snippet.partialLine());
    }

    private static Clip clip(GitReview.Source source, int first, int last, int maxBytes) {
        StringBuilder text = new StringBuilder();
        var encoder = JsonStringEncoder.getInstance();
        int used = 0;
        for (int line = first; line <= last; line++) {
            String value = source.lines().get(line - 1);
            int next = encoder.quoteAsUTF8(value).length + (line == first ? 0 : 2);
            if (used + next > maxBytes) {
                if (line == first) {
                    int end = value.offsetByCodePoints(0, Math.min(value.codePointCount(0, value.length()), maxBytes / 6));
                    return new Clip(first, value.substring(0, end), true);
                }
                return new Clip(line - 1, text.toString(), false);
            }
            if (line != first) {
                text.append('\n');
            }
            text.append(value);
            used += next;
        }
        return new Clip(last, text.toString(), false);
    }

    private static void only(Map<String, Object> args, String... allowed) {
        if (!Set.of(allowed).containsAll(args.keySet())) {
            throw new IllegalArgumentException("工具参数含未声明字段");
        }
    }

    private static String required(Map<String, Object> args, String key, int maxLength) {
        if (!(args.get(key) instanceof String value) || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException("无效参数 " + key);
        }
        return value;
    }

    private static int integer(Map<String, Object> args, String key, int fallback, int min, int max) {
        Object raw = args.getOrDefault(key, fallback);
        if (!(raw instanceof Integer value) || value < min || value > max) {
            throw new IllegalArgumentException("无效整数参数 " + key);
        }
        return value;
    }
}
