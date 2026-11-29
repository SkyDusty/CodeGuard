package io.codeguard;

import static io.codeguard.VerificationResult.Status.*;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.w3c.dom.Element;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

/** 直接解析有界 TAR 流中的 XML，容器产生的路径和链接不解压到宿主文件系统。 */
final class SurefireReports {
    static final int MAX_ARCHIVE = 2 * 1024 * 1024;
    record Analysis(VerificationResult.Status status, List<VerificationResult.TestClass> classes, String reason) {}

    static Analysis parse(byte[] archive, List<String> selected, int exitCode) {
        List<VerificationResult.TestClass> classes = new ArrayList<>();
        try {
            if (archive.length > MAX_ARCHIVE) {
                throw new IllegalArgumentException("测试报告超出大小限制");
            }
            try (var tar = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
                int entries = 0;
                var entry = tar.getNextEntry();
                while (entry != null) {
                    String name = entry.getName();
                    if (++entries > 24 || name.startsWith("/") || name.contains("\\")
                            || List.of(name.split("/")).contains("..")
                            || entry.isSymbolicLink() || entry.isLink()) {
                        throw new IllegalArgumentException("测试报告含非法路径或链接");
                    }
                    if (!entry.isDirectory()) {
                        String filename = name.substring(name.lastIndexOf('/') + 1);
                        if (entry.isFile() && filename.startsWith("TEST-") && filename.endsWith(".xml")) {
                            if (entry.getSize() < 0 || entry.getSize() > 1024 * 1024) {
                                throw new IllegalArgumentException("单个 XML 测试报告过大");
                            }
                            classes.add(readXml(tar.readNBytes((int) entry.getSize())));
                        }
                    }
                    entry = tar.getNextEntry();
                }
            }
            Set<String> reported = new HashSet<>();
            for (var testClass : classes) {
                if (!reported.add(testClass.testId()) || !selected.contains(testClass.testId())) {
                    throw new IllegalArgumentException("报告包含重复或未选中的测试类");
                }
            }
            if (!reported.equals(Set.copyOf(selected))) {
                return new Analysis(INCONCLUSIVE, List.copyOf(classes), "未获得所有选中测试类的 XML 报告");
            }
            if (classes.stream().anyMatch(testClass -> testClass.tests() == 0 || testClass.skipped() > 0)) {
                return new Analysis(INCONCLUSIVE, List.copyOf(classes), "选中测试未全部实际执行");
            }
            boolean failed = classes.stream().anyMatch(testClass -> testClass.failures() + testClass.errors() > 0);
            if (failed && exitCode != 0) {
                return new Analysis(TEST_FAILED, List.copyOf(classes), "选中测试的 XML 记录了失败");
            }
            if (!failed && exitCode == 0) {
                return new Analysis(PASSED, List.copyOf(classes), "选中测试实际执行且全部通过");
            }
            return new Analysis(INCONCLUSIVE, List.copyOf(classes), "退出码与测试报告不一致，可能有构建错误");
        } catch (Exception invalid) {
            return new Analysis(INCONCLUSIVE, List.of(), "测试报告缺失、超限或格式不可信");
        }
    }

    private static VerificationResult.TestClass readXml(byte[] xml) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        var parser = factory.newDocumentBuilder();
        parser.setErrorHandler(new DefaultHandler() {
            @Override public void fatalError(SAXParseException error) throws SAXParseException { throw error; }
        });
        var suite = parser.parse(new ByteArrayInputStream(xml)).getDocumentElement();
        if (!suite.getTagName().equals("testsuite")) {
            throw new IllegalArgumentException("需要标准 Surefire testsuite");
        }
        String name = suite.getAttribute("name");
        int tests = count(suite, "tests");
        int failures = count(suite, "failures");
        int errors = count(suite, "errors");
        int skipped = count(suite, "skipped");
        var cases = suite.getElementsByTagName("testcase");
        int seenFailures = 0;
        int seenErrors = 0;
        int seenSkipped = 0;
        List<String> summaries = new ArrayList<>();
        for (int i = 0; i < cases.getLength(); i++) {
            var test = (Element) cases.item(i);
            if (test.getParentNode() != suite || !test.getAttribute("classname").equals(name)) {
                throw new IllegalArgumentException("测试类与 testcase 不一致");
            }
            seenFailures += test.getElementsByTagName("failure").getLength();
            seenErrors += test.getElementsByTagName("error").getLength();
            seenSkipped += test.getElementsByTagName("skipped").getLength();
            for (String tag : List.of("failure", "error")) {
                var problems = test.getElementsByTagName(tag);
                if (problems.getLength() > 0 && summaries.size() < 5) {
                    var problem = (Element) problems.item(0);
                    String summary = test.getAttribute("name") + ": " + problem.getAttribute("message");
                    summaries.add(summary.substring(0, Math.min(summary.length(), 512)));
                }
            }
        }
        if (tests != cases.getLength() || failures != seenFailures || errors != seenErrors || skipped != seenSkipped
                || (long) failures + errors + skipped > tests) {
            throw new IllegalArgumentException("测试计数与 XML testcase 不一致");
        }
        return new VerificationResult.TestClass(name, tests, failures, errors, skipped, List.copyOf(summaries));
    }

    private static int count(Element suite, String attribute) {
        int count = Integer.parseInt(suite.getAttribute(attribute));
        if (count < 0) {
            throw new IllegalArgumentException("测试计数不能为负");
        }
        return count;
    }
}
