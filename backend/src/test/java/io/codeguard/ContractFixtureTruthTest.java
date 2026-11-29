package io.codeguard;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 新夹具双版本真值，仅写新目录；不触碰 M6 原始数据。 */
@EnabledIfEnvironmentVariable(named="CODEGUARD_CONTRACT_TRUTH", matches="true")
class ContractFixtureTruthTest {
    @TestFactory Stream<DynamicTest> truth() throws Exception {
        Path root=Path.of("..").toAbsolutePath().normalize();
        var json=new ObjectMapper();
        var cases=json.readTree(root.resolve("eval/contract/cases.json").toFile());
        var labels=json.readTree(root.resolve("eval/contract/labels.json").toFile());
        var output=root.resolve("eval/contract/truth"); Files.createDirectories(output);
        var store=new EvidenceStore(output.resolve("data"),json);
        var runner=new VerificationRunner("codeguard-runner:m3",Duration.ofSeconds(120));
        return java.util.stream.StreamSupport.stream(cases.spliterator(),false).map(c -> DynamicTest.dynamicTest(c.path("id").asText(),()->{
            var label=labels.path(c.path("id").asText());
            List<String> tests=json.convertValue(label.path("tests"),json.getTypeFactory().constructCollectionType(List.class,String.class));
            for(String side:List.of("base","target")) {
                String sha=c.path(side+"Sha").asText();
                var review=M2Review.open(UUID.randomUUID().toString(),root.resolve(c.path("repo").asText()),sha,sha,store);
                var result=runner.run(review,sha,tests);
                Files.write(output.resolve(c.path("id").asText()+"-"+side+".json"),json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
                assertThat(result.status().name()).isEqualTo(side.equals("base")?"PASSED":label.path("targetStatus").asText());
                assertThat(result.cleanupSucceeded()).isTrue();
            }
        }));
    }
}
