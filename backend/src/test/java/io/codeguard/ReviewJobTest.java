package io.codeguard;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReviewJobTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    EvidenceStore evidence;
    JobStore store;
    ReviewJob job;

    @BeforeEach
    void prepare() throws Exception {
        evidence = new EvidenceStore(temp.resolve("data"), json);
        store = new JobStore(evidence, json);
        job = store.create(new ReviewJob.Input(temp.toString(), "a".repeat(40), "b".repeat(40), "unit-request"));
    }

    @Test
    void persistsLifecycleAndRequiresReportBeforeCompleted() throws Exception {
        assertThat(job.snapshot().state()).isEqualTo(ReviewJob.State.CREATED);
        job.start(240);
        assertThat(job.snapshot().startedAt()).isNotNull();
        assertThat(job.snapshot().deadlineAt()).isNotNull();
        job.verifying();
        assertThat(job.snapshot().state()).isEqualTo(ReviewJob.State.VERIFYING);
        job.analyzing();
        job.verifying();
        job.analyzing();
        assertThatThrownBy(job::complete).isInstanceOf(IllegalStateException.class);
        writeUnitReport(job.snapshot().reviewId(), "b".repeat(40));
        assertThat(job.complete()).isTrue();
        assertThat(job.snapshot().state()).isEqualTo(ReviewJob.State.COMPLETED);
        assertThat(job.snapshot().finishedAt()).isNotNull();
        assertThat(store.load()).containsExactly(job.snapshot());
        assertThat(Files.readString(store.directory(job.snapshot().reviewId()).resolve("workflow-trace.jsonl")))
                .contains("CREATED", "VERIFYING", "COMPLETED");
    }

    @Test
    void refusesWrongReportAndNeverResurrectsTerminalJobs() throws Exception {
        assertThatThrownBy(job::verifying).isInstanceOf(IllegalStateException.class);
        job.start(10);
        writeUnitReport("wrong-task", "b".repeat(40));
        assertThatThrownBy(job::complete).isInstanceOf(IllegalStateException.class);
        job.fail("UNIT_FAILURE");
        assertThat(job.analyzing()).isFalse();
        assertThat(job.verifying()).isFalse();
        assertThat(job.complete()).isFalse();
        assertThat(job.fail("LATE_FAILURE")).isFalse();
        assertThat(job.snapshot().failureReason()).isEqualTo("UNIT_FAILURE");
        assertThat(store.load().get(0).state()).isEqualTo(ReviewJob.State.FAILED);
    }

    @Test
    void opensM2InsidePreRegisteredJobAndPreservesJobOnAnalysisError() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("repo"));
        var review = M2Review.open(job.snapshot().reviewId(), fixture.repo(), fixture.base(), fixture.normal(), evidence);
        assertThat(review.id()).isEqualTo(job.snapshot().reviewId());
        assertThat(Files.isRegularFile(store.directory(review.id()).resolve("job.json"))).isTrue();
        var invalid = store.create(new ReviewJob.Input(fixture.repo().toString(), fixture.base(), "0".repeat(40), "invalid"));
        assertThatThrownBy(() -> M2Review.open(invalid.snapshot().reviewId(), fixture.repo(), fixture.base(), "0".repeat(40), evidence))
                .isInstanceOf(Exception.class);
        assertThat(Files.isRegularFile(store.directory(invalid.snapshot().reviewId()).resolve("job.json"))).isTrue();
        invalid.fail("INVALID_REVIEW_INPUT");
        assertThat(store.load()).hasSize(2);
    }

    private void writeUnitReport(String reviewId, String target) throws Exception {
        Path dir = store.directory(job.snapshot().reviewId());
        json.writeValue(dir.resolve("report.json").toFile(), Map.of("reviewId", reviewId,
                "baseCommit", job.snapshot().input().baseSha(), "targetCommit", target));
        Files.writeString(dir.resolve("report.md"), "unit-only report publication check");
    }
}
