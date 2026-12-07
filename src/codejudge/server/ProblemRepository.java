package codejudge.server;

import codejudge.common.ProblemInfo;
import codejudge.common.Protocol;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * Loads problem metadata, statements, and hidden test cases from {@code problems/<id>/}.
 */
public final class ProblemRepository {
    private final Map<String, LoadedProblem> problems;

    private ProblemRepository(Map<String, LoadedProblem> problems) {
        this.problems = Collections.unmodifiableMap(problems);
    }

    public static ProblemRepository load(Path rootDir) throws IOException {
        if (!Files.isDirectory(rootDir)) {
            throw new IOException("Problems directory does not exist: " + rootDir.toAbsolutePath());
        }

        List<Path> problemDirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(rootDir)) {
            stream.filter(Files::isDirectory).forEach(problemDirs::add);
        }

        problemDirs.sort(Comparator.comparing(p -> p.getFileName().toString(), NATURAL_ORDER));

        Map<String, LoadedProblem> loaded = new LinkedHashMap<>();
        for (Path dir : problemDirs) {
            String dirId = dir.getFileName().toString();
            LoadedProblem problem = loadSingleProblem(dirId, dir);
            loaded.put(problem.getInfo().getId(), problem);
        }
        return new ProblemRepository(loaded);
    }

    private static LoadedProblem loadSingleProblem(String defaultId, Path dir) throws IOException {
        Properties props = new Properties();
        Path propsFile = dir.resolve("problem.properties");
        if (Files.isRegularFile(propsFile)) {
            try (InputStream in = Files.newInputStream(propsFile)) {
                props.load(in);
            }
        }

        String id = props.getProperty("id", defaultId).trim();
        if (id.isEmpty()) {
            id = defaultId;
        }
        String title = props.getProperty("title", "Problem " + id).trim();
        long timeLimitMs = Protocol.DEFAULT_TIME_LIMIT_MS;
        String timeLimitProp = props.getProperty("timeLimitMs");
        if (timeLimitProp != null && !timeLimitProp.trim().isEmpty()) {
            try {
                long parsed = Long.parseLong(timeLimitProp.trim());
                if (parsed > 0) {
                    timeLimitMs = parsed;
                }
            } catch (NumberFormatException ignored) {
                // Keep default 2000ms limit.
            }
        }

        long memoryLimitMb = Protocol.DEFAULT_MEMORY_LIMIT_MB;
        String memLimitProp = props.getProperty("memoryLimitMb");
        if (memLimitProp != null && !memLimitProp.trim().isEmpty()) {
            try {
                long parsed = Long.parseLong(memLimitProp.trim());
                if (parsed > 0) {
                    memoryLimitMb = parsed;
                }
            } catch (NumberFormatException ignored) {
                // Keep default 256MB limit.
            }
        }

        String statement = "";
        Path statementFile = dir.resolve("statement.txt");
        if (Files.isRegularFile(statementFile)) {
            statement = Files.readString(statementFile, StandardCharsets.UTF_8);
        }

        List<TestCase> testCases = loadTestCases(dir);
        if (testCases.isEmpty()) {
            Path nestedTests = dir.resolve("tests");
            if (Files.isDirectory(nestedTests)) {
                testCases = loadTestCases(nestedTests);
            }
        }

        ProblemInfo info = new ProblemInfo(id, title, timeLimitMs, memoryLimitMb, testCases.size(), statement);
        return new LoadedProblem(info, dir, testCases);
    }

    private static List<TestCase> loadTestCases(Path testsDir) throws IOException {
        List<Path> inputFiles = new ArrayList<>();
        try (Stream<Path> stream = Files.list(testsDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".in"))
                    .forEach(inputFiles::add);
        }

        inputFiles.sort(Comparator.comparing(p -> p.getFileName().toString(), NATURAL_ORDER));

        List<TestCase> testCases = new ArrayList<>();
        for (Path inFile : inputFiles) {
            String inName = inFile.getFileName().toString();
            String baseName = inName.substring(0, inName.length() - 3);
            Path outFile = testsDir.resolve(baseName + ".out");
            if (Files.isRegularFile(outFile)) {
                String expectedOutput = Files.readString(outFile, StandardCharsets.UTF_8);
                testCases.add(new TestCase(baseName, inFile, expectedOutput));
            }
        }
        return Collections.unmodifiableList(testCases);
    }

    public List<ProblemInfo> listProblems() {
        List<ProblemInfo> list = new ArrayList<>(problems.size());
        for (LoadedProblem p : problems.values()) {
            list.add(p.getInfo());
        }
        return list;
    }

    public Optional<LoadedProblem> findProblem(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(problems.get(id.trim()));
    }

    private static final Comparator<String> NATURAL_ORDER = (a, b) -> {
        int ia = 0;
        int ib = 0;
        while (ia < a.length() && ib < b.length()) {
            char ca = a.charAt(ia);
            char cb = b.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int sa = ia;
                while (ia < a.length() && Character.isDigit(a.charAt(ia))) {
                    ia++;
                }
                int sb = ib;
                while (ib < b.length() && Character.isDigit(b.charAt(ib))) {
                    ib++;
                }
                String na = stripLeadingZeros(a.substring(sa, ia));
                String nb = stripLeadingZeros(b.substring(sb, ib));
                if (na.length() != nb.length()) {
                    return Integer.compare(na.length(), nb.length());
                }
                int cmp = na.compareTo(nb);
                if (cmp != 0) {
                    return cmp;
                }
            } else {
                if (ca != cb) {
                    return Character.compare(ca, cb);
                }
                ia++;
                ib++;
            }
        }
        return Integer.compare(a.length(), b.length());
    };

    private static String stripLeadingZeros(String digits) {
        int idx = 0;
        while (idx < digits.length() - 1 && digits.charAt(idx) == '0') {
            idx++;
        }
        return digits.substring(idx);
    }

    public static final class LoadedProblem {
        private final ProblemInfo info;
        private final Path directory;
        private final List<TestCase> testCases;

        private LoadedProblem(ProblemInfo info, Path directory, List<TestCase> testCases) {
            this.info = info;
            this.directory = directory;
            this.testCases = testCases;
        }

        public ProblemInfo getInfo() {
            return info;
        }

        public Path getDirectory() {
            return directory;
        }

        public List<TestCase> getTestCases() {
            return testCases;
        }
    }

    public static final class TestCase {
        private final String name;
        private final Path inputFile;
        private final String expectedOutput;

        private TestCase(String name, Path inputFile, String expectedOutput) {
            this.name = name;
            this.inputFile = inputFile;
            this.expectedOutput = expectedOutput;
        }

        public String getName() {
            return name;
        }

        public Path getInputFile() {
            return inputFile;
        }

        public String getExpectedOutput() {
            return expectedOutput;
        }
    }
}
