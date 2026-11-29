package io.codeguard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 单机任务生命周期与排队。这里没有规定 Agent 必须调用哪些代码工具。 */
@Component
final class ReviewWorkflow implements AutoCloseable {
    record Submission(int httpStatus, ReviewJob.Snapshot job) {}
    private static final Logger LOG = LoggerFactory.getLogger(ReviewWorkflow.class);
    private final Object submissionLock = new Object();
    private final Map<String, ReviewJob> jobs = new ConcurrentHashMap<>();
    private final Map<String, String> requestIndex = new HashMap<>();
    private final Map<String, ReviewSession> active = new ConcurrentHashMap<>();
    private final Map<String, FutureTask<Void>> scheduled = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor reviews;
    private final VerificationTasks verifications;
    private final JobStore store;
    private final EvidenceStore evidence;
    private final ObjectMapper json;
    private final AgentProcess agent;
    private final VerificationRunner runner;
    private final IntSupplier port;
    private final Path script;
    private final String node;
    private final String token;
    private final int seconds;
    private final int maxRequests;
    private final int maxTools;
    private final boolean fullFile;
    private final String strategy;
    private final FileChannel ownershipChannel;
    private final FileLock ownershipLock;
    private volatile boolean closing;

    @Autowired
    ReviewWorkflow(Environment env, M2ReviewTools m2, ObjectMapper json, ServletWebServerApplicationContext context) throws IOException {
        this(env, m2.evidence, json, () -> context.getWebServer().getPort(), new AgentProcess(json),
                new VerificationRunner(env.getProperty("CODEGUARD_RUNNER_IMAGE", "codeguard-runner:m3"), Duration.ofSeconds(120)));
    }

    // 只有测试在此注入受控进程 / Runner；正式构造器使用 M4 / M3 的真实实现。
    ReviewWorkflow(Environment env, EvidenceStore evidence, ObjectMapper json, IntSupplier port,
                   AgentProcess agent, VerificationRunner runner) throws IOException {
        this.evidence = evidence;
        this.json = json;
        this.port = port;
        this.agent = agent;
        this.runner = runner;
        store = new JobStore(evidence, json);
        token = env.getProperty("codeguard.local-token", env.getProperty("CODEGUARD_LOCAL_TOKEN", ""));
        if (token.isBlank()) { throw new IllegalArgumentException("需要本机 token"); }
        seconds = M4ReviewTools.budget(env, "CODEGUARD_TASK_TIMEOUT_SECONDS", 240, 600);
        maxRequests = M4ReviewTools.budget(env, "CODEGUARD_MAX_MODEL_REQUESTS", 16, 32);
        maxTools = M4ReviewTools.budget(env, "CODEGUARD_MAX_TOOL_CALLS", 24, 64);
        fullFile = M2Review.fullFileMode(env.getProperty("CODEGUARD_CONTEXT_MODE", "AST"));
        strategy = ReviewSession.validateStrategy(env.getProperty("CODEGUARD_REVIEW_STRATEGY", "contract-v1"));
        node = env.getProperty("CODEGUARD_NODE", "node");
        script = Path.of(env.getProperty("CODEGUARD_RUNTIME_DIR", "agent-runtime")).toAbsolutePath().resolve("dist/full-review-main.js");
        int capacity = M4ReviewTools.budget(env, "CODEGUARD_REVIEW_QUEUE_CAPACITY", 2, 16);
        int testCapacity = M4ReviewTools.budget(env, "CODEGUARD_VERIFICATION_QUEUE_CAPACITY", 1, 16);
        ownershipChannel = FileChannel.open(evidence.root().resolve("service.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try { lock = ownershipChannel.tryLock(); }
        catch (OverlappingFileLockException busy) { lock = null; }
        if (lock == null) { ownershipChannel.close(); throw new IOException("数据目录已由另一个 CodeGuard 服务使用"); }
        ownershipLock = lock;
        reviews = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity), work -> {
            Thread thread = new Thread(work, "codeguard-review");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        verifications = new VerificationTasks(testCapacity);
        try {
            var recovery = new RecoveryCleanup(store, json);
            for (var saved : store.load()) {
                var job = new ReviewJob(store, saved);
                if (requestIndex.putIfAbsent(saved.input().requestId(), saved.reviewId()) != null) {
                    throw new IOException("数据目录存在重复 requestId");
                }
                jobs.put(saved.reviewId(), job);
                if (!saved.state().terminal()) { job.fail("INTERRUPTED"); }
                if ("INTERRUPTED".equals(job.snapshot().failureReason())) { recovery.recover(job.snapshot()); }
            }
        } catch (IOException | RuntimeException failed) {
            reviews.shutdown(); verifications.close(); releaseOwnership();
            throw failed;
        }
    }

    Submission submit(ReviewJob.Input request) throws IOException {
        ReviewJob.Input input = normalize(request);
        // 只在登记 / 幂等查重时持有这个短锁，不执行 Git、Node 或 Docker。
        synchronized (submissionLock) {
            if (closing) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_CLOSING"); }
            String existing = requestIndex.get(input.requestId());
            if (existing != null) {
                var job = jobs.get(existing).snapshot();
                if (!job.input().equals(input)) { throw new ResponseStatusException(HttpStatus.CONFLICT, "REQUEST_ID_CONFLICT"); }
                return new Submission(202, job);
            }
            ReviewJob job = store.create(input);
            String id = job.snapshot().reviewId();
            jobs.put(id, job);
            requestIndex.put(input.requestId(), id);
            var future = new FutureTask<Void>(() -> { run(job); return null; });
            scheduled.put(id, future);
            try {
                reviews.execute(future);
                return new Submission(202, job.snapshot());
            } catch (RejectedExecutionException full) {
                scheduled.remove(id);
                job.fail("QUEUE_FULL");
                return new Submission(429, job.snapshot());
            }
        }
    }

    boolean hasJob(String id) { return jobs.containsKey(id); }

    ReviewJob.Snapshot status(String id) { return job(id).snapshot(); }

    JsonNode report(String id) throws IOException {
        var job = status(id);
        if (job.state() != ReviewJob.State.COMPLETED) { throw new ResponseStatusException(HttpStatus.CONFLICT, "REPORT_NOT_READY"); }
        return json.readTree(store.directory(id).resolve("report.json").toFile());
    }

    Object execute(String id, String callId, String name, Map<String, Object> args) throws IOException {
        var state = status(id).state();
        if (state != ReviewJob.State.ANALYZING && state != ReviewJob.State.VERIFYING) {
            throw new IllegalStateException("REVIEW_NOT_RUNNING");
        }
        ReviewSession session = active.get(id);
        if (session == null) { throw new IllegalStateException("REVIEW_NOT_RUNNING"); }
        return session.execute(callId, name, args);
    }

    private ReviewJob job(String id) {
        store.directory(id); // 统一 UUID 路径边界。
        ReviewJob job = jobs.get(id);
        if (job == null) { throw new ResponseStatusException(HttpStatus.NOT_FOUND, "UNKNOWN_REVIEW"); }
        return job;
    }

    private void run(ReviewJob job) {
        String id = job.snapshot().reviewId();
        ReviewSession session = null;
        try {
            if (!job.start(seconds)) { return; }
            var input = job.snapshot().input();
            var review = M2Review.open(id, Path.of(input.repoPath()), input.baseSha(), input.targetSha(), evidence, fullFile);
            session = new ReviewSession(review, evidence, Path.of(input.repoPath()), runner, maxTools,
                    Instant.parse(job.snapshot().deadlineAt()), json, verifications, job);
            active.put(id, session);
            session.configureStrategy(strategy);
            if (closing || job.snapshot().state().terminal()) { session.stop(); return; }
            if (Instant.now().isAfter(session.deadline())) { session.stop(); job.fail("TASK_DEADLINE"); return; }
            var result = agent.run(session, script, node, port.getAsInt(), token, maxRequests, maxTools);
            if (result.success()) { job.complete(); }
            else { session.stop(); job.fail(closing ? "INTERRUPTED" : result.reason()); }
        } catch (Exception failed) {
            if (session != null) { session.stop(); }
            String reason = closing ? "INTERRUPTED" : failed instanceof IllegalArgumentException
                    ? "INVALID_REVIEW_INPUT" : "REVIEW_EXECUTION_FAILED";
            try { job.fail(reason); }
            catch (IOException stateFailure) { LOG.error("job_state_write_failed reviewId={}", id); }
        } finally {
            active.remove(id);
            scheduled.remove(id);
        }
    }

    private static ReviewJob.Input normalize(ReviewJob.Input request) throws IOException {
        if (request == null || request.repoPath() == null || request.repoPath().isBlank() || request.repoPath().length() > 1_024
                || request.baseSha() == null || !request.baseSha().matches("(?i)[0-9a-f]{40}")
                || request.targetSha() == null || !request.targetSha().matches("(?i)[0-9a-f]{40}")
                || request.requestId() == null || !request.requestId().matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("需要本机仓库、完整提交 SHA 和 1—128 位 requestId");
        }
        Path repository;
        try { repository = Path.of(request.repoPath()).toRealPath(); }
        catch (IOException invalid) { throw new IllegalArgumentException("repoPath 不可访问"); }
        if (!Files.isDirectory(repository)) { throw new IllegalArgumentException("repoPath 不是目录"); }
        return new ReviewJob.Input(repository.toString(), request.baseSha().toLowerCase(java.util.Locale.ROOT),
                request.targetSha().toLowerCase(java.util.Locale.ROOT), request.requestId());
    }

    @PreDestroy @Override public void close() {
        synchronized (submissionLock) { if (closing) { return; } closing = true; }
        for (var job : jobs.values()) {
            if (job.snapshot().state().terminal()) { continue; }
            String id = job.snapshot().reviewId();
            ReviewSession session = active.get(id);
            if (session != null) { session.stop(); }
            try { job.fail("INTERRUPTED"); }
            catch (IOException failed) { LOG.error("job_shutdown_write_failed reviewId={}", id); }
            FutureTask<Void> future = scheduled.get(id);
            if (future != null) { future.cancel(true); }
        }
        reviews.shutdown();
        verifications.close();
        try { reviews.awaitTermination(10, TimeUnit.SECONDS); }
        catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
        if (reviews.isTerminated() && verifications.terminated()) {
            releaseOwnership();
        } else {
            // 关闭等待被中断或超时时，仍由一个 daemon 持有目录锁直到旧 worker 真正退出。
            // 只等待，不再次中断 Runner；进程退出时锁也会由操作系统释放。
            Thread owner = new Thread(() -> {
                boolean interrupted = false;
                boolean done = false;
                while (!done) {
                    try {
                        reviews.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                        verifications.awaitTermination();
                        done = true;
                    } catch (InterruptedException retry) { interrupted = true; }
                }
                releaseOwnership();
                if (interrupted) { Thread.currentThread().interrupt(); }
            }, "codeguard-shutdown-owner");
            owner.setDaemon(true);
            owner.start();
        }
    }

    private void releaseOwnership() {
        try { ownershipLock.release(); ownershipChannel.close(); }
        catch (IOException failed) { LOG.warn("service_lock_release_failed"); }
    }
}
