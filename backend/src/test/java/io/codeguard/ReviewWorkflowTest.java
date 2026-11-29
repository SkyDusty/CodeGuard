package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

class ReviewWorkflowTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    M2Fixture fixture;
    EvidenceStore evidence;
    MockEnvironment env;
    AgentProcess agent;
    VerificationRunner runner;

    @BeforeEach
    void prepare() throws Exception {
        fixture = M2Fixture.create(temp.resolve("repo"));
        evidence = new EvidenceStore(temp.resolve("data"), json);
        env = new MockEnvironment().withProperty("CODEGUARD_LOCAL_TOKEN", UUID.randomUUID().toString())
                .withProperty("CODEGUARD_REVIEW_QUEUE_CAPACITY", "1").withProperty("CODEGUARD_TASK_TIMEOUT_SECONDS", "10");
        agent = mock(AgentProcess.class);
        runner = mock(VerificationRunner.class);
    }

    @Test
    void concurrentSameRequestCreatesOneJobAndConflictingInputIsRejected() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            entered.countDown(); release.await(); return new AgentProcess.Outcome(false, "UNIT_FINISH", 0);
        });
        try (var workflow = workflow()) {
            var clients = Executors.newFixedThreadPool(8);
            try {
                java.util.concurrent.Callable<String> submission = () -> workflow.submit(input("same")).job().reviewId();
                var results = clients.invokeAll(java.util.Collections.nCopies(8, submission));
                var ids = results.stream().map(future -> { try { return future.get(); } catch(Exception e) { throw new RuntimeException(e); } }).distinct().toList();
                assertThat(ids).hasSize(1);
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(workflow.status(ids.get(0)).state()).isEqualTo(ReviewJob.State.ANALYZING);
                assertThatThrownBy(() -> workflow.submit(new ReviewJob.Input(fixture.repo().toString(), fixture.base(), fixture.normal(), "same")))
                        .isInstanceOfSatisfying(ResponseStatusException.class, failure -> assertThat(failure.getStatusCode().value()).isEqualTo(409));
                assertThat(new JobStore(evidence, json).load()).hasSize(1);
            } finally { release.countDown(); clients.shutdownNow(); }
        }
    }

    @Test
    void refusesASecondServiceUsingTheSameDataDirectory() throws Exception {
        try (var first = workflow()) {
            assertThatThrownBy(this::workflow).isInstanceOf(java.io.IOException.class).hasMessageContaining("数据目录");
        }
    }

    @Test
    void rejectsFullQueueWithoutExecutingTheRejectedJob() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executed = new AtomicInteger();
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            executed.incrementAndGet(); entered.countDown(); release.await(); return new AgentProcess.Outcome(false, "UNIT_FINISH", 0);
        });
        try (var workflow = workflow()) {
            workflow.submit(input("one"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(workflow.submit(input("two")).httpStatus()).isEqualTo(202);
            var rejected = workflow.submit(input("three"));
            assertThat(rejected.httpStatus()).isEqualTo(429);
            assertThat(rejected.job().failureReason()).isEqualTo("QUEUE_FULL");
            assertThat(workflow.submit(input("three")).job().reviewId()).isEqualTo(rejected.job().reviewId());
            assertThat(executed.get()).isEqualTo(1);
            release.countDown();
        }
    }

    @Test
    void publishesReportThenCompletesAndKeepsTaskDataIsolated() throws Exception {
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            ReviewSession session = call.getArgument(0);
            session.initialSummary();
            session.execute("inspect", "inspectCode", Map.of("side", "TARGET", "path", M2Fixture.POLICY, "startLine", 4));
            session.execute("submit", "submitReview", Map.of("summary", "unit controlled agent", "findings", List.of(), "coverageNote", "unit-only"));
            session.publish();
            return new AgentProcess.Outcome(true, "", 0);
        });
        try (var workflow = workflow()) {
            String first = workflow.submit(input("defect")).job().reviewId();
            awaitTerminal(workflow, first);
            var normal = new ReviewJob.Input(fixture.repo().toString(), fixture.base(), fixture.normal(), "normal");
            String second = workflow.submit(normal).job().reviewId();
            awaitTerminal(workflow, second);
            assertThat(workflow.status(first).state()).isEqualTo(ReviewJob.State.COMPLETED);
            assertThat(workflow.report(first).path("targetCommit").asText()).isEqualTo(fixture.defect());
            assertThat(workflow.report(second).path("targetCommit").asText()).isEqualTo(fixture.normal());
            String foreign = workflow.report(first).path("evidence").get(0).path("evidenceId").asText();
            assertThat(evidence.read(second, foreign)).isNull();
            assertThatThrownBy(() -> workflow.execute(first, "late", "inspectCode", Map.of()))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(workflow.status(first).state()).isEqualTo(ReviewJob.State.COMPLETED);
        }
    }

    @Test
    void failuresAndInvalidCommitsArePersistedWithoutFormalReport() throws Exception {
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt()))
                .thenReturn(new AgentProcess.Outcome(false, "MODEL_ERROR", 0));
        try (var workflow = workflow()) {
            String id = workflow.submit(input("failure")).job().reviewId();
            awaitTerminal(workflow, id);
            assertThat(workflow.status(id).failureReason()).isEqualTo("MODEL_ERROR");
            assertThatThrownBy(() -> workflow.report(id)).isInstanceOfSatisfying(ResponseStatusException.class,
                    failure -> assertThat(failure.getStatusCode().value()).isEqualTo(409));
            String invalid = workflow.submit(new ReviewJob.Input(fixture.repo().toString(), fixture.base(), "0".repeat(40), "invalid")).job().reviewId();
            awaitTerminal(workflow, invalid);
            assertThat(workflow.status(invalid).state()).isEqualTo(ReviewJob.State.FAILED);
            assertThat(Files.exists(evidence.task(invalid).resolve("job.json"))).isTrue();
        }
    }

    @Test
    void concurrentSameVerificationUsesOneTestWorkerAndKeepsStatusQueryable() throws Exception {
        var agentReady = new CountDownLatch(1);
        var finishAgent = new CountDownLatch(1);
        var runnerReady = new CountDownLatch(1);
        var finishRunner = new CountDownLatch(1);
        var codeId = new java.util.concurrent.atomic.AtomicReference<String>();
        String verificationId = UUID.randomUUID().toString();
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            ReviewSession session = call.getArgument(0);
            session.initialSummary();
            codeId.set(json.valueToTree(session.execute("inspect", "inspectCode", Map.of("side", "TARGET",
                    "path", M2Fixture.POLICY, "startLine", 4))).path("evidenceId").asText());
            session.execute("search", "searchEvidence", Map.of("scope", "TESTS", "query", "DiscountPolicy"));
            agentReady.countDown(); finishAgent.await();
            return new AgentProcess.Outcome(false, "UNIT_FINISH", 0);
        });
        when(runner.run(any(), anyString(), anyList())).thenAnswer(call -> {
            assertThat(Thread.currentThread().getName()).startsWith("codeguard-verification");
            M2Review review = call.getArgument(0);
            runnerReady.countDown(); finishRunner.await();
            var result = new VerificationResult(verificationId, review.id(), fixture.defect(), "unit", "unit",
                    List.of("example.DiscountPolicyTest"), VerificationResult.Status.INCONCLUSIVE, -1, 0,
                    List.of(), "unit-only execution deduplication", "", true);
            var records = review.verificationInput(fixture.defect(), List.of("example.DiscountPolicyTest")).records();
            Files.createDirectories(records);
            json.writeValue(records.resolve(verificationId + ".json").toFile(), result);
            return result;
        });
        try (var workflow = workflow()) {
            String id = workflow.submit(input("verify")).job().reviewId();
            assertThat(agentReady.await(5, TimeUnit.SECONDS)).isTrue();
            var callbacks = Executors.newFixedThreadPool(2);
            try {
                Map<String, Object> args = Map.of("testIds", List.of("example.DiscountPolicyTest"), "hypothesis", "unit-only",
                        "evidenceIds", List.of(codeId.get()));
                var first = callbacks.submit(() -> workflow.execute(id, "verify-1", "runVerification", args));
                assertThat(runnerReady.await(5, TimeUnit.SECONDS)).isTrue();
                var second = callbacks.submit(() -> workflow.execute(id, "verify-2", "runVerification", args));
                assertThat(workflow.status(id).state()).isEqualTo(ReviewJob.State.VERIFYING);
                finishRunner.countDown();
                assertThat(json.valueToTree(first.get(5, TimeUnit.SECONDS)).path("verificationId").asText()).isEqualTo(verificationId);
                assertThat(json.valueToTree(second.get(5, TimeUnit.SECONDS)).path("verificationId").asText()).isEqualTo(verificationId);
                assertThat(workflow.status(id).state()).isEqualTo(ReviewJob.State.ANALYZING);
                verify(runner, times(1)).run(any(), anyString(), anyList());
            } finally { finishRunner.countDown(); finishAgent.countDown(); callbacks.shutdownNow(); }
        }
    }

    @Test
    void overallTimeoutKillsControlledNodeAndPersistsFailedJob() throws Exception {
        Path runtime = temp.resolve("runtime/dist");
        Files.createDirectories(runtime);
        Files.writeString(runtime.resolve("full-review-main.js"), "process.stdin.resume(); setInterval(() => {}, 1000);\n");
        env.withProperty("CODEGUARD_RUNTIME_DIR", runtime.getParent().toString())
                .withProperty("CODEGUARD_TASK_TIMEOUT_SECONDS", "2");
        try (var workflow = new ReviewWorkflow(env, evidence, json, () -> 8080, new AgentProcess(json), runner)) {
            String id = workflow.submit(input("timeout")).job().reviewId();
            awaitTerminal(workflow, id);
            assertThat(workflow.status(id).state()).isEqualTo(ReviewJob.State.FAILED);
            assertThat(workflow.status(id).failureReason()).isEqualTo("TASK_DEADLINE");
            var child = json.readTree(evidence.task(id).resolve("agent-process.json").toFile());
            assertThat(ProcessHandle.of(child.path("pid").asLong()).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            assertThat(Files.exists(evidence.task(id).resolve("snapshot").resolve(M2Fixture.POLICY))).isTrue();
            assertThatThrownBy(() -> workflow.execute(id, "late", "inspectCode", Map.of()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void interruptedShutdownKeepsOwnershipUntilTheWorkerActuallyExits() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(agent.run(any(), any(), anyString(), anyInt(), anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            boolean finished = false;
            while (!finished) {
                try { release.await(); finished = true; }
                catch (InterruptedException cleanupInProgress) { /* 模拟收到取消后仍在清理的 worker。 */ }
            }
            return new AgentProcess.Outcome(false, "UNIT_FINISH", 0);
        });
        ReviewWorkflow first = workflow();
        try {
            first.submit(input("slow-close"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread closer = new Thread(() -> { Thread.currentThread().interrupt(); first.close(); });
            closer.start(); closer.join(5_000);
            assertThat(closer.isAlive()).isFalse();
            assertThatThrownBy(() -> { try (var second = workflow()) { /* 必须拒绝第二实例。 */ } })
                    .isInstanceOf(java.io.IOException.class).hasMessageContaining("数据目录");
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            ReviewWorkflow restored = null;
            while (restored == null && System.nanoTime() < deadline) {
                try { restored = workflow(); }
                catch (java.io.IOException busy) { Thread.sleep(20); }
            }
            assertThat(restored).isNotNull();
            restored.close();
        } finally { release.countDown(); first.close(); }
    }

    private ReviewWorkflow workflow() throws Exception {
        return new ReviewWorkflow(env, evidence, json, () -> 8080, agent, runner);
    }
    private ReviewJob.Input input(String request) {
        return new ReviewJob.Input(fixture.repo().toString(), fixture.base(), fixture.defect(), request);
    }
    static void awaitTerminal(ReviewWorkflow workflow, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!workflow.status(id).state().terminal() && System.nanoTime() < deadline) { Thread.sleep(20); }
        assertThat(workflow.status(id).state().terminal()).isTrue();
    }
}
