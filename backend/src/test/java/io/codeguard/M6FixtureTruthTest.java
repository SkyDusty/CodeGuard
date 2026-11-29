package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 离线建立评测真值；与在线 Agent 仅验证 Target 的能力严格区分。 */
@EnabledIfEnvironmentVariable(named = "CODEGUARD_EVAL_TRUTH", matches = "true")
class M6FixtureTruthTest {
    @TestFactory
    Stream<DynamicTest> baseAndTargetTruth() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        var json = new ObjectMapper();
        var cases = json.readTree(root.resolve("eval/cases.json").toFile());
        var labels = json.readTree(root.resolve("eval/labels.json").toFile());
        var evidence = new EvidenceStore(root.resolve("eval/truth/data"), json);
        var runner = new VerificationRunner("codeguard-runner:m3", Duration.ofSeconds(120));
        return java.util.stream.StreamSupport.stream(cases.spliterator(), false).map(c -> DynamicTest.dynamicTest(c.path("id").asText(), () -> {
            String id = c.path("id").asText();
            var label = labels.path(id);
            List<String> tests = json.convertValue(label.path("tests").isEmpty() ? label.path("truthSmokeTests") : label.path("tests"),
                    json.getTypeFactory().constructCollectionType(List.class, String.class));
            for (String side : List.of("base", "target")) {
                String sha = c.path(side + "Sha").asText();
                var review = M2Review.open(UUID.randomUUID().toString(), root.resolve(c.path("repo").asText()), sha, sha, evidence);
                var result = runner.run(review, sha, tests);
                Path output = root.resolve("eval/truth/" + id + "-" + side + ".json");
                Files.write(output, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
                assertThat(result.status().name()).as(id + " " + side).isEqualTo(label.path(side + "Status").asText());
                assertThat(result.classes()).isNotEmpty();
                assertThat(result.cleanupSucceeded()).isTrue();
                assertThat(result.targetCommit()).isEqualTo(sha);
            }
        }));
    }
}
