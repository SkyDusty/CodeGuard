package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 重放历史工具参数，不重跑模型/测试，不改写历史报告或标签。 */
class ReviewCoverageTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    final Path root = Path.of("..").toAbsolutePath().normalize();

    @Test
    void historicalC02ReportsPartialSourceAndKeepsAgentClaimsSeparate() throws Exception {
        var session = replay("C02", "ast-real", false);
        var report = readReport(session);
        var coverage = coverage(report, "TARGET", "src/main/java/example/CustomerNames.java");
        assertThat(coverage.path("fileLineCount").asInt()).isEqualTo(63);
        assertThat(coverage.path("completeFile").asBoolean()).isFalse();
        assertThat(coverage.path("reads").size()).isEqualTo(1);
        assertThat(coverage.path("reads").get(0).path("startLine").asInt()).isEqualTo(1);
        assertThat(coverage.path("reads").get(0).path("endLine").asInt()).isEqualTo(20);
        String id = coverage.path("reads").get(0).path("evidenceId").asText();
        var saved = json.readTree(session.directory().resolve("evidence").resolve(id + ".json").toFile());
        assertThat(saved.path("commit").asText()).isEqualTo(report.path("targetCommit").asText());
        assertThat(saved.path("startLine").asInt()).isEqualTo(1);
        assertThat(saved.path("endLine").asInt()).isEqualTo(20);
        assertThat(report.path("agentAnalysis").path("coverageClaimsVerified").asBoolean(true)).isFalse();
        assertThat(report.path("agentAnalysis").path("coverageNote").asText()).contains("完整上下文");
        assertThat(report.path("coverageNote").asText()).doesNotContain("完整上下文");
        assertThat(report.path("summary").asText()).isNotEqualTo(report.path("agentAnalysis").path("summary").asText());
        assertThat(report.path("diffEvidence").isEmpty()).isFalse();
        String markdown = Files.readString(session.directory().resolve("report.md"));
        assertThat(markdown).contains("Java 已验证的源码读取范围", "局部文件", "文件总行数：63", "Agent 分析说明（未经核实）");
        assertThat(markdown.indexOf("完整上下文")).isGreaterThan(markdown.indexOf("Agent 分析说明（未经核实）"));
    }

    @Test
    void historicalFullFileC04NeverCountsDiffOnlyCallerAsInspectedSource() throws Exception {
        var session = replay("C04", "full-real", true);
        var report = readReport(session);
        assertThat(report.path("codeCoverage").size()).isEqualTo(2);
        for (var item : report.path("codeCoverage")) {
            assertThat(item.path("path").asText()).isEqualTo("src/main/java/example/CustomerNames.java");
            assertThat(item.path("fileLineCount").asInt()).isEqualTo(63);
            assertThat(item.path("completeFile").asBoolean()).isTrue();
            assertThat(item.path("reads").get(0).path("endLine").asInt()).isEqualTo(63);
        }
        assertThat(report.path("diffEvidence").toString()).contains("CustomerProfileService.java");
        assertThat(report.path("codeCoverage").toString()).doesNotContain("CustomerProfileService.java");
        assertThat(report.path("agentAnalysis").path("coverageNote").asText()).contains("CustomerProfileService.java", "完整源码");
    }

    @Test
    void onlyUnionOfActuallyReturnedCompleteLinesCanCoverTheWholeFile() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("ranges-repo"));
        String path = "src/main/java/example/Window.java";
        String target;
        try (Git git = Git.open(fixture.repo().toFile())) {
            M2Fixture.write(fixture.repo(), path, "package example;\n// one\n// two\n// three\nclass Window {}\n");
            target = M2Fixture.commit(git, "coverage ranges", 10);
        }
        for (boolean fillGap : List.of(false, true)) {
            var session = session(fixture.repo(), fixture.base(), target, false);
            session.initialSummary();
            var first = json.valueToTree(inspect(session, path, 1, 2));
            assertThat(first.path("fileLineCount").asInt()).isEqualTo(5);
            assertThat(first.path("completeFile").asBoolean()).isFalse();
            inspect(session, path, 4, 2);
            if (fillGap) { inspect(session, path, 3, 1); }
            submit(session, "完整源码", "已读取完整文件");
            assertThat(coverage(readReport(session), "TARGET", path).path("completeFile").asBoolean()).isEqualTo(fillGap);
        }
    }

    @Test
    void partialSingleLineCannotBecomeACompleteFileJustBecauseLineNumbersMatch() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("long-line-repo"));
        String path = "src/main/java/example/LongLine.java";
        String target;
        try (Git git = Git.open(fixture.repo().toFile())) {
            M2Fixture.write(fixture.repo(), path, "package example; class LongLine { String value = \"" + "a".repeat(4_000) + "\"; }\n");
            target = M2Fixture.commit(git, "partial line", 11);
        }
        var session = session(fixture.repo(), fixture.base(), target, false);
        session.initialSummary();
        var result = json.valueToTree(inspect(session, path, 1, 1));
        assertThat(result.path("fileLineCount").asInt()).isEqualTo(1);
        assertThat(result.path("partialLastLine").asBoolean()).isTrue();
        assertThat(result.path("completeFile").asBoolean()).isFalse();
        submit(session, "unit-only", "unit-only");
        assertThat(coverage(readReport(session), "TARGET", path).path("completeFile").asBoolean()).isFalse();
    }

    @Test
    void rejectedToolResultDoesNotRegisterSourceAsSuccessfullyReturned() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("rejected-repo"));
        var controlledJson = spy(new ObjectMapper());
        var evidence = new EvidenceStore(temp.resolve("rejected-data"), controlledJson);
        var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.defect(), evidence);
        var session = new ReviewSession(review, evidence, fixture.repo(), mock(VerificationRunner.class), 24,
                Instant.now().plusSeconds(60), controlledJson);
        session.initialSummary();
        // 受控触发服务端结果预算拒绝；保存了片段不等于工具成功返回。
        doReturn(new byte[4_097]).when(controlledJson).writeValueAsBytes(any(M2Review.Inspection.class));
        assertThatThrownBy(() -> inspect(session, M2Fixture.POLICY, 4, 10)).hasMessageContaining("RESULT_LIMIT");
        assertThatThrownBy(() -> session.execute("submit", "submitReview", Map.of("summary", "unit", "findings", List.of(), "coverageNote", "unit")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("inspectCode");
    }

    private ReviewSession replay(String id, String run, boolean fullFile) throws Exception {
        JsonNode input = null;
        for (var item : json.readTree(root.resolve("eval/cases.json").toFile())) {
            if (item.path("id").asText().equals(id)) { input = item; }
        }
        assertThat(input).isNotNull();
        var session = session(root.resolve(input.path("repo").asText()), input.path("baseSha").asText(), input.path("targetSha").asText(), fullFile);
        session.initialSummary();
        Path historical = root.resolve("eval/results/" + run + "/" + id + "/agent");
        for (String line : Files.readAllLines(historical.resolve("tool-trace.jsonl"))) {
            var event = json.readTree(line);
            if (event.path("event").asText().equals("tool_start")
                    && List.of("getChangeSummary", "inspectCode", "searchEvidence", "findReferences").contains(event.path("tool").asText())) {
                Map<String, Object> args = json.convertValue(event.path("args"), json.getTypeFactory().constructMapType(Map.class, String.class, Object.class));
                var result = json.valueToTree(session.execute(UUID.randomUUID().toString(), event.path("tool").asText(), args));
                if (event.path("tool").asText().equals("inspectCode")) {
                    assertThat(result.path("fileLineCount").asInt()).isGreaterThanOrEqualTo(result.path("endLine").asInt());
                }
            }
        }
        var old = json.readTree(historical.resolve("report.json").toFile());
        submit(session, old.path("summary").asText(), old.path("coverageNote").asText());
        // 新产物写 target/p1-results；本次重放不执行历史 runVerification，不伪造验证结果。
        Path output = Path.of("target/p1-results", id);
        Files.createDirectories(output);
        for (String file : List.of("report.json", "report.md", "tool-trace.jsonl")) {
            Files.copy(session.directory().resolve(file), output.resolve(file), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectories(output.resolve("evidence"));
        for (var item : readReport(session).path("evidence")) {
            String file = item.path("evidenceId").asText() + ".json";
            Files.copy(session.directory().resolve("evidence").resolve(file), output.resolve("evidence").resolve(file), StandardCopyOption.REPLACE_EXISTING);
        }
        return session;
    }

    private ReviewSession session(Path repo, String base, String target, boolean fullFile) throws Exception {
        var evidence = new EvidenceStore(temp.resolve("data-" + UUID.randomUUID()), json);
        var review = M2Review.open(UUID.randomUUID().toString(), repo, base, target, evidence, fullFile);
        return new ReviewSession(review, evidence, repo, mock(VerificationRunner.class), 24, Instant.now().plusSeconds(60), json);
    }

    private Object inspect(ReviewSession session, String path, int start, int count) throws Exception {
        return session.execute(UUID.randomUUID().toString(), "inspectCode", Map.of("side", "TARGET", "path", path, "startLine", start, "lineCount", count));
    }

    private void submit(ReviewSession session, String summary, String note) throws Exception {
        session.execute(UUID.randomUUID().toString(), "submitReview", Map.of("summary", summary, "findings", List.of(), "coverageNote", note));
        session.publish();
    }

    private JsonNode readReport(ReviewSession session) throws Exception {
        return json.readTree(session.directory().resolve("report.json").toFile());
    }

    private JsonNode coverage(JsonNode report, String side, String path) {
        for (var item : report.path("codeCoverage")) {
            if (item.path("side").asText().equals(side) && item.path("path").asText().equals(path)) { return item; }
        }
        fail("missing coverage: " + side + " " + path);
        return null;
    }
}
