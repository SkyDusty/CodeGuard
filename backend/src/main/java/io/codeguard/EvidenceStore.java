package io.codeguard;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;

/** 证据只写一次，返回给 Agent 前已经保存到任务目录。 */
final class EvidenceStore {
    record Evidence(String evidenceId, GitReview.Side side, String commit, String path, String blobId,
                    int startLine, int endLine, String snippet, boolean truncated) {}

    private final Path root;
    private final ObjectMapper json;

    EvidenceStore(Path root, ObjectMapper json) {
        this.root = root.toAbsolutePath().normalize();
        this.json = json;
    }

    Path begin(String reviewId) throws IOException {
        Path task = task(reviewId);
        Files.createDirectories(root);
        if (Files.exists(task, NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(task, NOFOLLOW_LINKS) || !Files.isRegularFile(task.resolve("job.json"), NOFOLLOW_LINKS)) {
                throw new IOException("任务目录已经存在，不能重复登记");
            }
        } else {
            Files.createDirectory(task);
        }
        Files.createDirectory(task.resolve("evidence"));
        return Files.createDirectory(task.resolve("snapshot"));
    }

    void discardUnpublished(String reviewId) throws IOException {
        Path task = task(reviewId);
        boolean registeredJob = Files.isRegularFile(task.resolve("job.json"), NOFOLLOW_LINKS);
        try (var files = Files.walk(task)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                // M5 已先登记 job.json；分析失败只撤销尚未发布的快照，不删除任务历史。
                if (!registeredJob || path.startsWith(task.resolve("snapshot")) || path.startsWith(task.resolve("evidence"))) {
                    Files.delete(path);
                }
            }
        }
    }

    Evidence save(String reviewId, GitReview.Side side, String commit, GitReview.Source source,
                  int first, int last, String snippet, boolean truncated) throws IOException {
        String id = UUID.randomUUID().toString();
        var evidence = new Evidence(id, side, commit, source.path(), source.blobId(),
                first, last, snippet, truncated);
        Files.write(task(reviewId).resolve("evidence").resolve(id + ".json"),
                json.writeValueAsBytes(evidence), StandardOpenOption.CREATE_NEW);
        return evidence;
    }

    Evidence read(String reviewId, String evidenceId) throws IOException {
        Path task = task(reviewId);
        Path directory = task.resolve("evidence");
        Path path = directory.resolve(uuid(evidenceId) + ".json");
        if (!Files.isDirectory(task, NOFOLLOW_LINKS) || !Files.isDirectory(directory, NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            return null;
        }
        return json.readValue(path.toFile(), Evidence.class);
    }

    Path task(String reviewId) {
        return root.resolve(uuid(reviewId));
    }

    Path root() { return root; }

    private static String uuid(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("ID 必须是规范的 UUID");
        }
        return value;
    }
}
