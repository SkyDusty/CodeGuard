package io.codeguard;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 只清理任务记录明确指出并能再次确认归属的资源，不按进程名或容器名前缀批量删除。 */
final class RecoveryCleanup {
    private final JobStore store;
    private final ObjectMapper json;

    RecoveryCleanup(JobStore store, ObjectMapper json) { this.store = store; this.json = json; }

    void recover(ReviewJob.Snapshot job) throws IOException {
        Path dir = store.directory(job.reviewId());
        List<Map<String, String>> containers = new ArrayList<>();
        Path records = dir.resolve("verifications");
        if (Files.isDirectory(records, NOFOLLOW_LINKS)) {
            try (var files = Files.list(records)) {
                for (Path file : files.filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS)
                        && path.getFileName().toString().endsWith(".json")).toList()) {
                    String result = "INVALID_RECORD";
                    String container = "";
                    try {
                        JsonNode record = json.readTree(file.toFile());
                        String id = record.path("verificationId").asText();
                        container = record.path("containerName").asText();
                        if (id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                                && file.getFileName().toString().equals(id + ".json")
                                && container.equals("codeguard-" + id)
                                && record.path("reviewId").asText().equals(job.reviewId())
                                && record.path("targetCommit").asText().equals(job.input().targetSha())) {
                            result = VerificationRunner.cleanupRecordedContainer(container);
                        }
                    } catch (IOException invalid) { /* 损坏记录只记诊断，不推测资源名称。 */ }
                    containers.add(Map.of("record", file.getFileName().toString(), "container", container, "result", result));
                }
            }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("reviewId", job.reviewId());
        result.put("at", Instant.now().toString());
        result.put("containers", containers);
        result.put("node", cleanupNode(dir.resolve("agent-process.json"), job.reviewId()));
        Path temporary = dir.resolve("recovery.json.tmp");
        json.writeValue(temporary.toFile(), result);
        Files.move(temporary, dir.resolve("recovery.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private String cleanupNode(Path file, String reviewId) {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) { return "ABSENT"; }
        try {
            var record = json.readTree(file.toFile());
            long pid = record.path("pid").asLong();
            if (!record.path("reviewId").asText().equals(reviewId) || pid <= 0 || pid == ProcessHandle.current().pid()) {
                return "UNCONFIRMED";
            }
            var process = ProcessHandle.of(pid);
            if (process.isEmpty() || !process.get().isAlive()) { return "ABSENT"; }
            var info = process.get().info();
            String start = info.startInstant().map(Instant::toString).orElse("");
            String script = record.path("script").asText();
            List<String> args = Arrays.asList(info.arguments().orElse(new String[0]));
            String command = info.command().map(value -> Path.of(value).getFileName().toString()).orElse("");
            if (start.isBlank() || !start.equals(record.path("startedAt").asText())
                    || !(command.equalsIgnoreCase("node") || command.equalsIgnoreCase("node.exe"))
                    || !args.contains(script) || !args.contains("--codeguard-review=" + reviewId)) {
                return "UNCONFIRMED";
            }
            process.get().destroyForcibly();
            process.get().onExit().get(5, TimeUnit.SECONDS);
            return "REMOVED";
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return "NOT_REMOVED";
        } catch (Exception unavailable) {
            return "UNCONFIRMED";
        }
    }
}
