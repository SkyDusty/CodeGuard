package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContractReviewTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();

    @Test
    void currentToolsExposeMethodCallerContractAndPaymentCondition() throws Exception {
        var c = json.readTree(Path.of("../eval/cases.json").toFile()).get(2);
        var store = new EvidenceStore(temp, json);
        var review = M2Review.open(UUID.randomUUID().toString(), Path.of("..").resolve(c.path("repo").asText()),
                c.path("baseSha").asText(), c.path("targetSha").asText(), store);
        var method = (M2Review.Inspection) review.execute("inspectCode", Map.of("side", "TARGET",
                "path", "src/main/java/example/ReservationPolicy.java", "startLine", 4));
        assertThat(method.symbolId()).isNotNull();
        var refs = (JavaCodeIndex.References) review.execute("findReferences", Map.of("symbolId", method.symbolId()));
        assertThat(refs.matches()).anySatisfy(r -> {
            assertThat(r.path()).endsWith("ReservationService.java");
            assertThat(r.precision()).isEqualTo("RESOLVED");
        });
        var caller = refs.matches().get(0);
        var snippet = (M2Review.Inspection) review.execute("inspectCode", Map.of("side", "TARGET", "path", caller.path(), "startLine", caller.line()));
        assertThat(snippet.snippet()).contains("plusMinutes");
        // 方法前一行的注释需要单独按邻近范围补取，不能把方法体当作完整契约。
        var contract = (M2Review.Inspection) review.execute("inspectCode", Map.of("side", "TARGET", "path", caller.path(), "startLine", 6, "lineCount", 6));
        assertThat(contract.snippet()).contains("fifteen-minute", "now.isBefore");
        assertThat(store.read(review.id(), contract.evidenceId()).commit()).isEqualTo(c.path("targetSha").asText());
    }

    @Test
    void rationaleIsValidatedAndPublishedAsAnalysisWhileOldReportStillReads() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("repo"));
        var store = new EvidenceStore(temp.resolve("data"), json);
        var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.defect(), store);
        var session = new ReviewSession(review, store, fixture.repo(), null, 24, Instant.now().plusSeconds(60), json);
        session.configureStrategy("contract-v1");
        var change = json.valueToTree(session.initialSummary()).path("change").path("target").path("evidenceId").asText();
        var code = json.valueToTree(session.execute("read", "inspectCode", Map.of("side", "TARGET", "path", M2Fixture.POLICY, "startLine", 4))).path("evidenceId").asText();
        var finding = new LinkedHashMap<String,Object>(Map.of("title", "边界", "severity", "MEDIUM", "description", "语义需复核",
                "changeEvidenceIds", List.of(change), "codeEvidenceIds", List.of(code)));
        assertThatThrownBy(() -> session.execute("missing", "submitReview", Map.of("summary", "分析", "coverageNote", "局部", "findings", List.of(finding))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("rationale");
        finding.put("rationale", Map.of("triggerCondition", "", "expectedBehavior", "包含", "actualBehavior", "排除", "uncertainty", "未知"));
        assertThatThrownBy(() -> session.execute("invalid", "submitReview", Map.of("summary", "分析", "coverageNote", "局部", "findings", List.of(finding))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("triggerCondition");
        finding.put("rationale", Map.of("triggerCondition", "amount=100", "expectedBehavior", "包含门槛", "actualBehavior", "排除门槛", "uncertainty", "未验证其他调用"));
        session.execute("submit", "submitReview", Map.of("summary", "分析", "coverageNote", "局部", "findings", List.of(finding)));
        session.publish();
        var report = json.readTree(session.directory().resolve("report.json").toFile());
        assertThat(report.path("findings").get(0).path("rationale").path("triggerCondition").asText()).isEqualTo("amount=100");
        assertThat(Files.readString(session.directory().resolve("report.md"))).contains("触发条件", "语义需复核", "amount=100");
        assertThat(report.path("agentAnalysis").path("coverageClaimsVerified").asBoolean()).isFalse();
        var old = json.readTree(Path.of("../eval/results/ast-real/C03/agent/report.json").toFile());
        assertThat(old.path("findings").get(0).has("rationale")).isFalse();
        // 历史 GET 返回原 JSON，不重新按新模板渲染旧报告。
        var oldReport = json.treeToValue(old, ReviewReport.class);
        assertThat(oldReport.findings().get(0).title()).contains("默认保留时长");
        assertThat(oldReport.findings().get(0).rationale()).isNull();
    }

    @Test void arbitraryStrategyCannotBeSelected() {
        assertThatThrownBy(() -> ReviewSession.validateStrategy("file:///tmp/prompt"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("STRATEGY");
    }
}
