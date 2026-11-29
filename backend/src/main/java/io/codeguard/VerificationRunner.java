package io.codeguard;

import static io.codeguard.VerificationResult.Status.INCONCLUSIVE;
import static io.codeguard.VerificationResult.Status.TIMEOUT;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;

/** 只启动固定 Docker 命令。仓库的 Maven 生命周期始终在容器里执行。 */
public final class VerificationRunner {
    private final String image;
    private final Duration timeout;
    private final ObjectMapper json = new ObjectMapper();

    public VerificationRunner(String image, Duration timeout) {
        if (image == null || image.isBlank() || timeout.isNegative() || timeout.isZero()
                || timeout.compareTo(Duration.ofSeconds(120)) > 0) {
            throw new IllegalArgumentException("需要镜像名和 0 至 120 秒的执行预算");
        }
        this.image = image;
        this.timeout = timeout;
    }

    public VerificationResult run(M2Review review, String targetCommit, List<String> testIds) throws IOException {
        // 在记录执行或调用 Docker 之前拒绝非法 testId。
        var input = review.verificationInput(targetCommit, testIds);
        String id = UUID.randomUUID().toString();
        String container = "codeguard-" + id;
        Files.createDirectories(input.records());
        Path record = input.records().resolve(id + ".json");
        writeRecord(record, Map.of("verificationId", id, "reviewId", input.reviewId(),
                "targetCommit", targetCommit, "containerName", container, "selectedTestIds", input.testClasses()));
        long started = System.nanoTime();
        String imageId = "";
        int exit = -1;
        String log = "";
        String reason = "Docker 执行未完成";
        var status = INCONCLUSIVE;
        List<VerificationResult.TestClass> classes = List.of();
        boolean createAttempted = false;
        boolean cleaned = true;
        boolean interrupted = false;
        try {
            var resolved = command(List.of("image", "inspect", "--format", "{{.Id}}", image), Duration.ofSeconds(10), false);
            imageId = resolved.text().trim();
            if (resolved.exitCode() != 0 || !imageId.matches("sha256:[0-9a-f]{64}")) {
                reason = "Docker 不可用或本地 Runner 镜像不存在";
                log = resolved.text();
            } else {
                createAttempted = true;
                var created = command(createCommand(input, container, imageId), Duration.ofSeconds(10), false);
                if (created.exitCode() != 0) {
                    reason = "无法创建测试容器";
                    log = created.text();
                } else {
                    var executed = command(List.of("start", "--attach", container), timeout, true);
                    exit = executed.exitCode();
                    log = executed.diagnostics();
                    if (executed.timedOut()) {
                        status = TIMEOUT;
                        reason = "测试容器超过执行时限";
                    } else {
                        // 容器退出前输出 XML 的 TAR 流，宿主只在内存中解析有界数据。
                        var parsed = SurefireReports.parse(
                                !executed.outputLimit() ? executed.output() : new byte[0],
                                input.testClasses(), exit);
                        status = parsed.status();
                        classes = parsed.classes();
                        reason = parsed.reason();
                    }
                }
            }
        } catch (InterruptedException cancelled) {
            interrupted = true;
            status = INCONCLUSIVE;
            reason = "验证线程被中断";
        } catch (IOException failure) {
            reason = "Docker 命令无法完成";
        } finally {
            // 即使中断发生在 XML 解析期间，也先清理容器，再恢复线程标志。
            boolean flag = Thread.interrupted();
            cleaned = cleanup(container, createAttempted);
            if (interrupted || flag) {
                status = INCONCLUSIVE;
                reason = "验证线程被中断";
                Thread.currentThread().interrupt();
            }
        }
        if (!cleaned) {
            status = INCONCLUSIVE;
            reason += "；容器清理失败";
        }
        var result = new VerificationResult(id, input.reviewId(), targetCommit, imageId, container,
                input.testClasses(), status, exit, elapsed(started), classes, reason, log, cleaned);
        writeRecord(record, result);
        return result;
    }

    private void writeRecord(Path record, Object value) throws IOException {
        Path temporary = record.resolveSibling(record.getFileName() + ".tmp");
        Files.write(temporary, json.writeValueAsBytes(value));
        Files.move(temporary, record, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static List<String> createCommand(M2Review.VerificationInput input, String name, String imageId) {
        return List.of("create", "--pull=never", "--name", name,
                "--label", "codeguard.verification=" + name, "--init", "--network", "none",
                "--user", "1000:1000", "--read-only", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges", "--cpus", "2", "--memory", "2g",
                "--memory-swap", "2g", "--pids-limit", "128",
                "--log-driver", "local", "--log-opt", "max-size=1m", "--log-opt", "max-file=2",
                "--mount", "type=bind,source=" + input.snapshot().toAbsolutePath() + ",target=/input,readonly",
                "--tmpfs", "/work:rw,nosuid,nodev,size=512m,uid=1000,gid=1000,mode=0700",
                "--tmpfs", "/tmp:rw,nosuid,nodev,size=64m",
                imageId, String.join(",", input.testClasses()));
    }

    private static boolean cleanup(String container, boolean attempted) {
        if (!attempted) {
            return true;
        }
        try {
            var result = command(List.of("rm", "--force", "--volumes", container), Duration.ofSeconds(10), false);
            return result.exitCode() == 0 || result.text().contains("No such container");
        } catch (InterruptedException failed) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException failed) {
            return false;
        }
    }

    static String cleanupRecordedContainer(String container) {
        if (!container.matches("codeguard-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) { return "UNCONFIRMED"; }
        try {
            var inspected = command(List.of("container", "inspect", "--format",
                    "{{json .Config.Labels}}", container), Duration.ofSeconds(10), false);
            if (inspected.exitCode() != 0) {
                return inspected.text().contains("No such") ? "ABSENT" : "UNAVAILABLE";
            }
            // 无嵌套引号的模板避免 Windows 进程参数转义差异，标签仍按 JSON 键精确比较。
            var labels = new ObjectMapper().readTree(inspected.text());
            if (!labels.path("codeguard.verification").asText().equals(container)) { return "UNCONFIRMED"; }
            return cleanup(container, true) ? "REMOVED" : "NOT_REMOVED";
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return "NOT_REMOVED";
        } catch (IOException unavailable) { return "UNAVAILABLE"; }
    }

    private record Command(int exitCode, boolean timedOut, byte[] output, boolean outputLimit, String diagnostics) {
        String text() { return new String(output, StandardCharsets.UTF_8); }
    }

    private static Command command(List<String> args, Duration limit, boolean archive)
            throws IOException, InterruptedException {
        var argv = new ArrayList<String>();
        argv.add("docker");
        argv.addAll(args);
        var builder = new ProcessBuilder(argv);
        builder.environment().remove("DASHSCOPE_API_KEY");
        builder.environment().remove("CODEGUARD_LOCAL_TOKEN");
        if (!archive) {
            builder.redirectErrorStream(true);
        }
        Process process = builder.start();
        var exceeded = new AtomicBoolean();
        int capacity = archive ? SurefireReports.MAX_ARCHIVE : 64 * 1024;
        var output = readOutput(process.getInputStream(), capacity, exceeded);
        var errors = archive ? readOutput(process.getErrorStream(), 64 * 1024, new AtomicBoolean()) : null;
        try {
            boolean done = process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS);
            if (!done) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            try {
                byte[] bytes = output.get(5, TimeUnit.SECONDS);
                String diagnostics = errors == null ? "" : new String(errors.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
                return new Command(done ? process.exitValue() : -1, !done, bytes, exceeded.get(), diagnostics);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new IOException("无法读取 Docker 输出", failure);
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static FutureTask<byte[]> readOutput(java.io.InputStream input, int capacity, AtomicBoolean exceeded) {
        var output = new FutureTask<byte[]>(() -> {
            try (var stream = input; var bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int size; (size = stream.read(buffer)) != -1;) {
                    int retained = Math.min(size, capacity - bytes.size());
                    bytes.write(buffer, 0, retained);
                    if (retained < size) {
                        exceeded.set(true);
                    }
                }
                return bytes.toByteArray();
            }
        });
        Thread reader = new Thread(output, "codeguard-docker-output");
        reader.setDaemon(true);
        reader.start();
        return output;
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
