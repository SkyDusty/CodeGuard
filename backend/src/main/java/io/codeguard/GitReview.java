package io.codeguard;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.eclipse.jgit.diff.DiffAlgorithm;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;

/** 从两个提交树取证，不 checkout，也不读取工作区里的源码。 */
record GitReview(String base, String target, Map<String, Source> baseSources,
                 Map<String, Source> targetSources, List<Change> changes, int skippedSnapshotEntries,
                 List<String> otherChangedPaths) {
    static final String MAIN = "src/main/java/";
    static final String TEST = "src/test/java/";
    private static final int FILE_BYTES = 512 * 1024;
    private static final int TOTAL_BYTES = 16 * 1024 * 1024;
    private static final int MAX_FILES = 1000;

    enum Side { BASE, TARGET }

    record Source(String path, String blobId, String text, List<String> lines) {}
    record LineRange(int startLine, int endLine) {}
    record Change(String type, String path, LineRange baseRange, LineRange targetRange) {}
    private record TreeSources(Map<String, Source> sources, int skippedEntries) {}

    static GitReview load(Path path, String baseSha, String targetSha, Path snapshot) throws IOException {
        Path root = path.toRealPath();
        Path gitDir = root.resolve(".git");
        Path objects = gitDir.resolve("objects");
        if (!Files.isDirectory(gitDir, NOFOLLOW_LINKS)
                || !Files.isDirectory(objects, NOFOLLOW_LINKS)
                || Files.exists(gitDir.resolve("commondir"), NOFOLLOW_LINKS)
                || Files.exists(objects.resolve("info/alternates"), NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("需要常规本地 Git 仓库");
        }
        try (var entries = Files.walk(objects)) {
            if (entries.anyMatch(Files::isSymbolicLink)) {
                throw new IllegalArgumentException("Git 对象目录不能含符号链接");
            }
        }
        // 固定对象库，防止 JGit 根据重定向元数据读取另一个仓库。
        try (Repository repo = new FileRepositoryBuilder().setGitDir(gitDir.toFile())
                .setGitCommonDir(gitDir.toFile()).setObjectDirectory(objects.toFile())
                .setWorkTree(root.toFile()).setMustExist(true).build();
             RevWalk commits = new RevWalk(repo);
             DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            RevCommit base = commit(commits, baseSha);
            RevCommit target = commit(commits, targetSha);
            var before = readTree(repo, base, null);
            var after = readTree(repo, target, snapshot);
            diff.setRepository(repo);
            diff.setDetectRenames(false);
            List<Change> changes = new ArrayList<>();
            List<String> otherChangedPaths = new ArrayList<>();
            var algorithm = DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM);
            for (var entry : diff.scan(base.getTree(), target.getTree())) {
                Source old = before.sources().get(entry.getOldPath());
                Source next = after.sources().get(entry.getNewPath());
                if (old == null && next == null) {
                    String changedPath = entry.getNewPath().equals(org.eclipse.jgit.diff.DiffEntry.DEV_NULL)
                            ? entry.getOldPath() : entry.getNewPath();
                    if (otherChangedPaths.size() < 100) {
                        otherChangedPaths.add(changedPath);
                    }
                    continue;
                }
                String type = old == null ? "ADD" : next == null ? "DELETE" : "MODIFY";
                String file = next != null ? next.path() : old.path();
                var edits = algorithm.diff(RawTextComparator.DEFAULT, diffText(old), diffText(next));
                // JGit 的零基半开区间转成每个版本独立的一基闭区间。
                for (var edit : edits) {
                    changes.add(new Change(type, file, range(edit.getBeginA(), edit.getEndA()),
                            range(edit.getBeginB(), edit.getEndB())));
                }
                if (edits.isEmpty()) {
                    changes.add(new Change(type, file, null, null));
                }
            }
            // 初始摘要优先显示可以对照前后源码的变更。
            changes.sort(Comparator.comparingInt(change -> change.type().equals("MODIFY") ? 0 : 1));
            return new GitReview(base.name(), target.name(), before.sources(), after.sources(),
                    List.copyOf(changes), after.skippedEntries(), List.copyOf(otherChangedPaths));
        }
    }

    String sha(Side side) {
        return side == Side.BASE ? base : target;
    }

    Source source(Side side, String path) {
        checkPath(path);
        Source source = (side == Side.BASE ? baseSources : targetSources).get(path);
        if (source == null) {
            throw new IllegalArgumentException("提交中没有该普通 Java 文件");
        }
        return source;
    }

    private static RevCommit commit(RevWalk walk, String sha) throws IOException {
        if (!ObjectId.isId(sha)) {
            throw new IllegalArgumentException("需要 40 位完整 commit SHA");
        }
        ObjectId id = ObjectId.fromString(sha);
        RevCommit commit = walk.parseCommit(id);
        if (!commit.equals(id)) {
            throw new IllegalArgumentException("SHA 必须直接指向提交");
        }
        return commit;
    }

    private static TreeSources readTree(Repository repo, RevCommit commit, Path snapshot) throws IOException {
        var sources = new TreeMap<String, Source>();
        var exported = new HashSet<String>();
        int bytesRead = 0;
        int filesRead = 0;
        int skipped = 0;
        try (TreeWalk tree = new TreeWalk(repo)) {
            tree.addTree(commit.getTree());
            tree.setRecursive(true);
            while (tree.next()) {
                String path = tree.getPathString();
                boolean java = path.endsWith(".java");
                boolean export = snapshot != null && (path.equals("pom.xml") || path.startsWith("src/"));
                if (!java && !export) {
                    continue;
                }
                FileMode mode = tree.getFileMode(0);
                if (!mode.equals(FileMode.REGULAR_FILE) && !mode.equals(FileMode.EXECUTABLE_FILE)) {
                    if (export) {
                        skipped++;
                    }
                    continue;
                }
                checkPath(path);
                var id = tree.getObjectId(0);
                var loader = repo.open(id, Constants.OBJ_BLOB);
                if (++filesRead > MAX_FILES || loader.getSize() > FILE_BYTES
                        || bytesRead + loader.getSize() > TOTAL_BYTES) {
                    throw new IllegalArgumentException("提交超出 M2 文件数或字节预算");
                }
                byte[] bytes = loader.getBytes(FILE_BYTES);
                bytesRead += bytes.length;
                if (java) {
                    String content = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    sources.put(path, new Source(path, id.name(), content, content.lines().toList()));
                }
                if (export) {
                    if (!exported.add(path.toLowerCase(Locale.ROOT))) {
                        throw new IllegalArgumentException("快照包含大小写冲突的文件");
                    }
                    Path destination = snapshot.resolve(path).normalize();
                    if (!destination.startsWith(snapshot)) {
                        throw new IllegalArgumentException("快照路径越界");
                    }
                    Files.createDirectories(destination.getParent());
                    Files.write(destination, bytes, StandardOpenOption.CREATE_NEW);
                }
            }
        }
        return new TreeSources(Collections.unmodifiableMap(sources), skipped);
    }

    private static LineRange range(int begin, int end) {
        return begin == end ? null : new LineRange(begin + 1, end);
    }

    private static RawText diffText(Source source) {
        // RawText 以 LF 分行，统一换行后与 Java 源码的行坐标一致。
        return source == null ? RawText.EMPTY_TEXT
                : new RawText(source.text().replace("\r\n", "\n").replace('\r', '\n').getBytes(UTF_8));
    }

    private static void checkPath(String path) {
        if (path.isBlank() || path.getBytes(UTF_8).length > 240 || path.matches("(?s).*[\\\\:*?\"<>|\\p{Cntrl}].*")) {
            throw new IllegalArgumentException("需要提交内的安全相对路径");
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")
                    || part.equalsIgnoreCase(".git")
                    || part.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")) {
                throw new IllegalArgumentException("需要提交内的安全相对路径");
            }
        }
    }
}
