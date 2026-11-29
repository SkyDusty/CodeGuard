package io.codeguard;

import static com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_17;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.function.Supplier;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

/** AST 保留提交内的位置。仅对 Target 的标准源码目录尝试跨文件符号解析。 */
final class JavaCodeIndex {
    record Location(String className, String method, String symbolId, int first, int last) {}
    record Reference(String path, int line, String precision) {}
    record References(List<Reference> matches, int scannedFiles, int unresolvedCount,
                      int unparsedFiles, boolean truncated) {}
    record SearchHit(String path, int line, String testId) {}
    record Search(List<SearchHit> matches, boolean truncated) {}

    private final Map<String, CompilationUnit> base;
    private final Map<String, CompilationUnit> target;
    private final Map<String, GitReview.Source> targetSources;
    private final Map<String, MethodDeclaration> methods = new LinkedHashMap<>();

    JavaCodeIndex(GitReview review, Path snapshot) {
        targetSources = review.targetSources();
        base = parse(review.baseSources(), new JavaParser(new ParserConfiguration().setLanguageLevel(JAVA_17)));
        var types = new CombinedTypeSolver(new ReflectionTypeSolver(true));
        for (String root : List.of(GitReview.MAIN, GitReview.TEST)) {
            Path sourceRoot = snapshot.resolve(root);
            if (Files.isDirectory(sourceRoot)) {
                types.add(new JavaParserTypeSolver(sourceRoot, new ParserConfiguration().setLanguageLevel(JAVA_17)));
            }
        }
        var parser = new JavaParser(new ParserConfiguration().setLanguageLevel(JAVA_17)
                .setSymbolResolver(new JavaSymbolSolver(types)));
        target = parse(targetSources, parser);
        target.forEach((path, unit) -> {
            if (standardSource(path)) {
                for (var method : unit.findAll(MethodDeclaration.class)) {
                    methods.put(symbol(path, method), method);
                }
            }
        });
    }

    Location locate(GitReview.Side side, String path, int line) {
        CompilationUnit unit = (side == GitReview.Side.BASE ? base : target).get(path);
        if (unit == null) {
            return new Location(null, null, null, line, line);
        }
        List<MethodDeclaration> methodsOnLine = unit.findAll(MethodDeclaration.class).stream()
                .filter(candidate -> candidate.getRange()
                        .map(range -> range.begin.line <= line && line <= range.end.line).orElse(false))
                .toList();
        // 行号无法区分同一行的多个声明，保留源码片段但不返回误导性的 symbolId。
        MethodDeclaration method = methodsOnLine.size() == 1 ? methodsOnLine.get(0) : null;
        String className = null;
        int classSpan = Integer.MAX_VALUE;
        for (TypeDeclaration<?> type : unit.findAll(TypeDeclaration.class)) {
            var range = type.getRange().orElseThrow();
            int span = range.end.line - range.begin.line;
            if (range.begin.line <= line && line <= range.end.line && span <= classSpan) {
                classSpan = span;
                className = type.getFullyQualifiedName().orElse(type.getNameAsString());
            }
        }
        if (method == null) {
            return new Location(shortName(className), null, null, line, line);
        }
        var range = method.getRange().orElseThrow();
        String id = side == GitReview.Side.TARGET && standardSource(path) ? symbol(path, method) : null;
        return new Location(shortName(className), shortName(method.getNameAsString()), id,
                range.begin.line, range.end.line);
    }

    References references(String symbolId, int limit) {
        var method = methods.get(symbolId);
        if (method == null) {
            throw new IllegalArgumentException("未知的 Target 方法 symbolId");
        }
        String expected = signature(() -> method.resolve().getQualifiedSignature());
        int unresolved = 0;
        int scanned = 0;
        int unparsed = 0;
        List<Reference> hits = new ArrayList<>();
        for (String path : targetSources.keySet()) {
            if (!standardSource(path)) {
                continue;
            }
            var unit = target.get(path);
            if (unit == null) {
                unparsed++;
                continue;
            }
            scanned++;
            for (var call : unit.findAll(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals(method.getNameAsString())) {
                    continue;
                }
                String actual = signature(() -> call.resolve().getQualifiedSignature());
                if (expected != null && expected.equals(actual)) {
                    hits.add(new Reference(path, call.getBegin().orElseThrow().line, "RESOLVED"));
                } else if ((actual == null || expected == null)
                        && call.getArguments().size() == method.getParameters().size()) {
                    // 缺失依赖等导致解析失败时，只提供同名同参量候选。
                    unresolved++;
                    hits.add(new Reference(path, call.getBegin().orElseThrow().line, "CANDIDATE"));
                }
            }
        }
        hits.sort(Comparator.comparing(hit -> !hit.precision().equals("RESOLVED")));
        return new References(hits.stream().limit(limit).toList(), scanned, unresolved, unparsed, hits.size() > limit);
    }

    Search search(String scope, String query, int limit) {
        List<SearchHit> hits = new ArrayList<>();
        boolean tests = scope.equals("TESTS");
        for (var source : targetSources.values()) {
            if (source.path().startsWith(tests ? GitReview.TEST : GitReview.MAIN)) {
                if (tests) {
                    var unit = target.get(source.path());
                    if (unit != null) {
                        collectTests(query, source, unit, hits);
                    }
                } else {
                    for (int i = 0; i < source.lines().size() && hits.size() <= limit; i++) {
                        if (source.lines().get(i).contains(query)) {
                            hits.add(new SearchHit(source.path(), i + 1, null));
                        }
                    }
                    if (source.path().contains(query) && hits.stream().noneMatch(hit -> hit.path().equals(source.path()))
                            && !source.lines().isEmpty()) {
                        hits.add(new SearchHit(source.path(), 1, null));
                    }
                }
            }
            if (hits.size() > limit) {
                break;
            }
        }
        return new Search(hits.stream().limit(limit).toList(), hits.size() > limit);
    }

    Set<String> testClasses() {
        List<SearchHit> tests = new ArrayList<>();
        target.forEach((path, unit) -> {
            if (path.startsWith(GitReview.TEST)) {
                collectTests("", targetSources.get(path), unit, tests);
            }
        });
        return tests.stream().map(SearchHit::testId).collect(Collectors.toUnmodifiableSet());
    }

    private static void collectTests(String query, GitReview.Source source, CompilationUnit unit, List<SearchHit> hits) {
        boolean importsTest = unit.getImports().stream().anyMatch(i -> !i.isStatic()
                && (i.getNameAsString().equals("org.junit.jupiter.api.Test")
                || (i.isAsterisk() && i.getNameAsString().equals("org.junit.jupiter.api"))));
        for (var type : unit.getTypes()) {
            boolean junit = type.getMethods().stream().flatMap(method -> method.getAnnotations().stream())
                    .map(annotation -> annotation.getNameAsString())
                    .anyMatch(name -> name.equals("org.junit.jupiter.api.Test") || (importsTest && name.equals("Test")));
            if (!junit) {
                continue;
            }
            var range = type.getRange().orElseThrow();
            String testId = type.getFullyQualifiedName().orElse(type.getNameAsString());
            if (testId.getBytes(UTF_8).length > 180) {
                continue;
            }
            for (int line = range.begin.line; line <= range.end.line; line++) {
                if (source.path().contains(query) || source.lines().get(line - 1).contains(query)) {
                    hits.add(new SearchHit(source.path(), line, testId));
                    break;
                }
            }
        }
    }

    private static Map<String, CompilationUnit> parse(Map<String, GitReview.Source> sources, JavaParser parser) {
        var units = new LinkedHashMap<String, CompilationUnit>();
        sources.forEach((path, source) -> {
            var result = parser.parse(source.text());
            if (result.isSuccessful()) {
                result.getResult().ifPresent(unit -> units.put(path, unit));
            }
        });
        return units;
    }

    private static boolean standardSource(String path) {
        return path.startsWith(GitReview.MAIN) || path.startsWith(GitReview.TEST);
    }

    private static String symbol(String path, MethodDeclaration method) {
        var start = method.getBegin().orElseThrow();
        return UUID.nameUUIDFromBytes((path + ":" + start.line + ":" + start.column).getBytes(UTF_8)).toString();
    }

    private static String signature(Supplier<String> resolution) {
        try {
            return resolution.get();
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    private static String shortName(String value) {
        return value == null || value.length() <= 120 ? value : value.substring(0, 120);
    }
}
