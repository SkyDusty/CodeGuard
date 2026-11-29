package io.codeguard;

import java.io.IOException;
import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** M2 由操作者用环境配置登记一个任务。旧任务的证据可以独立查询。 */
@Component
final class M2ReviewTools {
    private static final Logger LOG = LoggerFactory.getLogger(M2ReviewTools.class);
    final EvidenceStore evidence;
    final M2Review active;
    final ObjectMapper json;

    M2ReviewTools(Environment env, ObjectMapper json) throws IOException {
        this.json = json;
        evidence = new EvidenceStore(Path.of(env.getProperty("CODEGUARD_EVIDENCE_DIR", ".codeguard")), json);
        String repo = env.getProperty("CODEGUARD_REPO_PATH", "");
        if (repo.isBlank()) {
            active = null;
            return;
        }
        String reviewId = env.getProperty("CODEGUARD_REVIEW_ID", "");
        if (reviewId.isBlank() && env.getProperty("CODEGUARD_M4_ENABLED", Boolean.class, false)) {
            reviewId = java.util.UUID.randomUUID().toString();
        }
        active = M2Review.open(reviewId, Path.of(repo),
                env.getRequiredProperty("CODEGUARD_BASE_SHA"), env.getRequiredProperty("CODEGUARD_TARGET_SHA"), evidence,
                M2Review.fullFileMode(env.getProperty("CODEGUARD_CONTEXT_MODE", "AST")));
        LOG.info("m2_review_registered reviewId={}", active.id());
    }
}
