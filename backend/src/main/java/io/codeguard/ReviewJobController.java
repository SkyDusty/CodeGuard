package io.codeguard;

import java.io.IOException;
import java.net.URI;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** 面向本机 CLI 的三个任务接口；工具仍走原来的内部回调。 */
@RestController
final class ReviewJobController {
    private final String token;
    private final ReviewWorkflow workflow;

    ReviewJobController(@Value("${codeguard.local-token}") String token, ReviewWorkflow workflow) {
        this.token = token;
        this.workflow = workflow;
    }

    @PostMapping("/reviews")
    ResponseEntity<?> submit(@RequestHeader(value = "Authorization", required = false) String authorization,
                             @RequestBody ReviewJob.Input input) throws IOException {
        authorize(authorization);
        var accepted = workflow.submit(input);
        return ResponseEntity.status(accepted.httpStatus()).location(URI.create("/reviews/" + accepted.job().reviewId()))
                .body(accepted.job());
    }

    @GetMapping("/reviews/{id}")
    ReviewJob.Snapshot status(@PathVariable String id,
                             @RequestHeader(value = "Authorization", required = false) String authorization) {
        authorize(authorization);
        return workflow.status(id);
    }

    @GetMapping("/reviews/{id}/report")
    Object report(@PathVariable String id,
                  @RequestHeader(value = "Authorization", required = false) String authorization) throws IOException {
        authorize(authorization);
        return workflow.report(id);
    }

    private void authorize(String authorization) {
        if (!("Bearer " + token).equals(authorization)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN");
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", error.getReason()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", "INVALID_ARGUMENTS", "message", error.getMessage()));
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<?> io() { return ResponseEntity.internalServerError().body(Map.of("error", "JOB_IO")); }
}
