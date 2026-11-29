package io.codeguard;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentProcessTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    ReviewSession session;
    AgentProcess process;

    @BeforeEach
    void prepare() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("repo"));
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.normal(), evidence);
        session = new ReviewSession(review, evidence, fixture.repo(), new VerificationRunner("codeguard-runner:m3", Duration.ofSeconds(120)),
                24, Instant.now().plusSeconds(15), json);
        process = new AgentProcess(json);
    }

    @Test
    void refusesZeroExitAndClaimedSuccessWithoutAcceptedReport() throws Exception {
        var result = run("process.stdin.resume(); process.stdin.on('end', () => console.log(JSON.stringify({event:'runtime_end',success:true}))); ");
        assertThat(result.success()).isFalse();
        assertThat(result.reason()).isEqualTo("NO_VALID_SUBMISSION");
        assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
        assertThat(Files.exists(session.directory().resolve("failure.json"))).isTrue();
    }

    @Test
    void publishesOnlyWhenCandidateAndNormalProcessCompletionAgree() throws Exception {
        accept();
        var result = run("process.stdin.resume(); process.stdin.on('end', () => console.log(JSON.stringify({event:'runtime_end',success:true,requests:1}))); ");
        assertThat(result.success()).isTrue();
        assertThat(Files.exists(session.directory().resolve("report.json"))).isTrue();
        assertThat(Files.exists(session.directory().resolve("report.md"))).isTrue();
        assertThat(Files.readString(session.directory().resolve("runtime-stats.json"))).contains("requests");
    }

    @Test
    void keepsAcceptedCandidateUnpublishedOnNonzeroExit() throws Exception {
        accept();
        var result = run("process.stdin.resume(); process.stdin.on('end', () => { console.log(JSON.stringify({event:'runtime_end',success:false,reason:'MODEL_ERROR'})); process.exitCode=1; });");
        assertThat(result.success()).isFalse();
        assertThat(result.reason()).isEqualTo("MODEL_ERROR");
        assertThat(Files.exists(session.directory().resolve("candidate-report.json"))).isTrue();
        assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
    }

    @Test
    void killsChildAtOverallDeadlineAndPreservesFailureReason() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("timeout-repo"));
        var evidence = new EvidenceStore(temp.resolve("timeout-data"), json);
        var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.normal(), evidence);
        session = new ReviewSession(review, evidence, fixture.repo(), new VerificationRunner("codeguard-runner:m3", Duration.ofSeconds(120)),
                24, Instant.now().plusMillis(500), json);
        var result = run("process.stdin.resume(); setInterval(() => {}, 1000);");
        assertThat(result.success()).isFalse();
        assertThat(result.reason()).isEqualTo("TASK_DEADLINE");
        assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
    }

    private AgentProcess.Outcome run(String controlledChild) throws Exception {
        Path script = temp.resolve("controlled-child.mjs");
        Files.writeString(script, controlledChild);
        return process.run(session, script, "node", 8080, UUID.randomUUID().toString(), 16, 24);
    }

    private void accept() throws Exception {
        session.initialSummary();
        session.execute("inspect", "inspectCode", Map.of("side", "TARGET", "path", M2Fixture.POLICY, "startLine", 4));
        session.execute("submit", "submitReview", Map.of("summary", "unit process lifecycle", "findings", List.of(),
                "coverageNote", "unit test only; no real model"));
    }
}
