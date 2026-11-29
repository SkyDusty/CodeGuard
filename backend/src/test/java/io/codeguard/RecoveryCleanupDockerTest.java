package io.codeguard;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "CODEGUARD_DOCKER_TESTS", matches = "true")
class RecoveryCleanupDockerTest {
    @TempDir Path temp;

    @Test
    void removesRecordedOwnedContainerAndPreservesUnconfirmedAndUnrecordedOnes() throws Exception {
        var json = new ObjectMapper();
        var store = new JobStore(new EvidenceStore(temp.resolve("data"), json), json);
        var job = store.create(new ReviewJob.Input(temp.toString(), "a".repeat(40), "b".repeat(40), "cleanup"));
        var records = store.directory(job.snapshot().reviewId()).resolve("verifications");
        Files.createDirectory(records);
        String ownId = UUID.randomUUID().toString();
        String foreignId = UUID.randomUUID().toString();
        String own = "codeguard-" + ownId;
        String foreign = "codeguard-" + foreignId;
        String unrecorded = "codeguard-" + UUID.randomUUID();
        try {
            create(own, own);
            create(foreign, "unrelated-label");
            create(unrecorded, unrecorded);
            for (var item : Map.of(ownId, own, foreignId, foreign).entrySet()) {
                json.writeValue(records.resolve(item.getKey() + ".json").toFile(), Map.of("verificationId", item.getKey(),
                        "reviewId", job.snapshot().reviewId(), "targetCommit", job.snapshot().input().targetSha(),
                        "containerName", item.getValue(), "selectedTestIds", List.of("unit.CleanupFixture")));
            }
            new RecoveryCleanup(store, json).recover(job.snapshot());
            var result = json.readTree(store.directory(job.snapshot().reviewId()).resolve("recovery.json").toFile());
            json.writeValue(Path.of("target/m5-recovery-docker.json").toFile(), result);
            assertThat(docker("inspect", "--format", "{{.Name}}", own).exit()).isNotZero();
            assertThat(docker("inspect", "--format", "{{.Name}}", foreign).exit()).isZero();
            assertThat(docker("inspect", "--format", "{{.Name}}", unrecorded).exit()).isZero();
            assertThat(result.path("containers").toString()).contains("REMOVED", "UNCONFIRMED");
        } finally {
            for (String container : List.of(own, foreign, unrecorded)) { docker("rm", "--force", container); }
        }
    }

    private void create(String name, String label) throws Exception {
        var result = docker("create", "--pull=never", "--name", name, "--network", "none", "--read-only",
                "--memory", "64m", "--cpus", "0.5", "--pids-limit", "16", "--label", "codeguard.verification=" + label,
                "--entrypoint", "/bin/sh", System.getenv().getOrDefault("CODEGUARD_RUNNER_IMAGE", "codeguard-runner:m3"),
                "-c", "sleep 120");
        assertThat(result.exit()).as(result.text()).isZero();
        assertThat(docker("start", name).exit()).isZero();
    }

    private record Result(int exit, String text) {}
    private Result docker(String... args) throws Exception {
        var command = new ArrayList<>(List.of("docker")); command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new AssertionError("Docker cleanup test timed out"); }
        return new Result(process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }
}
