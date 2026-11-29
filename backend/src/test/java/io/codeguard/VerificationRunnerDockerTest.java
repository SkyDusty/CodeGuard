package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "CODEGUARD_DOCKER_TESTS", matches = "true")
class VerificationRunnerDockerTest {
    @TempDir static Path temp;
    private static M2Fixture fixture;
    private static Path derived;
    private static String extended;
    private static String broken;
    private static String missingDependency;
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void fixtures() throws Exception {
        String repo = System.getProperty("codeguard.fixtureRepo");
        if (repo == null) {
            fixture = M2Fixture.create(temp.resolve("repo"));
        } else {
            try (Git git = Git.open(Path.of(repo).toFile())) {
                String normal = git.getRepository().resolve("refs/heads/fixture").name();
                String base = git.getRepository().resolve(normal + "^").name();
                fixture = new M2Fixture(Path.of(repo), base, normal, git.getRepository().resolve("HEAD").name());
            }
        }
        Files.writeString(temp.resolve("host-only-sentinel.txt"), "host only");
        derived = temp.resolve("derived");
        try (Git git = Git.cloneRepository().setURI(fixture.repo().toUri().toString())
                .setBranch("refs/heads/fixture").setDirectory(derived.toFile()).call()) {
            git.checkout().setName(fixture.normal()).call();
            M2Fixture.write(derived, "src/test/java/example/UnselectedTest.java", """
                    package example;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.fail;
                    class UnselectedTest { @Test void failsIfRun() { fail("unselected sentinel"); } }
                    """);
            M2Fixture.write(derived, "src/test/java/example/SkippedTest.java", """
                    package example;
                    import org.junit.jupiter.api.Test;
                    import org.junit.jupiter.api.Disabled;
                    class SkippedTest { @Disabled @Test void notExecuted() {} }
                    """);
            M2Fixture.write(derived, "src/test/java/example/SlowTest.java", """
                    package example;
                    import org.junit.jupiter.api.Test;
                    class SlowTest { @Test void sleeps() throws Exception { Thread.sleep(120_000); } }
                    """);
            M2Fixture.write(derived, "src/test/java/example/SandboxProbeTest.java", """
                    package example;
                    import java.nio.file.*;
                    import java.net.*;
                    import java.io.IOException;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.*;
                    class SandboxProbeTest {
                        @Test void verifiesIsolation() throws Exception {
                            assertTrue(Files.readString(Path.of("/proc/self/status")).lines()
                                .anyMatch(line -> line.startsWith("Uid:") && line.strip().split("\\\\s+")[1].equals("1000")));
                            assertNull(System.getenv("DASHSCOPE_API_KEY"));
                            assertNull(System.getenv("CODEGUARD_LOCAL_TOKEN"));
                            assertFalse(Files.exists(Path.of("/var/run/docker.sock")));
                            assertFalse(Files.exists(Path.of("/input/host-only-sentinel.txt")));
                            assertFalse(Files.exists(Path.of("/root/.m2/settings.xml")));
                            assertThrows(IOException.class, () -> Files.writeString(Path.of("/input/pom.xml"), "changed"));
                            assertThrows(IOException.class, () -> Files.writeString(Path.of("/opt/codeguard/settings.xml"), "changed"));
                            assertTrue(NetworkInterface.networkInterfaces().allMatch(i -> i.getName().equals("lo")));
                            try (var socket = new Socket()) {
                                assertThrows(IOException.class, () -> socket.connect(new InetSocketAddress("1.1.1.1", 443), 1000));
                            }
                            assertEquals("2147483648", Files.readString(Path.of("/sys/fs/cgroup/memory.max")).strip());
                            assertTrue(Files.getFileStore(Path.of("/work")).getTotalSpace() <= 512L * 1024 * 1024);
                            String[] cpu = Files.readString(Path.of("/sys/fs/cgroup/cpu.max")).strip().split(" ");
                            assertEquals(2, Long.parseLong(cpu[0]) / Long.parseLong(cpu[1]));
                        }
                    }
                    """);
            extended = M2Fixture.commit(git, "M3 isolation and selection tests", 4);
            M2Fixture.write(derived, "src/main/java/example/BuildError.java", "not valid Java");
            broken = M2Fixture.commit(git, "M3 compilation failure", 5);
            git.checkout().setName(extended).call();
            String pom = Files.readString(derived.resolve("pom.xml"));
            M2Fixture.write(derived, "pom.xml", pom.replace("</dependencies>",
                    "<dependency><groupId>invalid.example</groupId><artifactId>not-cached</artifactId>"
                    + "<version>1.0</version></dependency></dependencies>"));
            missingDependency = M2Fixture.commit(git, "M3 offline missing dependency", 6);
        }
    }

    @Test
    void passesNormalTargetAndRecordsActualCommit() throws Exception {
        var result = run(fixture.repo(), fixture.normal(), "example.DiscountPolicyTest", 120);
        assertThat(result.status()).isEqualTo(VerificationResult.Status.PASSED);
        assertThat(result.targetCommit()).isEqualTo(fixture.normal());
        assertThat(result.classes()).singleElement().satisfies(test -> assertThat(test.tests()).isEqualTo(1));
    }

    @Test
    void observesRealBoundaryFailureOnDefectTarget() throws Exception {
        var result = run(fixture.repo(), fixture.defect(), "example.DiscountPolicyTest", 120);
        assertThat(result.status()).isEqualTo(VerificationResult.Status.TEST_FAILED);
        assertThat(result.classes()).singleElement().satisfies(test -> {
            assertThat(test.failures()).isEqualTo(1);
            assertThat(test.failureSummaries()).anyMatch(message -> message.contains("includesThreshold"));
        });
    }

    @Test
    void excludesUnselectedFailingTestAndEnforcesSandboxBoundaries() throws Exception {
        var result = run(derived, extended, "example.DiscountPolicyTest", 120);
        assertThat(result.status()).isEqualTo(VerificationResult.Status.PASSED);
        assertThat(result.classes()).extracting(VerificationResult.TestClass::testId)
                .containsExactly("example.DiscountPolicyTest");
        var sandbox = run(derived, extended, "example.SandboxProbeTest", 120);
        assertThat(sandbox.status()).isEqualTo(VerificationResult.Status.PASSED);
    }

    @Test
    void treatsSkippedBuildFailureAndMissingDependencyAsInconclusive() throws Exception {
        assertThat(run(derived, extended, "example.SkippedTest", 120).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(run(derived, broken, "example.DiscountPolicyTest", 120).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(run(derived, missingDependency, "example.DiscountPolicyTest", 120).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
    }

    @Test
    void removesContainerAfterTimeout() throws Exception {
        var result = run(derived, extended, "example.SlowTest", 12);
        assertThat(result.status()).isEqualTo(VerificationResult.Status.TIMEOUT);
        Process check = new ProcessBuilder("docker", "inspect", result.containerName())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(check.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(check.exitValue()).isNotZero();
    }

    @Test
    void cleansContainerWhenTheCallingThreadIsInterrupted() throws Exception {
        var review = review(derived, extended);
        var input = review.verificationInput(extended, List.of("example.SlowTest"));
        var result = new AtomicReference<VerificationResult>();
        var error = new AtomicReference<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                result.set(new VerificationRunner(image(), Duration.ofSeconds(120))
                        .run(review, extended, List.of("example.SlowTest")));
            } catch (Exception failure) {
                error.set(failure);
            }
        });
        worker.setDaemon(true);
        worker.start();
        boolean running = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try {
            while (System.nanoTime() < deadline && worker.isAlive() && !running) {
                if (Files.isDirectory(input.records())) {
                    try (var records = Files.list(input.records())) {
                        var record = records.filter(path -> path.toString().endsWith(".json")).findFirst();
                        if (record.isPresent()) {
                            var metadata = JSON.readTree(record.get().toFile());
                            String name = metadata.path("containerName").asText();
                            Process inspect = new ProcessBuilder("docker", "inspect", "--format", "{{.State.Running}}", name)
                                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                            if (inspect.waitFor(3, TimeUnit.SECONDS)) {
                                running = inspect.exitValue() == 0
                                        && new String(inspect.getInputStream().readAllBytes()).trim().equals("true");
                            } else {
                                inspect.destroyForcibly();
                            }
                        }
                    }
                }
                if (!running) { Thread.sleep(100); }
            }
            assertThat(running).isTrue();
        } finally {
            worker.interrupt();
            worker.join(15_000);
        }
        assertThat(worker.isAlive()).isFalse();
        assertThat(error.get()).isNull();
        assertThat(result.get().status()).isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(result.get().cleanupSucceeded()).isTrue();
    }

    @Test
    void rejectsUnknownTestBeforeCreatingAnExecutionRecordOrContainer() throws Exception {
        var review = review(fixture.repo(), fixture.normal());
        var runner = new VerificationRunner(image(), Duration.ofSeconds(120));
        var records = review.verificationInput(fixture.normal(), List.of("example.DiscountPolicyTest")).records();
        assertThatThrownBy(() -> runner.run(review, fixture.normal(), List.of("example.NotFoundTest")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(records)).isFalse();
    }

    @Test
    void returnsInconclusiveWhenTheRunnerImageIsNotInstalled() throws Exception {
        var review = review(fixture.repo(), fixture.normal());
        var result = new VerificationRunner("codeguard-missing:" + UUID.randomUUID(), Duration.ofSeconds(30))
                .run(review, fixture.normal(), List.of("example.DiscountPolicyTest"));
        assertThat(result.status()).isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(result.classes()).isEmpty();
        assertThat(result.cleanupSucceeded()).isTrue();
    }

    private VerificationResult run(Path repo, String target, String testId, int seconds) throws Exception {
        var review = review(repo, target);
        var result = new VerificationRunner(image(), Duration.ofSeconds(seconds)).run(review, target, List.of(testId));
        Path records = Path.of(System.getProperty("codeguard.verificationDir", "target/m3-results"));
        Files.createDirectories(records);
        JSON.writeValue(records.resolve(result.verificationId() + ".json").toFile(), result);
        System.out.printf("M3_RESULT target=%s test=%s status=%s tests=%s cleanup=%s record=%s%n",
                target, testId, result.status(), result.classes().stream().mapToInt(VerificationResult.TestClass::tests).sum(),
                result.cleanupSucceeded(), records.resolve(result.verificationId() + ".json").toAbsolutePath());
        assertThat(result.cleanupSucceeded()).isTrue();
        return result;
    }

    private static M2Review review(Path repo, String target) throws Exception {
        return M2Review.open(UUID.randomUUID().toString(), repo, fixture.base(), target,
                new EvidenceStore(temp.resolve("data"), JSON));
    }

    private static String image() {
        return System.getenv().getOrDefault("CODEGUARD_RUNNER_IMAGE", "codeguard-runner:m3");
    }
}
