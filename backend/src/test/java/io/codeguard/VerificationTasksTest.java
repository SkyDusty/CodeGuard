package io.codeguard;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerificationTasksTest {
    @TempDir Path temp;

    @Test
    void runsOnIndependentWorkerAndExposesVerifyingWithoutBlockingQueries() throws Exception {
        var store = new JobStore(new EvidenceStore(temp, new ObjectMapper()), new ObjectMapper());
        var job = store.create(new ReviewJob.Input(temp.toString(), "a".repeat(40), "b".repeat(40), "test"));
        job.start(30);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var name = new AtomicReference<String>();
        var error = new AtomicReference<Throwable>();
        try (var tasks = new VerificationTasks(1)) {
            Thread callback = new Thread(() -> {
                try {
                    tasks.run(job, () -> { name.set(Thread.currentThread().getName()); entered.countDown();
                        release.await(); return null; }, Instant.now().plusSeconds(10));
                } catch (Throwable failed) { error.set(failed); }
            });
            callback.start();
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(job.snapshot().state()).isEqualTo(ReviewJob.State.VERIFYING);
                assertThat(name.get()).startsWith("codeguard-verification");
            } finally { release.countDown(); callback.join(5_000); }
            assertThat(error.get()).isNull();
            assertThat(job.snapshot().state()).isEqualTo(ReviewJob.State.ANALYZING);
        }
    }

    @Test
    void deadlineCancelsWorkAndTerminalStateCannotReturnToAnalyzing() throws Exception {
        var store = new JobStore(new EvidenceStore(temp, new ObjectMapper()), new ObjectMapper());
        var job = store.create(new ReviewJob.Input(temp.toString(), "a".repeat(40), "b".repeat(40), "test"));
        job.start(30);
        var cleaned = new CountDownLatch(1);
        try (var tasks = new VerificationTasks(1)) {
            assertThatThrownBy(() -> tasks.run(job, () -> {
                try { Thread.sleep(30_000); } finally { cleaned.countDown(); }
                return null;
            }, Instant.now().plusMillis(150))).isInstanceOf(IllegalStateException.class).hasMessageContaining("DEADLINE");
            assertThat(cleaned.await(5, TimeUnit.SECONDS)).isTrue();
            job.fail("TASK_DEADLINE");
            assertThat(job.analyzing()).isFalse();
        }
    }
}
