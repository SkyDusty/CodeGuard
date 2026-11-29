package io.codeguard;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class M4ToolsHttpTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    final String token = UUID.randomUUID().toString();
    M2ReviewTools m2;
    M4ReviewTools m4;
    MockMvc http;
    M2Fixture fixture;

    @BeforeEach
    void prepare() throws Exception {
        fixture = M2Fixture.create(temp.resolve("repo"));
        var env = new MockEnvironment().withProperty("CODEGUARD_REPO_PATH", fixture.repo().toString())
                .withProperty("CODEGUARD_BASE_SHA", fixture.base()).withProperty("CODEGUARD_TARGET_SHA", fixture.defect())
                .withProperty("CODEGUARD_EVIDENCE_DIR", temp.resolve("data").toString())
                .withProperty("CODEGUARD_M4_ENABLED", "true");
        m2 = new M2ReviewTools(env, json);
        m4 = new M4ReviewTools(env, m2, json);
        http = MockMvcBuilders.standaloneSetup(new ReviewToolsController(token, m2, m4,
                org.mockito.Mockito.mock(ReviewWorkflow.class))).build();
        m4.active.initialSummary();
    }

    @Test
    void preservesAuthTaskBindingAndToolWhitelist() throws Exception {
        String route = route("inspectCode");
        String body = json.writeValueAsString(Map.of("callId", "unit", "args", inspectArgs()));
        http.perform(post(route).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        http.perform(post(route).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.evidenceId").exists());
        http.perform(post(route("arbitraryShell")).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isNotFound());
        http.perform(post("/internal/reviews/" + UUID.randomUUID() + "/tools/inspectCode")
                .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound());
        org.assertj.core.api.Assertions.assertThat(Files.readString(m4.active.directory().resolve("tool-trace.jsonl")))
                .contains("tool_error", "arbitraryShell");
    }

    @Test
    void returnsReportValidationDetailsAndClosesAfterValidSubmission() throws Exception {
        m4.active.execute("inspect", "inspectCode", inspectArgs());
        var invalid = Map.of("summary", "unit", "findings", List.of(Map.of("title", "unit", "severity", "HIGH",
                "description", "unit", "changeEvidenceIds", List.of(UUID.randomUUID().toString()),
                "codeEvidenceIds", List.of(UUID.randomUUID().toString()))), "coverageNote", "unit");
        http.perform(post(route("submitReview")).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("callId", "invalid", "args", invalid))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").exists());
        var valid = Map.of("summary", "unit", "findings", List.of(), "coverageNote", "unit");
        http.perform(post(route("submitReview")).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("callId", "submit", "args", valid))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true));
        http.perform(post(route("inspectCode")).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("callId", "late", "args", inspectArgs()))))
                .andExpect(status().isConflict());
    }

    @Test
    void readsPersistedVerificationByTaskIdAndRejectsForeignOrUnsafeIds() throws Exception {
        String id = UUID.randomUUID().toString();
        var directory = m4.active.directory().resolve("verifications");
        Files.createDirectories(directory);
        var record = new VerificationResult(id, m4.active.id(), fixture.defect(), "unit", "unit", List.of("example.Test"),
                VerificationResult.Status.INCONCLUSIVE, -1, 0, List.of(), "unit-only persistence check", "", true);
        json.writeValue(directory.resolve(id + ".json").toFile(), record);
        String path = "/reviews/" + m4.active.id() + "/verifications/" + id;
        http.perform(get(path)).andExpect(status().isUnauthorized());
        http.perform(get(path).header("Authorization", "Bearer " + token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.targetCommit").value(fixture.defect()));
        http.perform(get("/reviews/" + UUID.randomUUID() + "/verifications/" + id)
                .header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
        http.perform(get("/reviews/" + m4.active.id() + "/verifications/not-a-uuid")
                .header("Authorization", "Bearer " + token)).andExpect(status().isBadRequest());
        // 没有活动 M4 会话时仍可使用相同目录回查，模拟后续重启。
        var reader = new M4ReviewTools(new MockEnvironment(), m2, json);
        org.assertj.core.api.Assertions.assertThat(reader.readVerification(m4.active.id(), id)).isEqualTo(record);
    }

    private String route(String name) { return "/internal/reviews/" + m4.active.id() + "/tools/" + name; }
    private static Map<String, Object> inspectArgs() {
        return Map.of("side", "TARGET", "path", M2Fixture.POLICY, "startLine", 4);
    }
}
