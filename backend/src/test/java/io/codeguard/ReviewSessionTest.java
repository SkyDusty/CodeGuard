package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReviewSessionTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    M2Fixture fixture;
    EvidenceStore evidence;
    M2Review review;
    VerificationRunner runner;
    ReviewSession session;
    String changeId;
    String codeId;

    @BeforeEach
    void prepare() throws Exception {
        fixture = M2Fixture.create(temp.resolve("repo"));
        evidence = new EvidenceStore(temp.resolve("data"), json);
        review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.defect(), evidence);
        runner = mock(VerificationRunner.class);
        session = new ReviewSession(review, evidence, fixture.repo(), runner, 24, Instant.now().plusSeconds(60), json);
        changeId = json.valueToTree(session.initialSummary()).path("change").path("target").path("evidenceId").asText();
    }

    @Test
    void acceptsEvidenceBackedReportButPublishesOnlyOnExplicitFinish() throws Exception {
        inspect();
        call("submitReview", submission(List.of(finding(changeId, codeId, List.of()))));
        assertThat(session.accepted()).isTrue();
        assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
        assertThatThrownBy(() -> call("inspectCode", inspectArgs())).isInstanceOf(IllegalStateException.class);
        session.publish();
        JsonNode report = json.readTree(session.directory().resolve("report.json").toFile());
        assertThat(report.path("findings").get(0).path("validationStatus").asText()).isEqualTo("STATIC_ONLY");
        assertThat(report.path("findings").get(0).path("codeEvidence").get(0).path("commit").asText())
                .isEqualTo(fixture.defect());
        assertThat(report.path("evidence").toString()).contains(codeId, changeId);
        assertThat(Files.readString(session.directory().resolve("report.md"))).contains(codeId, "仅运行 Target");
    }

    @Test
    void rejectsInventedCrossTaskAndWrongKindEvidenceAndAllowsCorrection() throws Exception {
        inspect();
        var other = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.normal(), evidence);
        String foreign = json.valueToTree(other.execute("inspectCode", inspectArgs())).path("evidenceId").asText();
        for (String invalid : List.of(UUID.randomUUID().toString(), foreign, codeId)) {
            assertThatThrownBy(() -> call("submitReview", submission(List.of(finding(invalid, codeId, List.of())))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var inventedVerification = finding(changeId, codeId, List.of(UUID.randomUUID().toString()));
        assertThatThrownBy(() -> call("submitReview", submission(List.of(inventedVerification))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(session.accepted()).isFalse();
        call("submitReview", submission(List.of()));
        assertThat(session.accepted()).isTrue();
        session.publish();
        assertThat(json.readTree(session.directory().resolve("report.json").toFile()).path("evidence").toString())
                .contains(codeId);
    }

    @Test
    void rejectsCompletionWithoutCodeExplorationAndModelDeclaredValidation() throws Exception {
        assertThatThrownBy(() -> call("submitReview", submission(List.of()))).isInstanceOf(IllegalArgumentException.class);
        inspect();
        var forged = new java.util.HashMap<String, Object>(finding(changeId, codeId, List.of()));
        forged.put("validationStatus", "TEST_PASSED");
        assertThatThrownBy(() -> call("submitReview", submission(List.of(forged))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyRunsReturnedTestIdsReusesResultAndDerivesValidationFromRunner() throws Exception {
        inspect();
        Map<String, Object> args = Map.of("testIds", List.of("example.DiscountPolicyTest"),
                "hypothesis", "检查方法的等值边界", "evidenceIds", List.of(codeId));
        assertThatThrownBy(() -> call("runVerification", args)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(runner);
        call("searchEvidence", Map.of("scope", "TESTS", "query", "DiscountPolicy"));
        String verificationId = UUID.randomUUID().toString();
        when(runner.run(eq(review), eq(fixture.defect()), anyList())).thenAnswer(invocation -> {
            var result = new VerificationResult(verificationId, review.id(), fixture.defect(), "sha256:test", "unit-only",
                    List.of("example.DiscountPolicyTest"), VerificationResult.Status.TEST_FAILED, 1, 10,
                    List.of(new VerificationResult.TestClass("example.DiscountPolicyTest", 1, 1, 0, 0, List.of("boundary"))),
                    "unit test of report binding", "", true);
            Files.createDirectories(session.directory().resolve("verifications"));
            json.writeValue(session.directory().resolve("verifications").resolve(verificationId + ".json").toFile(), result);
            return result;
        });
        assertThat(json.valueToTree(call("runVerification", args)).path("verificationId").asText()).isEqualTo(verificationId);
        call("runVerification", args);
        verify(runner, times(1)).run(eq(review), eq(fixture.defect()), anyList());
        call("submitReview", submission(List.of(finding(changeId, codeId, List.of(verificationId)))));
        session.publish();
        var report = json.readTree(session.directory().resolve("report.json").toFile());
        assertThat(report.path("findings").get(0).path("validationStatus").asText()).isEqualTo("TEST_FAILURE_OBSERVED");
        assertThat(session.verification(verificationId).targetCommit()).isEqualTo(fixture.defect());
    }

    @Test
    void enforcesToolBudgetAndDeadlineAndKeepsEvidenceOnFailure() throws Exception {
        session = new ReviewSession(review, evidence, fixture.repo(), runner, 1, Instant.now().plusSeconds(60), json);
        inspect();
        assertThatThrownBy(() -> call("searchEvidence", Map.of("scope", "TESTS", "query", "Discount")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("TOOL_BUDGET");
        session.fail("TOOL_BUDGET");
        assertThat(evidence.read(review.id(), codeId)).isNotNull();
        assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
        assertThat(Files.readString(session.directory().resolve("failure.json"))).contains("TOOL_BUDGET");
        var expired = new ReviewSession(review, evidence, fixture.repo(), runner, 24, Instant.now().minusMillis(1), json);
        assertThatThrownBy(() -> expired.execute("call", "inspectCode", inspectArgs()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("DEADLINE");
    }

    @Test
    void refusesToPublishAnAcceptedCandidateAfterTheDeadline() throws Exception {
        session = new ReviewSession(review, evidence, fixture.repo(), runner, 24, Instant.now().plusMillis(700), json);
        session.initialSummary();
        inspect();
        call("submitReview", submission(List.of()));
        Thread.sleep(750);
        assertThatThrownBy(() -> session.publish()).isInstanceOf(IllegalStateException.class).hasMessageContaining("DEADLINE");
        assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
    }

    @Test
    void stopsAnInFlightVerificationAndDoesNotPublishItsLateResult() throws Exception {
        inspect();
        call("searchEvidence", Map.of("scope", "TESTS", "query", "DiscountPolicy"));
        var started = new java.util.concurrent.CountDownLatch(1);
        var cleaning = new java.util.concurrent.CountDownLatch(1);
        var releaseCleanup = new java.util.concurrent.CountDownLatch(1);
        var cleanupInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        when(runner.run(eq(review), eq(fixture.defect()), anyList())).thenAnswer(invocation -> {
            started.countDown();
            try { new java.util.concurrent.CountDownLatch(1).await(); }
            catch (InterruptedException cancelled) {
                // 模拟 Runner 收到第一次取消后正在执行 docker rm，重复取消不应打断它。
                cleaning.countDown();
                try { releaseCleanup.await(); }
                catch (InterruptedException repeated) { cleanupInterrupted.set(true); }
            }
            return new VerificationResult(UUID.randomUUID().toString(), review.id(), fixture.defect(), "unit", "unit",
                    List.of("example.DiscountPolicyTest"), VerificationResult.Status.INCONCLUSIVE, -1, 0,
                    List.of(), "interrupted unit runner", "", true);
        });
        Thread worker = new Thread(() -> {
            try {
                call("runVerification", Map.of("testIds", List.of("example.DiscountPolicyTest"),
                        "hypothesis", "unit cancellation", "evidenceIds", List.of(codeId)));
            } catch (Throwable failure) { error.set(failure); }
        });
        worker.setDaemon(true);
        worker.start();
        try {
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            session.stop();
            assertThat(cleaning.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            session.fail("TASK_DEADLINE");
            releaseCleanup.countDown();
            worker.join(5_000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(error.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("TASK_DEADLINE");
            assertThat(cleanupInterrupted.get()).isFalse();
            assertThat(Files.exists(session.directory().resolve("report.json"))).isFalse();
        } finally { releaseCleanup.countDown(); worker.interrupt(); }
    }

    @Test
    void listsPomChangesAndCanFinishNoJavaTaskWithoutCallingModel() throws Exception {
        try (Git git = Git.open(fixture.repo().toFile())) {
            git.checkout().setName(fixture.base()).call();
            Files.writeString(fixture.repo().resolve("pom.xml"), Files.readString(fixture.repo().resolve("pom.xml")) + "\n");
            String target = M2Fixture.commit(git, "pom only", 7);
            var pomReview = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), target, evidence);
            var pomSession = new ReviewSession(pomReview, evidence, fixture.repo(), runner, 24, Instant.now().plusSeconds(60), json);
            assertThat(pomSession.noJavaChanges()).isTrue();
            pomSession.publishNoJavaChanges();
            var report = json.readTree(pomSession.directory().resolve("report.json").toFile());
            assertThat(report.path("outcome").asText()).isEqualTo("NO_JAVA_CHANGES");
            assertThat(report.path("otherChangedPaths").toString()).contains("pom.xml");
            assertThat(report.path("coverageNote").asText()).contains("构建语义");
        }
    }

    private Object call(String tool, Map<String, Object> args) throws Exception {
        return session.execute("call-" + UUID.randomUUID(), tool, args);
    }

    private void inspect() throws Exception {
        codeId = json.valueToTree(call("inspectCode", inspectArgs())).path("evidenceId").asText();
    }

    private static Map<String, Object> inspectArgs() {
        return Map.of("side", "TARGET", "path", M2Fixture.POLICY, "startLine", 4);
    }

    private static Map<String, Object> finding(String change, String code, List<String> verifications) {
        return Map.of("title", "边界风险", "severity", "MEDIUM", "description", "需核对等值输入的业务语义",
                "changeEvidenceIds", List.of(change), "codeEvidenceIds", List.of(code), "verificationIds", verifications);
    }

    private static Map<String, Object> submission(List<?> findings) {
        return Map.of("summary", "本次审查摘要", "findings", findings, "coverageNote", "仅覆盖已检查的代码和已选择测试");
    }
}
