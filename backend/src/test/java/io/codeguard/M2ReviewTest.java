package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class M2ReviewTest {
    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void paginatesRealChangesWithOneBasedRangesAndHandlesEmptyDiff() throws Exception {
        String exportDir = System.getProperty("codeguard.fixtureDir");
        Path repo = exportDir == null ? temp.resolve("repo") : Path.of(exportDir).toAbsolutePath();
        M2Fixture fixture = M2Fixture.create(repo);
        M2Review review = review(fixture, fixture.defect());

        JsonNode first = invoke(review, "getChangeSummary", Map.of());
        assertThat(first.path("totalHunks").asInt()).isEqualTo(3);
        assertThat(first.path("change").path("path").asText()).isEqualTo(M2Fixture.POLICY);
        assertThat(first.at("/change/baseRange/startLine").asInt()).isEqualTo(4);
        assertThat(first.at("/change/targetRange/endLine").asInt()).isEqualTo(4);
        assertThat(first.at("/change/base/snippet").asText()).contains("amount >= 100");
        assertThat(first.at("/change/target/snippet").asText()).contains("amount > 100");
        assertThat(invoke(review, "getChangeSummary", Map.of("cursor", 1)).at("/change/type").asText()).isEqualTo("ADD");
        JsonNode deleted = invoke(review, "getChangeSummary", Map.of("cursor", 2));
        assertThat(deleted.at("/change/type").asText()).isEqualTo("DELETE");
        assertThat(deleted.at("/change/target").isNull()).isTrue();
        assertThat(invoke(review(fixture, fixture.base()), "getChangeSummary", Map.of())
                .path("totalHunks").asInt()).isZero();
        assertThat(invoke(review(fixture, fixture.normal()), "getChangeSummary", Map.of())
                .at("/change/target/snippet").asText()).contains("100 <= amount");
        if (exportDir != null) {
            System.out.printf("M2_FIXTURE repo=%s base=%s normal=%s defect=%s%n",
                    fixture.repo(), fixture.base(), fixture.normal(), fixture.defect());
        }
    }

    @Test
    void inspectsBothCommitsDespiteDirtyWorktreeAndReadsPersistedEvidence() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        M2Fixture.write(fixture.repo(), M2Fixture.POLICY, "dirty worktree\n");
        M2Review review = review(fixture, fixture.defect());
        JsonNode base = inspect(review, "BASE", M2Fixture.POLICY, 4);
        JsonNode target = inspect(review, "TARGET", M2Fixture.POLICY, 4);
        assertThat(base.path("snippet").asText()).contains("amount >= 100");
        assertThat(target.path("snippet").asText()).contains("amount > 100").doesNotContain("dirty");
        assertThat(target.path("startLine").asInt()).isEqualTo(3);
        assertThat(target.path("endLine").asInt()).isEqualTo(5);
        assertThat(target.path("method").asText()).isEqualTo("eligible");
        assertThat(target.path("className").asText()).isEqualTo("example.DiscountPolicy");
        String id = target.path("evidenceId").asText();
        var stored = new EvidenceStore(temp.resolve("data"), json).read(review.id(), id);
        assertThat(stored.commit()).isEqualTo(fixture.defect());
        assertThat(stored.path()).isEqualTo(M2Fixture.POLICY);
        assertThat(stored.startLine()).isEqualTo(3);
        assertThat(stored.snippet()).isEqualTo(target.path("snippet").asText());
    }

    @Test
    void resolvesRealCallerAndLabelsUnresolvedSameNameCallsAsCandidates() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        String unknown = "src/main/java/example/UnknownCaller.java";
        M2Fixture.write(fixture.repo(), unknown,
                "package example; class UnknownCaller { boolean call(MissingType x) { return x.eligible(1); } }\n");
        String target;
        try (Git git = Git.open(fixture.repo().toFile())) {
            target = M2Fixture.commit(git, "unresolved call", 3);
        }
        M2Review review = review(fixture, target);
        String symbolId = inspect(review, "TARGET", M2Fixture.POLICY, 4).path("symbolId").asText();
        var references = invoke(review, "findReferences", Map.of("symbolId", symbolId)).path("matches");
        assertThat(references).anyMatch(hit -> hit.path("path").asText().equals(M2Fixture.CALLER)
                && hit.path("precision").asText().equals("RESOLVED"));
        assertThat(references).anyMatch(hit -> hit.path("path").asText().equals(unknown)
                && hit.path("precision").asText().equals("CANDIDATE"));
        var tests = invoke(review, "searchEvidence", Map.of("scope", "TESTS", "query", "DiscountPolicy"));
        assertThat(tests.at("/matches/0/testId").asText()).isEqualTo("example.DiscountPolicyTest");
        assertThat(tests.at("/matches/0/path").asText()).isEqualTo(M2Fixture.TEST);
    }

    @Test
    void clipsSnippetWithoutInventingLineNumbersAndRejectsUnsafePaths() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        var review = review(fixture, fixture.defect());
        JsonNode clipped = inspect(review, "TARGET", M2Fixture.LONG, 30);
        List<String> original = Files.readAllLines(fixture.repo().resolve(M2Fixture.LONG));
        int first = clipped.path("startLine").asInt();
        int last = clipped.path("endLine").asInt();
        assertThat(clipped.path("truncated").asBoolean()).isTrue();
        assertThat(first).isLessThanOrEqualTo(30);
        assertThat(last).isGreaterThanOrEqualTo(30);
        assertThat(last - first + 1).isLessThanOrEqualTo(60);
        assertThat(clipped.path("snippet").asText()).isEqualTo(String.join("\n", original.subList(first - 1, last)));
        assertThat(json.writeValueAsBytes(clipped).length).isLessThanOrEqualTo(4096);
        for (String unsafe : List.of("../outside.java", "C:/outside.java", "/outside.java", "src\\outside.java")) {
            assertThatThrownBy(() -> inspect(review, "TARGET", unsafe, 1)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void excludesGitSymlinkFromCommitReadsAndSnapshot() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        String link = "src/main/java/example/Link.java";
        String target;
        try (Git git = Git.open(fixture.repo().toFile());
             var inserter = git.getRepository().newObjectInserter()) {
            var blob = inserter.insert(Constants.OBJ_BLOB, "../secret.java".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            inserter.flush();
            var editor = git.getRepository().lockDirCache().editor();
            editor.add(new DirCacheEditor.PathEdit(link) {
                @Override public void apply(org.eclipse.jgit.dircache.DirCacheEntry entry) {
                    entry.setFileMode(FileMode.SYMLINK);
                    entry.setObjectId(blob);
                }
            });
            editor.commit();
            target = git.commit().setMessage("Git symlink entry").call().name();
        }
        M2Review review = review(fixture, target);
        assertThatThrownBy(() -> inspect(review, "TARGET", link, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(temp.resolve("data").resolve(review.id()).resolve("snapshot").resolve(link))).isFalse();
    }

    @Test
    void mapsCrOnlyChangesAndKeepsModeOnlyChanges() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        String before;
        String after;
        try (Git git = Git.open(fixture.repo().toFile())) {
            String policy = Files.readString(fixture.repo().resolve(M2Fixture.POLICY));
            M2Fixture.write(fixture.repo(), M2Fixture.POLICY, policy.replace("\n", "\r"));
            before = M2Fixture.commit(git, "CR source", 3);
            M2Fixture.write(fixture.repo(), M2Fixture.POLICY, policy.replace("amount > 100", "amount > 200")
                    .replace("\n", "\r"));
            git.add().addFilepattern(M2Fixture.POLICY).call();
            var editor = git.getRepository().lockDirCache().editor();
            editor.add(new DirCacheEditor.PathEdit(M2Fixture.CALLER) {
                @Override public void apply(org.eclipse.jgit.dircache.DirCacheEntry entry) {
                    entry.setFileMode(FileMode.EXECUTABLE_FILE);
                }
            });
            editor.commit();
            after = git.commit().setMessage("Edit CR source and change mode").call().name();
        }
        var review = review(new M2Fixture(fixture.repo(), before, fixture.normal(), after), after);
        var first = invoke(review, "getChangeSummary", Map.of());
        assertThat(first.path("totalHunks").asInt()).isEqualTo(2);
        var second = invoke(review, "getChangeSummary", Map.of("cursor", 1));
        var policyChange = first.at("/change/path").asText().equals(M2Fixture.POLICY) ? first : second;
        var modeChange = policyChange == first ? second : first;
        assertThat(policyChange.at("/change/targetRange/startLine").asInt()).isEqualTo(4);
        assertThat(policyChange.at("/change/target/snippet").asText()).contains("amount > 200");
        assertThat(modeChange.at("/change/baseRange").isNull()).isTrue();
        assertThat(modeChange.at("/change/type").asText()).isEqualTo("MODIFY");
    }

    @Test
    void failedRegistrationDoesNotConsumeTheTaskId() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        String id = UUID.randomUUID().toString();
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        assertThatThrownBy(() -> M2Review.open(id, fixture.repo(), "bad-sha", fixture.defect(), evidence))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(M2Review.open(id, fixture.repo(), fixture.base(), fixture.defect(), evidence).id()).isEqualTo(id);
    }

    @Test
    void rejectsCommonDirectoryRedirectToAnotherRepository() throws Exception {
        M2Fixture outside = M2Fixture.create(temp.resolve("outside"));
        Path registered = temp.resolve("registered");
        try (Git git = Git.init().setDirectory(registered.toFile()).call()) {
            Files.writeString(git.getRepository().getDirectory().toPath().resolve("commondir"),
                    "../../outside/.git\n");
        }
        var evidence = new EvidenceStore(temp.resolve("data"), json);
        assertThatThrownBy(() -> M2Review.open(UUID.randomUUID().toString(), registered,
                outside.base(), outside.defect(), evidence))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("常规本地 Git 仓库");
    }

    @Test
    void avoidsGuessingTheMethodWhenTwoDeclarationsShareTheRequestedLine() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        String compact = "src/main/java/example/Compact.java";
        M2Fixture.write(fixture.repo(), compact,
                "package example; class Compact { int a(){return 1;} int b(){return 2;} }\n");
        String target;
        try (Git git = Git.open(fixture.repo().toFile())) {
            target = M2Fixture.commit(git, "same line methods", 3);
        }
        JsonNode result = inspect(review(fixture, target), "TARGET", compact, 1);
        assertThat(result.path("snippet").asText()).contains("int b()");
        assertThat(result.path("symbolId").isNull()).isTrue();
    }

    @Test
    void fallsBackToTargetTextSearchWhenTheBaseMethodWasDeleted() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        M2Fixture.write(fixture.repo(), M2Fixture.POLICY, "package example; class DiscountPolicy {}\n");
        String target;
        try (Git git = Git.open(fixture.repo().toFile())) {
            target = M2Fixture.commit(git, "delete method", 3);
        }
        var review = review(fixture, target);
        var before = inspect(review, "BASE", M2Fixture.POLICY, 4);
        assertThat(before.path("method").asText()).isEqualTo("eligible");
        assertThat(before.path("symbolId").isNull()).isTrue();
        var result = invoke(review, "searchEvidence", Map.of("scope", "SOURCE", "query", "eligible"));
        assertThat(result.at("/matches/0/path").asText()).isEqualTo(M2Fixture.CALLER);
        assertThat(result.at("/matches/0/line").asInt()).isEqualTo(4);
    }

    @Test
    void aggregatesHunksPerFileAndPreAllocatesBranchIds() throws Exception {
        M2Fixture fixture = M2Fixture.create(temp.resolve("repo"));
        M2Review review = review(fixture, fixture.defect());
        var points = review.changePoints();
        assertThat(points).hasSize(3);
        assertThat(points.get(0).branchId()).isEqualTo("branch-1");
        assertThat(points.get(0).type()).isEqualTo("MODIFY");
        assertThat(points.get(0).path()).isEqualTo(M2Fixture.POLICY);
        assertThat(points.stream().map(M2Review.ChangePoint::branchId))
                .containsExactly("branch-1", "branch-2", "branch-3");
        // 每个文件级调查点都预登记了 Base/Target 证据，供分支零额外取证时合法引用。
        assertThat(points.get(0).base()).isNotNull();
        assertThat(points.get(0).target()).isNotNull();
        assertThat(points.get(0).base().evidenceId()).isNotBlank();
        assertThat(points.get(0).target().evidenceId()).isNotBlank();
        JsonNode node = json.valueToTree(points.get(0));
        assertThat(node.path("branchId").asText()).isEqualTo("branch-1");
        assertThat(node.path("files").isArray()).isTrue();
        assertThat(node.path("targetRanges").isArray()).isTrue();
        assertThat(node.path("base").path("evidenceId").asText()).isNotBlank();
    }

    private M2Review review(M2Fixture fixture, String target) throws Exception {
        return M2Review.open(UUID.randomUUID().toString(), fixture.repo(), fixture.base(), target,
                new EvidenceStore(temp.resolve("data"), json));
    }

    private JsonNode inspect(M2Review review, String side, String path, int line) throws Exception {
        return invoke(review, "inspectCode", Map.of("side", side, "path", path, "startLine", line));
    }

    private JsonNode invoke(M2Review review, String tool, Map<String, Object> args) throws Exception {
        return json.valueToTree(review.execute(tool, args));
    }
}
