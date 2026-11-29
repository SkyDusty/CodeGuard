package io.codeguard;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContextModeTest {
    @TempDir Path temp;

    @Test
    void fullFileModeStaysBoundedAndKeepsRequestedLineWhenFileIsLargerThanCap() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("large-repo"));
        try (Git git = Git.open(fixture.repo().toFile())) {
            String source = "package example;\nclass Catalog {\n"
                    + java.util.stream.IntStream.range(0, 500).mapToObj(i -> "    int next" + i + "() { return " + i + "; }\n")
                        .collect(java.util.stream.Collectors.joining()) + "}\n";
            M2Fixture.write(fixture.repo(), "src/main/java/example/Catalog.java", source);
            String target = M2Fixture.commit(git, "bounded context", 9);
            var json = new ObjectMapper();
            var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), target,
                    new EvidenceStore(temp.resolve("large-data"), json), true);
            var result = json.valueToTree(review.execute("inspectCode", Map.of("side", "TARGET", "path", "src/main/java/example/Catalog.java", "startLine", 400)));
            assertThat(result.path("startLine").asInt()).isEqualTo(400);
            assertThat(result.path("endLine").asInt()).isEqualTo(503);
            assertThat(result.path("truncated").asBoolean()).isTrue();
            assertThat(result.path("snippet").asText()).startsWith("    int next397()");
            assertThat(json.writeValueAsBytes(result).length).isLessThan(16_384);
        }
        assertThatThrownBy(() -> M2Review.fullFileMode("UNBOUNDED")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fullFileModeReturnsCommitBoundWholeCandidateWhileAstModeKeepsSmallMethod() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("repo"));
        try (Git git = Git.open(fixture.repo().toFile())) {
            String source = "package example;\nclass Catalog {\n    int size() { return 3; }\n"
                    + java.util.stream.IntStream.range(0, 70).mapToObj(i -> "    int next" + i + "(int value) { return value + 1; }\n").collect(java.util.stream.Collectors.joining()) + "}\n";
            // 不需要为此单元测试解析引用，只检查有界片段和提交行号。
            M2Fixture.write(fixture.repo(), "src/main/java/example/Catalog.java", source);
            String target = M2Fixture.commit(git, "context unit fixture", 8);
            var json = new ObjectMapper();
            var evidence = new EvidenceStore(temp.resolve("data"), json);
            var ast = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), target, evidence);
            var full = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), target, evidence, true);
            Map<String, Object> args = Map.of("side", "TARGET", "path", "src/main/java/example/Catalog.java", "startLine", 3);
            var small = json.valueToTree(ast.execute("inspectCode", args));
            var whole = json.valueToTree(full.execute("inspectCode", args));
            assertThat(small.path("snippet").asText()).isEqualTo("    int size() { return 3; }");
            assertThat(small.path("fileLineCount").asInt()).isEqualTo(74);
            assertThat(small.path("completeFile").asBoolean()).isFalse();
            assertThat(whole.path("snippet").asText()).isEqualTo(source.stripTrailing());
            assertThat(whole.path("startLine").asInt()).isEqualTo(1);
            assertThat(whole.path("endLine").asInt()).isEqualTo(74);
            assertThat(whole.path("truncated").asBoolean()).isFalse();
            assertThat(whole.path("fileLineCount").asInt()).isEqualTo(74);
            assertThat(whole.path("partialLastLine").asBoolean()).isFalse();
            assertThat(whole.path("completeFile").asBoolean()).isTrue();
            assertThat(whole.path("commit").asText()).isEqualTo(target);
            var saved = evidence.read(full.id(), whole.path("evidenceId").asText());
            assertThat(saved.snippet()).isEqualTo(whole.path("snippet").asText());
            assertThat(full.contextMode()).isEqualTo("FULL_FILE");
        }
    }
}
