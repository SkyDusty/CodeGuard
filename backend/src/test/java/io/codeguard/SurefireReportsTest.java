package io.codeguard;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;

class SurefireReportsTest {
    private static final List<String> SELECTED = List.of("example.DiscountPolicyTest");

    @Test
    void requiresActualSelectedTestsAndConsistentExitCode() throws Exception {
        assertThat(parse(report(1, 0, 0, "<testcase classname='example.DiscountPolicyTest' name='boundary'/>"), 0)
                .status()).isEqualTo(VerificationResult.Status.PASSED);
        assertThat(parse(report(0, 0, 0, ""), 0).status()).isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(parse(report(1, 0, 1,
                "<testcase classname='example.DiscountPolicyTest' name='boundary'><skipped/></testcase>"), 0)
                .status()).isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(parse(report(1, 0, 0, ""), 0).status()).isEqualTo(VerificationResult.Status.INCONCLUSIVE);
    }

    @Test
    void distinguishesAssertionFailureFromBuildFailureAndConflictingSuccess() throws Exception {
        String failed = report(1, 1, 0,
                "<testcase classname='example.DiscountPolicyTest' name='boundary'><failure message='expected true'/></testcase>");
        var observed = parse(failed, 1);
        assertThat(observed.status()).isEqualTo(VerificationResult.Status.TEST_FAILED);
        assertThat(observed.classes().get(0).failureSummaries()).containsExactly("boundary: expected true");
        assertThat(parse(failed, 0).status()).isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(SurefireReports.parse(new byte[0], SELECTED, 1).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
    }

    @Test
    void rejectsUnknownClassesMissingSelectionsAndUnsafeXml() throws Exception {
        String valid = report(1, 0, 0, "<testcase classname='example.DiscountPolicyTest' name='boundary'/>");
        byte[] archive = tar("surefire-reports/TEST-example.DiscountPolicyTest.xml", valid);
        assertThat(SurefireReports.parse(archive, List.of("example.OtherTest"), 0).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(SurefireReports.parse(archive, List.of("example.DiscountPolicyTest", "example.OtherTest"), 0).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(parse("<!DOCTYPE testsuite [<!ENTITY x SYSTEM 'file:///not-mounted-secret'>]>" + valid, 0).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
        assertThat(SurefireReports.parse(tar("../TEST-escape.xml", valid), SELECTED, 0).status())
                .isEqualTo(VerificationResult.Status.INCONCLUSIVE);
    }

    private SurefireReports.Analysis parse(String xml, int exit) throws Exception {
        return SurefireReports.parse(tar("surefire-reports/TEST-example.DiscountPolicyTest.xml", xml), SELECTED, exit);
    }

    private static String report(int tests, int failures, int skipped, String cases) {
        return "<testsuite name='example.DiscountPolicyTest' tests='" + tests + "' failures='" + failures
                + "' errors='0' skipped='" + skipped + "'>" + cases + "</testsuite>";
    }

    private static byte[] tar(String path, String text) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new TarArchiveOutputStream(bytes)) {
            var entry = new TarArchiveEntry(path);
            byte[] xml = text.getBytes(StandardCharsets.UTF_8);
            entry.setSize(xml.length);
            out.putArchiveEntry(entry);
            out.write(xml);
            out.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }
}
