package io.codeguard;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.LoggerFactory;

/** 一个数据目录、一份 job.json；不维护另一套数据库或持久化索引。 */
final class JobStore {
    private final EvidenceStore evidence;
    private final ObjectMapper json;

    JobStore(EvidenceStore evidence, ObjectMapper json) throws IOException {
        this.evidence = evidence;
        this.json = json;
        Files.createDirectories(evidence.root());
    }

    Path directory(String id) { return evidence.task(id); }

    ReviewJob create(ReviewJob.Input input) throws IOException {
        String id = UUID.randomUUID().toString();
        Files.createDirectory(directory(id));
        var snapshot = new ReviewJob.Snapshot(id, input, ReviewJob.State.CREATED, Instant.now().toString(),
                null, null, null, null);
        save(snapshot);
        return new ReviewJob(this, snapshot);
    }

    void save(ReviewJob.Snapshot snapshot) throws IOException {
        Path dir = directory(snapshot.reviewId());
        Path temporary = dir.resolve("job.json.tmp");
        json.writeValue(temporary.toFile(), snapshot);
        Files.move(temporary, dir.resolve("job.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        var event = new LinkedHashMap<String, Object>();
        event.put("ts", Instant.now().toString());
        event.put("reviewId", snapshot.reviewId());
        event.put("state", snapshot.state());
        event.put("reason", snapshot.failureReason());
        try {
            Files.writeString(dir.resolve("workflow-trace.jsonl"), json.writeValueAsString(event) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failed) {
            // job.json 是权威状态，附加审计失败不撤销已经提交的状态。
            LoggerFactory.getLogger(JobStore.class).warn("workflow_trace_write_failed reviewId={}", snapshot.reviewId());
        }
    }

    List<ReviewJob.Snapshot> load() throws IOException {
        List<ReviewJob.Snapshot> jobs = new ArrayList<>();
        try (var directories = Files.list(evidence.root())) {
            for (Path dir : directories.filter(path -> Files.isDirectory(path, NOFOLLOW_LINKS)).toList()) {
                Path record = dir.resolve("job.json");
                if (!Files.isRegularFile(record, NOFOLLOW_LINKS)) { continue; } // 保留旧 M1—M4 目录。
                var snapshot = json.readValue(record.toFile(), ReviewJob.Snapshot.class);
                if (!directory(snapshot.reviewId()).equals(dir) || snapshot.input() == null || snapshot.state() == null) {
                    throw new IOException("job.json 任务目录或结构不一致");
                }
                jobs.add(snapshot);
            }
        }
        return jobs.stream().sorted(Comparator.comparing(ReviewJob.Snapshot::createdAt)).toList();
    }

    boolean reportReady(ReviewJob.Snapshot job) throws IOException {
        Path directory = directory(job.reviewId());
        if (!Files.isRegularFile(directory.resolve("report.json"), NOFOLLOW_LINKS)
                || !Files.isRegularFile(directory.resolve("report.md"), NOFOLLOW_LINKS)) { return false; }
        var report = json.readTree(directory.resolve("report.json").toFile());
        return report.path("reviewId").asText().equals(job.reviewId())
                && report.path("baseCommit").asText().equals(job.input().baseSha())
                && report.path("targetCommit").asText().equals(job.input().targetSha());
    }
}
