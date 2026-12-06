package io.codeguard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** stdin 仅发送一次启动数据；工具结果全部通过已有 HTTP 回调返回。 */
final class AgentProcess {
    record Outcome(boolean success, String reason, long elapsedMillis) {}
    private final ObjectMapper json;

    AgentProcess(ObjectMapper json) { this.json = json; }

    Outcome run(ReviewSession session, Path script, String node, int port, String token,
                int maxRequests, int maxTools) throws IOException {
        long started = System.nanoTime();
        if (session.noJavaChanges()) {
            session.publishNoJavaChanges();
            session.writeJson("runtime-stats.json", Map.of("success", true, "requests", 0, "toolCalls", 0,
                    "reason", "NO_JAVA_CHANGES"));
            return new Outcome(true, "", elapsed(started));
        }
        Process child = null;
        String failure = "";
        Path trace = session.directory().resolve("agent-trace.jsonl");
        try {
            var initial = (M2Review.Summary) session.initialSummary();
            var startContext = new java.util.LinkedHashMap<String, Object>(Map.of("reviewId", session.id(), "port", port,
                    "baseCommit", initial.baseCommit(), "targetCommit", initial.targetCommit(),
                    "initialSummary", initial, "deadlineEpochMs", session.deadline().toEpochMilli(),
                    "maxModelRequests", maxRequests, "maxToolCalls", maxTools, "contextMode", session.contextMode()));
            startContext.put("strategy", session.strategy());
            // 会话树默认关闭；开启时下发文件级调查点（branchId 由 Java 预分配，证据已预登记）。
            boolean sessionTree = "true".equalsIgnoreCase(System.getenv().getOrDefault("CODEGUARD_SESSION_TREE", "false"));
            if (sessionTree) {
                startContext.put("changePoints", session.changePoints());
                startContext.put("sessionTree", true);
            }
            // 保存模型实际收到的初始 diff 首页，供无工具基线复用；不含 token / API Key。
            session.writeJson("initial-context.json", startContext);
            String runtimeScript = script.toAbsolutePath().normalize().toString();
            var builder = new ProcessBuilder(node, runtimeScript, "--codeguard-review=" + session.id());
            builder.directory(script.toAbsolutePath().getParent().toFile());
            builder.environment().put("CODEGUARD_LOCAL_TOKEN", token);
            builder.redirectOutput(trace.toFile());
            builder.redirectError(session.directory().resolve("agent-stderr.log").toFile());
            child = builder.start();
            session.writeJson("agent-process.json", Map.of("reviewId", session.id(), "pid", child.pid(),
                    "startedAt", child.info().startInstant().map(Instant::toString).orElse(""), "script", runtimeScript));
            try (var input = child.getOutputStream()) {
                input.write(json.writeValueAsBytes(startContext));
            }
            long remaining = Math.max(1, session.deadline().toEpochMilli() - Instant.now().toEpochMilli());
            if (!child.waitFor(remaining, TimeUnit.MILLISECONDS)) {
                failure = "TASK_DEADLINE";
            } else {
                JsonNode stats = readStats(trace);
                if (stats != null) { session.writeJson("runtime-stats.json", stats); }
                if (child.exitValue() != 0) {
                    String reason = stats == null ? "" : stats.path("reason").asText();
                    failure = reason.matches("[A-Z0-9_]{1,80}") ? reason : "RUNTIME_EXIT_FAILED";
                } else if (!session.accepted()) {
                    failure = "NO_VALID_SUBMISSION";
                } else if (stats == null || !stats.path("success").asBoolean()) {
                    failure = "RUNTIME_NOT_CONFIRMED";
                } else {
                    session.publish();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure = "JAVA_INTERRUPTED";
        } catch (IllegalStateException expired) {
            failure = expired.getMessage().equals("TASK_DEADLINE") ? "TASK_DEADLINE" : "RUNTIME_STATE_FAILED";
        } catch (IOException failed) {
            failure = "RUNTIME_IO_FAILED";
        } finally {
            if (!failure.isEmpty()) { session.stop(); }
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                try { child.waitFor(5, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }
        if (!failure.isEmpty()) { session.fail(failure); }
        return new Outcome(failure.isEmpty(), failure, elapsed(started));
    }

    private JsonNode readStats(Path trace) throws IOException {
        if (!Files.isRegularFile(trace) || Files.size(trace) > 2 * 1024 * 1024) { return null; }
        JsonNode stats = null;
        for (String line : Files.readAllLines(trace)) {
            JsonNode event = json.readTree(line);
            if (event != null && event.path("event").asText().equals("runtime_end")) { stats = event; }
        }
        return stats;
    }

    private static long elapsed(long started) { return (System.nanoTime() - started) / 1_000_000; }
}
