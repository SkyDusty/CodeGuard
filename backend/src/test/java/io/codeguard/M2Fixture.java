package io.codeguard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.PersonIdent;

record M2Fixture(Path repo, String base, String normal, String defect) {
    static final String POLICY = "src/main/java/example/DiscountPolicy.java";
    static final String CALLER = "src/main/java/example/CheckoutService.java";
    static final String TEST = "src/test/java/example/DiscountPolicyTest.java";
    static final String ADDED = "src/main/java/example/Added.java";
    static final String REMOVED = "src/main/java/example/Removed.java";
    static final String LONG = "src/main/java/example/LongMethod.java";

    static M2Fixture create(Path repo) throws IOException, GitAPIException {
        Files.createDirectory(repo);
        try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("fixture").call()) {
            var config = git.getRepository().getConfig();
            config.setBoolean("core", null, "autocrlf", false);
            config.save();
            write(repo, "pom.xml", """
                    <project xmlns="http://maven.apache.org/POM/4.0.0">
                        <modelVersion>4.0.0</modelVersion>
                        <groupId>example</groupId><artifactId>discount-fixture</artifactId><version>1.0</version>
                        <properties><maven.compiler.release>17</maven.compiler.release></properties>
                        <dependencies><dependency>
                            <groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>
                            <version>5.13.4</version><scope>test</scope>
                        </dependency></dependencies>
                        <build><plugins><plugin>
                            <groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId>
                            <version>3.5.6</version>
                        </plugin></plugins></build>
                    </project>
                    """);
            write(repo, POLICY, policy("amount >= 100"));
            write(repo, CALLER, """
                    package example;
                    class CheckoutService {
                        boolean applyDiscount(int total) {
                            return new DiscountPolicy().eligible(total);
                        }
                    }
                    """);
            write(repo, TEST, """
                    package example;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertTrue;
                    class DiscountPolicyTest {
                        @Test void includesThreshold() {
                            assertTrue(new DiscountPolicy().eligible(100));
                        }
                    }
                    """);
            write(repo, REMOVED, "package example; class Removed {}\n");
            write(repo, LONG, "package example;\nclass LongMethod {\n    void large() {\n"
                    + "        // Keep this method long enough to exercise real line clipping.\n".repeat(90)
                    + "    }\n}\n");
            String base = commit(git, "base", 0);
            write(repo, POLICY, policy("100 <= amount"));
            String normal = commit(git, "normal", 1);
            git.checkout().setName(base).call();
            write(repo, POLICY, policy("amount > 100"));
            Files.delete(repo.resolve(REMOVED));
            write(repo, ADDED, "package example; class Added {}\n");
            String defect = commit(git, "defect", 2);
            return new M2Fixture(repo, base, normal, defect);
        }
    }

    static String commit(Git git, String label, int minute) throws GitAPIException {
        git.add().addFilepattern(".").call();
        PersonIdent ident = new PersonIdent("CodeGuard Fixture", "fixture@example.invalid",
                Instant.parse("2025-01-01T00:00:00Z").plusSeconds(60L * minute), ZoneOffset.UTC);
        return git.commit().setAll(true).setMessage(label).setAuthor(ident).setCommitter(ident).call().name();
    }

    static void write(Path repo, String path, String content) throws IOException {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static String policy(String condition) {
        return """
                package example;
                class DiscountPolicy {
                    boolean eligible(int amount) {
                        return %s;
                    }
                }
                """.formatted(condition);
    }
}
