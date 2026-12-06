package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** submitBranchSummary 校验与分支关闭状态（不依赖 Docker / Mockito）。 */
class BranchSummaryTest {
    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void acceptsLegalSummaryAndClosesOnlyThatBranch() throws Exception {
        var session = session();
        var points = (List<M2Review.ChangePoint>) session.changePoints();
        String branchId = points.get(0).branchId();
        String evidenceId = points.get(0).base().evidenceId();

        var accepted = session.execute("call-1", "submitBranchSummary", Map.of(
                "branchId", branchId, "goal", "边界回归", "conclusion", "阈值从 >= 改为 >", 
                "evidenceIds", List.of(evidenceId), "testsFound", List.of(), "uncertainties", "无"));
        assertThat(accepted).isEqualTo(Map.of("accepted", true, "branchId", branchId));
        // 分支关闭：同分支再次提交被拒，但任务未关闭。
        assertThatThrownBy(() -> session.execute("call-2", "submitBranchSummary", Map.of(
                "branchId", branchId, "goal", "g", "conclusion", "c",
                "evidenceIds", List.of(evidenceId), "testsFound", List.of(), "uncertainties", "无")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("分支已关闭");
        assertThat(session.accepted()).isFalse();
        // 小结已落盘。
        assertThat(session.directory().resolve("branch-summaries").resolve(branchId + ".json")).exists();
    }

    @Test
    void rejectsUnknownBranchAndFakeEvidence() throws Exception {
        var session = session();
        var points = (List<M2Review.ChangePoint>) session.changePoints();
        String evidenceId = points.get(0).base().evidenceId();

        assertThatThrownBy(() -> session.execute("call-1", "submitBranchSummary", Map.of(
                "branchId", "branch-999", "goal", "g", "conclusion", "c",
                "evidenceIds", List.of(evidenceId), "testsFound", List.of(), "uncertainties", "无")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知分支");
        assertThatThrownBy(() -> session.execute("call-2", "submitBranchSummary", Map.of(
                "branchId", points.get(0).branchId(), "goal", "g", "conclusion", "c",
                "evidenceIds", List.of("not-an-evidence"), "testsFound", List.of(), "uncertainties", "无")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnreturnedTestIdInTestsFound() throws Exception {
        var session = session();
        var points = (List<M2Review.ChangePoint>) session.changePoints();
        String evidenceId = points.get(0).base().evidenceId();
        assertThatThrownBy(() -> session.execute("call-1", "submitBranchSummary", Map.of(
                "branchId", points.get(0).branchId(), "goal", "g", "conclusion", "c",
                "evidenceIds", List.of(evidenceId), "testsFound", List.of("example.DiscountPolicyTest"),
                "uncertainties", "无")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("testId 必须先由 TESTS 检索返回");
    }

    private ReviewSession session() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.defect(), evidence);
        return new ReviewSession(review, evidence, fixture.repo(), null, 24,
                Instant.now().plus(Duration.ofMinutes(2)), json);
    }
}
