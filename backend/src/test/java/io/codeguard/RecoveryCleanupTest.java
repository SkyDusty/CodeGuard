package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class RecoveryCleanupTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();

    @Test
    void restartInterruptsAllUnfinishedJobsButPreservesHistoryAndRequestIds() throws Exception {
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        var store = new JobStore(evidence, json);
        var created = store.create(input("created"));
        var analyzing = store.create(input("analyzing")); analyzing.start(240);
        var verifying = store.create(input("verifying")); verifying.start(240); verifying.verifying();
        var completed = store.create(input("completed")); completed.start(240);
        Path completeDir = store.directory(completed.snapshot().reviewId());
        json.writeValue(completeDir.resolve("report.json").toFile(), Map.of("reviewId", completed.snapshot().reviewId(),
                "baseCommit", "a".repeat(40), "targetCommit", "b".repeat(40)));
        Files.writeString(completeDir.resolve("report.md"), "unit-only history record"); completed.complete();
        Path kept = store.directory(verifying.snapshot().reviewId()).resolve("evidence"); Files.createDirectory(kept);
        Files.writeString(kept.resolve("unit.txt"), "keep interrupted evidence");
        var agent = mock(AgentProcess.class);
        var env = new MockEnvironment().withProperty("CODEGUARD_LOCAL_TOKEN", "unit-only");
        try (var workflow = new ReviewWorkflow(env, evidence, json, () -> 8080, agent, mock(VerificationRunner.class))) {
            for (var job : List.of(created, analyzing, verifying)) {
                var restored = workflow.status(job.snapshot().reviewId());
                assertThat(restored.state()).isEqualTo(ReviewJob.State.FAILED);
                assertThat(restored.failureReason()).isEqualTo("INTERRUPTED");
                assertThat(Files.exists(store.directory(restored.reviewId()).resolve("recovery.json"))).isTrue();
            }
            assertThat(Files.readString(kept.resolve("unit.txt"))).contains("keep");
            assertThat(workflow.status(completed.snapshot().reviewId()).state()).isEqualTo(ReviewJob.State.COMPLETED);
            assertThat(workflow.report(completed.snapshot().reviewId()).path("targetCommit").asText()).isEqualTo("b".repeat(40));
            assertThat(workflow.submit(input("created")).job().reviewId()).isEqualTo(created.snapshot().reviewId());
            verifyNoInteractions(agent);
        }
    }

    @Test
    void neverKillsAProcessOrContainerWhoseRecordCannotProveOwnership() throws Exception {
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        var store = new JobStore(evidence, json);
        var job = store.create(input("bad-record"));
        Path dir = store.directory(job.snapshot().reviewId());
        json.writeValue(dir.resolve("agent-process.json").toFile(), Map.of("reviewId", job.snapshot().reviewId(),
                "pid", ProcessHandle.current().pid(), "startedAt", Instant.now().toString(), "script", "unrelated"));
        Files.createDirectory(dir.resolve("verifications"));
        json.writeValue(dir.resolve("verifications/bad.json").toFile(), Map.of("reviewId", "foreign", "containerName", "unrelated"));
        new RecoveryCleanup(store, json).recover(job.snapshot());
        var recovery = json.readTree(dir.resolve("recovery.json").toFile());
        assertThat(recovery.path("node").asText()).isEqualTo("UNCONFIRMED");
        assertThat(recovery.path("containers").get(0).path("result").asText()).isEqualTo("INVALID_RECORD");
        assertThat(ProcessHandle.current().isAlive()).isTrue();
    }

    @Test
    void recordsActualNodeCleanupOrExplicitPlatformLimitationWithoutGuessing() throws Exception {
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        var store = new JobStore(evidence, json);
        var job = store.create(input("node"));
        Path dir = store.directory(job.snapshot().reviewId());
        Path script = temp.resolve("controlled-node.mjs");
        Files.writeString(script, "setInterval(() => {}, 1000);\n");
        Process child = new ProcessBuilder("node", script.toString(), "--codeguard-review=" + job.snapshot().reviewId()).start();
        try {
            boolean argumentsAvailable = child.info().arguments().isPresent();
            json.writeValue(dir.resolve("agent-process.json").toFile(), Map.of("reviewId", job.snapshot().reviewId(),
                    "pid", child.pid(), "startedAt", child.info().startInstant().map(Instant::toString).orElse(""),
                    "script", script.toString()));
            new RecoveryCleanup(store, json).recover(job.snapshot());
            var record = json.readTree(dir.resolve("recovery.json").toFile());
            String outcome = record.path("node").asText();
            assertThat(outcome).isIn("REMOVED", "UNCONFIRMED");
            if (outcome.equals("REMOVED")) { assertThat(child.isAlive()).isFalse(); }
            else { assertThat(child.isAlive()).isTrue(); }
            json.writeValue(Path.of("target/m5-node-recovery.json").toFile(), Map.of("outcome", outcome,
                    "argumentsAvailable", argumentsAvailable));
        } finally { child.destroyForcibly(); child.waitFor(); }
    }

    private ReviewJob.Input input(String request) { return new ReviewJob.Input(temp.toString(), "a".repeat(40), "b".repeat(40), request); }
}
