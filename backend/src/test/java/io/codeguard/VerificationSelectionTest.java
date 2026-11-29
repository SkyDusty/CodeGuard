package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerificationSelectionTest {
    @TempDir Path temp;

    @Test
    void bindsDiscoveredTestIdsToTheActualTargetBeforeStartingDocker() throws Exception {
        var fixture = M2Fixture.create(temp.resolve("repo"));
        var review = M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), fixture.normal(),
                new EvidenceStore(temp.resolve("data"), new ObjectMapper()));
        var selected = review.verificationInput(fixture.normal(), List.of("example.DiscountPolicyTest"));
        assertThat(selected.targetCommit()).isEqualTo(fixture.normal());
        assertThat(selected.testClasses()).containsExactly("example.DiscountPolicyTest");
        for (String invalid : List.of("example.NoSuchTest", "*Test", "example.DiscountPolicyTest;whoami", "../pom.xml")) {
            assertThatThrownBy(() -> review.verificationInput(fixture.normal(), List.of(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> review.verificationInput(fixture.defect(), List.of("example.DiscountPolicyTest")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
