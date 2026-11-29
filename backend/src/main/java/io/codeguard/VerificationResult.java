package io.codeguard;

import java.util.List;

public record VerificationResult(
        String verificationId, String reviewId, String targetCommit, String imageId, String containerName,
        List<String> selectedTestIds, Status status, int exitCode, long elapsedMillis,
        List<TestClass> classes, String reason, String log, boolean cleanupSucceeded) {

    public enum Status { PASSED, TEST_FAILED, TIMEOUT, INCONCLUSIVE }

    public record TestClass(String testId, int tests, int failures, int errors, int skipped,
                            List<String> failureSummaries) {}
}
