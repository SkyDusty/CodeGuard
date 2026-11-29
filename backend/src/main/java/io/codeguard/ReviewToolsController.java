package io.codeguard;

import java.io.IOException;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReviewToolsController {
    private static final Logger LOG = LoggerFactory.getLogger(ReviewToolsController.class);
    private final String localToken;
    private final M2ReviewTools m2;
    private final M4ReviewTools m4;
    private final ReviewWorkflow workflow;

    public ReviewToolsController(@Value("${codeguard.local-token}") String localToken, M2ReviewTools m2,
                                 M4ReviewTools m4, ReviewWorkflow workflow) {
        if (localToken.isBlank()) {
            throw new IllegalArgumentException("CODEGUARD_LOCAL_TOKEN is required");
        }
        this.localToken = localToken;
        this.m2 = m2;
        this.m4 = m4;
        this.workflow = workflow;
    }

    @PostMapping("/internal/reviews/{id}/tools/{name}")
    public ResponseEntity<?> execute(
            @PathVariable("id") String reviewId,
            @PathVariable("name") String tool,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody ToolRequest request) {
        if (!("Bearer " + localToken).equals(authorization)) {
            return error(401, "INVALID_TOKEN");
        }
        if (workflow.hasJob(reviewId) || (m4.active != null && m4.active.id().equals(reviewId))) {
            return executeAgent(reviewId, tool, request);
        }
        if (!"m1-demo".equals(reviewId)) {
            return executeM2(reviewId, tool, request);
        }
        if (!"getChangeSummary".equals(tool)) {
            return error(404, "UNKNOWN_TOOL");
        }
        if (request.callId() == null || !request.callId().matches("[A-Za-z0-9_-]{1,128}")
                || request.args() == null || !request.args().isEmpty()) {
            return error(400, "INVALID_ARGUMENTS");
        }

        // 只在通过校验的 HTTP 请求中生成。初始 Prompt 无法提前知道这个值。
        var result = new ChangeSummary("cg-" + UUID.randomUUID(), 3);
        LOG.info("tool_received reviewId={} tool={} callId={} httpStatus=200 probeCode={}",
                reviewId, tool, request.callId(), result.probeCode());
        return ResponseEntity.ok(result);
    }

    private ResponseEntity<?> executeM2(String reviewId, String tool, ToolRequest request) {
        if (m2.active == null || !m2.active.id().equals(reviewId)) {
            return error(404, "UNKNOWN_REVIEW");
        }
        if (request.callId() == null || !request.callId().matches("[A-Za-z0-9_-]{1,128}") || request.args() == null) {
            return error(400, "INVALID_ARGUMENTS");
        }
        try {
            byte[] result = m2.json.writeValueAsBytes(m2.active.execute(tool, request.args()));
            if (result.length > 4_096) {
                return error(400, "RESULT_LIMIT");
            }
            LOG.info("m2_tool_received reviewId={} tool={} callId={} httpStatus=200 bytes={}",
                    reviewId, tool, request.callId(), result.length);
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(result);
        } catch (NoSuchElementException e) {
            return error(404, "UNKNOWN_TOOL");
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "INVALID_ARGUMENTS", "message", e.getMessage()));
        } catch (IOException e) {
            return error(500, "EVIDENCE_IO");
        }
    }

    private ResponseEntity<?> executeAgent(String reviewId, String tool, ToolRequest request) {
        if (request.callId() == null || !request.callId().matches("[A-Za-z0-9_-]{1,128}") || request.args() == null) {
            return error(400, "INVALID_ARGUMENTS");
        }
        try {
            Object result = workflow.hasJob(reviewId) ? workflow.execute(reviewId, request.callId(), tool, request.args())
                    : m4.active.execute(request.callId(), tool, request.args());
            return ResponseEntity.ok(result);
        } catch (NoSuchElementException unknown) {
            return error(404, "UNKNOWN_TOOL");
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("error", "INVALID_ARGUMENTS", "message", invalid.getMessage()));
        } catch (IllegalStateException closed) {
            return ResponseEntity.status(409).body(Map.of("error", "REVIEW_CLOSED", "message", closed.getMessage()));
        } catch (IOException failed) {
            return error(500, "TOOL_IO");
        }
    }

    @GetMapping("/reviews/{id}/verifications/{verificationId}")
    public ResponseEntity<?> verification(@PathVariable("id") String reviewId, @PathVariable String verificationId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!("Bearer " + localToken).equals(authorization)) { return error(401, "INVALID_TOKEN"); }
        try {
            var result = m4.readVerification(reviewId, verificationId);
            return result == null ? error(404, "UNKNOWN_VERIFICATION") : ResponseEntity.ok(result);
        } catch (IllegalArgumentException invalid) {
            return error(400, "INVALID_ARGUMENTS");
        } catch (IOException failed) {
            return error(500, "VERIFICATION_IO");
        }
    }

    @GetMapping("/reviews/{id}/evidence/{evidenceId}")
    public ResponseEntity<?> evidence(
            @PathVariable("id") String reviewId,
            @PathVariable String evidenceId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!("Bearer " + localToken).equals(authorization)) {
            return error(401, "INVALID_TOKEN");
        }
        try {
            var result = m2.evidence.read(reviewId, evidenceId);
            return result == null ? error(404, "UNKNOWN_EVIDENCE") : ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return error(400, "INVALID_ARGUMENTS");
        } catch (IOException e) {
            return error(500, "EVIDENCE_IO");
        }
    }

    private static ResponseEntity<Map<String, String>> error(int status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code));
    }

    public record ToolRequest(String callId, Map<String, Object> args) {}

    public record ChangeSummary(String probeCode, int changedFiles) {}
}
