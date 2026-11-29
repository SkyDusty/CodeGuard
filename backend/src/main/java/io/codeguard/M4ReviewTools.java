package io.codeguard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** M4 只登记一个前台任务；原 M1 / M2 入口不受影响。 */
@Component
final class M4ReviewTools {
    final ReviewSession active;
    final int maxRequests;
    final int maxTools;
    private final M2ReviewTools m2;
    private final ObjectMapper json;

    M4ReviewTools(Environment env, M2ReviewTools m2, ObjectMapper json) {
        this.m2 = m2;
        this.json = json;
        maxRequests = budget(env, "CODEGUARD_MAX_MODEL_REQUESTS", 16, 32);
        maxTools = budget(env, "CODEGUARD_MAX_TOOL_CALLS", 24, 64);
        if (!env.getProperty("CODEGUARD_M4_ENABLED", Boolean.class, false)) {
            active = null;
            return;
        }
        if (m2.active == null) { throw new IllegalArgumentException("M4 需要登记本机仓库与两个提交"); }
        int seconds = budget(env, "CODEGUARD_TASK_TIMEOUT_SECONDS", 240, 600);
        active = new ReviewSession(m2.active, m2.evidence,
                java.nio.file.Path.of(env.getRequiredProperty("CODEGUARD_REPO_PATH")),
                new VerificationRunner(env.getProperty("CODEGUARD_RUNNER_IMAGE", "codeguard-runner:m3"), Duration.ofSeconds(120)),
                maxTools, Instant.now().plusSeconds(seconds), json);
        active.configureStrategy(ReviewSession.validateStrategy(env.getProperty("CODEGUARD_REVIEW_STRATEGY", "contract-v1")));
    }

    VerificationResult readVerification(String reviewId, String verificationId) throws IOException {
        if (verificationId == null || !UUID.fromString(verificationId).toString().equals(verificationId)) {
            throw new IllegalArgumentException("需要规范 verificationId");
        }
        var task = m2.evidence.task(reviewId);
        var directory = task.resolve("verifications");
        var path = directory.resolve(verificationId + ".json");
        if (!Files.isDirectory(task, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { return null; }
        var result = json.readValue(path.toFile(), VerificationResult.class);
        if (!result.reviewId().equals(reviewId) || !result.verificationId().equals(verificationId)) { return null; }
        return result;
    }

    static int budget(Environment env, String key, int fallback, int max) {
        int value = env.getProperty(key, Integer.class, fallback);
        if (value < 1 || value > max) { throw new IllegalArgumentException(key + " 超出支持的预算"); }
        return value;
    }
}
