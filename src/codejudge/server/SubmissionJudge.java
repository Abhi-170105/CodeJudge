package codejudge.server;

import codejudge.common.Verdict;
import codejudge.server.PlagiarismDetector.PlagiarismReport;
import codejudge.server.ProblemRepository.LoadedProblem;
import codejudge.server.ProblemRepository.TestCase;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles C or Java submissions and executes them against hidden test cases in isolated processes.
 */
public final class SubmissionJudge {
    private static final long COMPILE_TIMEOUT_MS = 15_000L;
    private static final int MAX_COMPILE_DIAGNOSTIC_BYTES = 8 * 1024;
    private static final int MAX_STDOUT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_STDERR_BYTES = 8 * 1024;
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .contains("win");

    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("\\bpackage\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;");
    private static final Pattern PUBLIC_CLASS_PATTERN =
            Pattern.compile("\\bpublic\\s+(?:final\\s+|abstract\\s+)?class\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern ANY_CLASS_PATTERN =
            Pattern.compile("\\bclass\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern MAIN_METHOD_PATTERN =
            Pattern.compile("\\bpublic\\s+static\\s+void\\s+main\\s*\\(");

    private final Path submissionsRoot;
    private final PlagiarismDetector plagiarismDetector;
    private final AtomicLong sequence = new AtomicLong(1);

    public SubmissionJudge(Path submissionsRoot) throws IOException {
        this(submissionsRoot, null);
    }

    public SubmissionJudge(Path submissionsRoot, PlagiarismDetector plagiarismDetector) throws IOException {
        this.submissionsRoot = submissionsRoot;
        this.plagiarismDetector = plagiarismDetector;
        Files.createDirectories(submissionsRoot);
    }

    public JudgeResult evaluate(
            String username,
            LoadedProblem problem,
            String language,
            String filenameHint,
            String sourceCode
    ) {
        String lang = language.trim().toLowerCase(Locale.ROOT);
        if (sourceCode.startsWith("\uFEFF")) {
            sourceCode = sourceCode.substring(1);
        }
        String submissionId = "sub-" + sequence.getAndIncrement();
        List<TestCase> testCases = problem.getTestCases();
        int totalTests = testCases.size();
        long timeLimitMs = problem.getInfo().getTimeLimitMs();
        long memoryLimitMb = problem.getInfo().getMemoryLimitMb();

        if (totalTests == 0) {
            return new JudgeResult(
                    submissionId,
                    Verdict.RE,
                    0,
                    0,
                    0,
                    "No test cases configured for problem " + problem.getInfo().getId(),
                    ""
            );
        }

        Path workDir;
        try {
            workDir = submissionsRoot.resolve(submissionId);
            Files.createDirectories(workDir);
        } catch (IOException e) {
            return new JudgeResult(
                    submissionId,
                    Verdict.RE,
                    0,
                    totalTests,
                    0,
                    "Internal judge error creating submission workspace: " + e.getMessage(),
                    ""
            );
        }

        List<String> runCommand;
        List<Path> tempArtifacts = new ArrayList<>();
        try {
            if ("c".equals(lang)) {
                Path sourceFile = workDir.resolve("solution.c");
                Files.writeString(sourceFile, sourceCode, StandardCharsets.UTF_8);

                String exeName = IS_WINDOWS ? "solution.exe" : "solution";
                Path exeFile = workDir.resolve(exeName);
                tempArtifacts.add(exeFile);

                CompileResult compile = runCompiler(
                        workDir,
                        List.of("gcc", "-O2", "-std=c11", "solution.c", "-o", exeName, "-lm")
                );
                if (!compile.success) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.CE,
                            0,
                            totalTests,
                            0,
                            compile.summary,
                            compile.diagnostics
                    );
                }
                if (IS_WINDOWS) {
                    runCommand = List.of(exeFile.toAbsolutePath().toString());
                } else {
                    long limitKb = memoryLimitMb * 1024L;
                    runCommand = List.of(
                            "/bin/sh",
                            "-c",
                            "ulimit -v " + limitKb + " 2>/dev/null; exec \"$1\"",
                            "_",
                            exeFile.toAbsolutePath().toString()
                    );
                }
            } else if ("java".equals(lang)) {
                JavaTarget target = resolveJavaTarget(sourceCode, filenameHint);
                Path sourceFile = workDir.resolve(target.fileStem + ".java");
                Files.writeString(sourceFile, sourceCode, StandardCharsets.UTF_8);

                CompileResult compile = runCompiler(
                        workDir,
                        List.of("javac", "-encoding", "UTF-8", "-d", ".", sourceFile.getFileName().toString())
                );
                if (!compile.success) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.CE,
                            0,
                            totalTests,
                            0,
                            compile.summary,
                            compile.diagnostics
                    );
                }
                runCommand = List.of("java", "-Xmx" + memoryLimitMb + "m", "-cp", ".", target.fqcn);
            } else {
                return new JudgeResult(
                        submissionId,
                        Verdict.CE,
                        0,
                        totalTests,
                        0,
                        "Unsupported language: " + language,
                        ""
                );
            }

            PlagiarismReport plagiarismReport = PlagiarismReport.clean();
            if (plagiarismDetector != null) {
                plagiarismReport = plagiarismDetector.checkAndRecord(
                        submissionId,
                        username,
                        problem.getInfo().getId(),
                        lang,
                        sourceCode
                );
            }

            long maxElapsedMs = 0L;
            boolean monitorOsMemory = "c".equals(lang);
            for (int i = 0; i < totalTests; i++) {
                TestCase tc = testCases.get(i);
                RunResult run = runTestCase(
                        workDir,
                        runCommand,
                        tc.getInputFile(),
                        timeLimitMs,
                        monitorOsMemory ? memoryLimitMb : 0L
                );
                maxElapsedMs = Math.max(maxElapsedMs, run.elapsedMs);

                if (run.memoryExceeded || ("java".equals(lang) && run.exitCode != 0 && isJavaOomError(run))) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.MLE,
                            i,
                            totalTests,
                            maxElapsedMs,
                            "Memory limit exceeded (" + memoryLimitMb + " MB) on test " + (i + 1),
                            run.stderr,
                            true,
                            plagiarismReport
                    );
                }
                if (run.timedOut) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.TLE,
                            i,
                            totalTests,
                            timeLimitMs,
                            "Time limit exceeded on test " + (i + 1) + " (" + tc.getName() + ")",
                            "",
                            true,
                            plagiarismReport
                    );
                }
                if (run.exitCode != 0) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.RE,
                            i,
                            totalTests,
                            maxElapsedMs,
                            "Runtime error (exit code " + run.exitCode + ") on test " + (i + 1),
                            run.stderr,
                            true,
                            plagiarismReport
                    );
                }
                if (run.stdoutTruncated) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.WA,
                            i,
                            totalTests,
                            maxElapsedMs,
                            "Output limit exceeded / wrong answer on test " + (i + 1),
                            "",
                            true,
                            plagiarismReport
                    );
                }

                String actual = normalizeOutput(run.stdout);
                String expected = normalizeOutput(tc.getExpectedOutput());
                if (!actual.equals(expected)) {
                    return new JudgeResult(
                            submissionId,
                            Verdict.WA,
                            i,
                            totalTests,
                            maxElapsedMs,
                            "Wrong answer on test " + (i + 1) + " (passed " + i + "/" + totalTests + ")",
                            "",
                            true,
                            plagiarismReport
                    );
                }
            }

            return new JudgeResult(
                    submissionId,
                    Verdict.AC,
                    totalTests,
                    totalTests,
                    maxElapsedMs,
                    "All " + totalTests + " test cases passed",
                    "",
                    true,
                    plagiarismReport
            );
        } catch (IOException e) {
            return new JudgeResult(
                    submissionId,
                    Verdict.RE,
                    0,
                    totalTests,
                    0,
                    "Judge execution error: " + e.getMessage(),
                    ""
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new JudgeResult(
                    submissionId,
                    Verdict.RE,
                    0,
                    totalTests,
                    0,
                    "Judging interrupted",
                    ""
            );
        } finally {
            cleanupArtifactsBestEffort(workDir, tempArtifacts);
        }
    }

    private static CompileResult runCompiler(Path workDir, List<String> command)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);

        Process proc = pb.start();
        StreamDrain outputDrain = new StreamDrain(proc.getInputStream(), MAX_COMPILE_DIAGNOSTIC_BYTES);
        Thread drainThread = new Thread(outputDrain, "compile-drain");
        drainThread.setDaemon(true);
        drainThread.start();

        boolean finished = proc.waitFor(COMPILE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (!finished) {
            destroyProcessTree(proc);
            drainThread.join(500);
            return new CompileResult(false, "Compilation timed out", outputDrain.getText());
        }

        drainThread.join(1000);
        int code = proc.exitValue();
        if (code != 0) {
            return new CompileResult(false, "Compilation failed (exit code " + code + ")", outputDrain.getText());
        }
        return new CompileResult(true, "OK", "");
    }

    private static RunResult runTestCase(
            Path workDir,
            List<String> command,
            Path inputFile,
            long timeLimitMs,
            long memoryLimitMb
    ) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.redirectInput(inputFile.toFile());

        long startNs = System.nanoTime();
        Process proc = pb.start();

        StreamDrain stdoutDrain = new StreamDrain(proc.getInputStream(), MAX_STDOUT_BYTES);
        StreamDrain stderrDrain = new StreamDrain(proc.getErrorStream(), MAX_STDERR_BYTES);
        Thread outThread = new Thread(stdoutDrain, "run-stdout");
        Thread errThread = new Thread(stderrDrain, "run-stderr");
        outThread.setDaemon(true);
        errThread.setDaemon(true);
        outThread.start();
        errThread.start();

        MemoryMonitor memMonitor = memoryLimitMb > 0L
                ? MemoryMonitor.start(proc, memoryLimitMb * 1024L)
                : null;

        boolean finished = proc.waitFor(timeLimitMs, TimeUnit.MILLISECONDS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

        if (memMonitor != null) {
            memMonitor.stop();
        }

        if (!finished) {
            destroyProcessTree(proc);
            proc.waitFor(1000, TimeUnit.MILLISECONDS);
            outThread.join(500);
            errThread.join(500);
            boolean mle = memMonitor != null && memMonitor.wasExceeded();
            return new RunResult(true, mle, -1, elapsedMs, "", stdoutDrain.wasTruncated(), stderrDrain.getText());
        }

        outThread.join(2000);
        errThread.join(2000);
        int exitCode = proc.exitValue();
        boolean mle = memMonitor != null && memMonitor.wasExceeded();
        return new RunResult(
                false,
                mle,
                exitCode,
                elapsedMs,
                stdoutDrain.getText(),
                stdoutDrain.wasTruncated(),
                stderrDrain.getText()
        );
    }

    private static boolean isJavaOomError(RunResult run) {
        String err = run.stderr != null ? run.stderr : "";
        String out = run.stdout != null ? run.stdout : "";
        return err.contains("OutOfMemoryError") || out.contains("OutOfMemoryError");
    }

    private static final class MemoryMonitor {
        private final Process target;
        private final long limitKb;
        private final AtomicBoolean exceeded = new AtomicBoolean(false);
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private volatile Process activeQueryProc;
        private final Thread thread;

        private MemoryMonitor(Process target, long limitKb) {
            this.target = target;
            this.limitKb = limitKb;
            this.thread = new Thread(this::pollLoop, "mem-monitor");
            this.thread.setDaemon(true);
        }

        static MemoryMonitor start(Process target, long limitKb) {
            MemoryMonitor m = new MemoryMonitor(target, limitKb);
            m.thread.start();
            return m;
        }

        void stop() {
            stopped.set(true);
            Process p = activeQueryProc;
            if (p != null) {
                p.destroyForcibly();
            }
            thread.interrupt();
            try {
                thread.join(20);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        boolean wasExceeded() {
            return exceeded.get();
        }

        private void pollLoop() {
            long pid = target.pid();
            while (!stopped.get() && target.isAlive()) {
                long rssKb = IS_WINDOWS ? queryWindowsMemoryKb(pid) : queryLinuxMemoryKb(pid);
                if (rssKb > limitKb) {
                    exceeded.set(true);
                    destroyProcessTree(target);
                    return;
                }
                if (!IS_WINDOWS) {
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }

        private long queryWindowsMemoryKb(long pid) {
            Process q = null;
            try {
                ProcessBuilder pb = new ProcessBuilder("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH");
                pb.redirectErrorStream(true);
                q = pb.start();
                activeQueryProc = q;
                String matchedLine = null;
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(q.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("\"")) {
                            matchedLine = trimmed;
                            break;
                        }
                    }
                }
                q.waitFor(1000, TimeUnit.MILLISECONDS);
                if (matchedLine != null) {
                    int lastCol = matchedLine.lastIndexOf("\",\"");
                    if (lastCol > 0) {
                        String memField = matchedLine.substring(lastCol + 3);
                        String digits = memField.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) {
                            return Long.parseLong(digits);
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                activeQueryProc = null;
                if (q != null && q.isAlive()) {
                    q.destroyForcibly();
                }
            }
            return -1L;
        }

        private static long queryLinuxMemoryKb(long pid) {
            Path statusFile = Path.of("/proc", Long.toString(pid), "status");
            try {
                if (!Files.isRegularFile(statusFile)) {
                    return -1L;
                }
                for (String line : Files.readAllLines(statusFile, StandardCharsets.UTF_8)) {
                    if (line.startsWith("VmRSS:") || line.startsWith("VmHWM:")) {
                        String digits = line.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) {
                            long kb = Long.parseLong(digits);
                            if (kb > 0L) {
                                return kb;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            return -1L;
        }
    }

    private static void destroyProcessTree(Process proc) {
        try {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
            // Best-effort child cleanup.
        }
        proc.destroyForcibly();
    }

    private static void cleanupArtifactsBestEffort(Path workDir, List<Path> tempArtifacts) {
        for (Path p : tempArtifacts) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // On Windows a just-killed executable handle can linger briefly; ignore.
            }
        }
        try (var stream = Files.walk(workDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".class"))
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
    }

    static String normalizeOutput(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String unified = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = unified.split("\n", -1);
        int end = lines.length;
        for (int i = 0; i < lines.length; i++) {
            lines[i] = trimTrailingHorizontalWhitespace(lines[i]);
        }
        while (end > 0 && lines[end - 1].isEmpty()) {
            end--;
        }
        if (end == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < end; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    private static String trimTrailingHorizontalWhitespace(String line) {
        int end = line.length();
        while (end > 0) {
            char c = line.charAt(end - 1);
            if (c == ' ' || c == '\t') {
                end--;
            } else {
                break;
            }
        }
        return line.substring(0, end);
    }

    static JavaTarget resolveJavaTarget(String sourceCode, String filenameHint) {
        String stripped = stripCommentsAndStrings(sourceCode);

        String pkg = null;
        Matcher pkgMatcher = PACKAGE_PATTERN.matcher(stripped);
        if (pkgMatcher.find()) {
            pkg = pkgMatcher.group(1);
        }

        Matcher pubMatcher = PUBLIC_CLASS_PATTERN.matcher(stripped);
        if (pubMatcher.find()) {
            String className = pubMatcher.group(1);
            String fqcn = pkg != null ? pkg + "." + className : className;
            return new JavaTarget(className, fqcn);
        }

        String hintStem = extractJavaStem(filenameHint);
        String runClass = findClassWithMain(stripped);
        if (runClass == null) {
            Matcher anyMatcher = ANY_CLASS_PATTERN.matcher(stripped);
            if (anyMatcher.find()) {
                runClass = anyMatcher.group(1);
            }
        }
        String fileStem = hintStem != null ? hintStem : (runClass != null ? runClass : "Main");
        if (runClass == null) {
            runClass = fileStem;
        }
        String fqcn = pkg != null ? pkg + "." + runClass : runClass;
        return new JavaTarget(fileStem, fqcn);
    }

    private static String findClassWithMain(String stripped) {
        Matcher classMatcher = ANY_CLASS_PATTERN.matcher(stripped);
        while (classMatcher.find()) {
            String className = classMatcher.group(1);
            int braceOpen = stripped.indexOf('{', classMatcher.end());
            if (braceOpen < 0) {
                continue;
            }
            int depth = 1;
            int idx = braceOpen + 1;
            while (idx < stripped.length() && depth > 0) {
                char c = stripped.charAt(idx);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                }
                idx++;
            }
            String classBody = stripped.substring(braceOpen, idx);
            if (MAIN_METHOD_PATTERN.matcher(classBody).find()) {
                return className;
            }
        }
        return null;
    }

    private static String extractJavaStem(String filenameHint) {
        if (filenameHint == null || filenameHint.trim().isEmpty()) {
            return null;
        }
        String name = Path.of(filenameHint.trim()).getFileName().toString();
        if (name.endsWith(".java")) {
            name = name.substring(0, name.length() - 5);
        }
        if (name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            return name;
        }
        return null;
    }

    /**
     * Replaces comments and string/char literals with spaces so class/package regexes are never fooled.
     */
    private static String stripCommentsAndStrings(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                out.append("  ");
                i += 2;
                while (i < n && src.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                out.append("  ");
                i += 2;
                while (i < n) {
                    if (src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
                        out.append("  ");
                        i += 2;
                        break;
                    }
                    out.append(src.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
            } else if (c == '"' || c == '\'') {
                char quote = c;
                out.append(' ');
                i++;
                while (i < n) {
                    char sc = src.charAt(i);
                    out.append(' ');
                    if (sc == '\\' && i + 1 < n) {
                        out.append(' ');
                        i += 2;
                        continue;
                    }
                    i++;
                    if (sc == quote) {
                        break;
                    }
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static final class StreamDrain implements Runnable {
        private final InputStream in;
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private volatile boolean truncated = false;

        private StreamDrain(InputStream in, int maxBytes) {
            this.in = in;
            this.maxBytes = maxBytes;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[4096];
            try {
                int read;
                while ((read = in.read(chunk)) != -1) {
                    int remaining = maxBytes - buffer.size();
                    if (remaining > 0) {
                        int toWrite = Math.min(read, remaining);
                        buffer.write(chunk, 0, toWrite);
                        if (toWrite < read) {
                            truncated = true;
                        }
                    } else {
                        truncated = true;
                    }
                }
            } catch (IOException ignored) {
                // Stream closed when process terminated.
            }
        }

        private String getText() {
            return buffer.toString(StandardCharsets.UTF_8);
        }

        private boolean wasTruncated() {
            return truncated;
        }
    }

    static final class JavaTarget {
        final String fileStem;
        final String fqcn;

        JavaTarget(String fileStem, String fqcn) {
            this.fileStem = fileStem;
            this.fqcn = fqcn;
        }
    }

    private static final class CompileResult {
        final boolean success;
        final String summary;
        final String diagnostics;

        CompileResult(boolean success, String summary, String diagnostics) {
            this.success = success;
            this.summary = summary;
            this.diagnostics = diagnostics;
        }
    }

    private static final class RunResult {
        final boolean timedOut;
        final boolean memoryExceeded;
        final int exitCode;
        final long elapsedMs;
        final String stdout;
        final boolean stdoutTruncated;
        final String stderr;

        RunResult(
                boolean timedOut,
                boolean memoryExceeded,
                int exitCode,
                long elapsedMs,
                String stdout,
                boolean stdoutTruncated,
                String stderr
        ) {
            this.timedOut = timedOut;
            this.memoryExceeded = memoryExceeded;
            this.exitCode = exitCode;
            this.elapsedMs = elapsedMs;
            this.stdout = stdout;
            this.stdoutTruncated = stdoutTruncated;
            this.stderr = stderr;
        }
    }

    public static final class JudgeResult {
        private final String submissionId;
        private final Verdict verdict;
        private final int passedTests;
        private final int totalTests;
        private final long timeMs;
        private final String details;
        private final String diagnostics;
        private final boolean compiled;
        private final PlagiarismReport plagiarismReport;

        public JudgeResult(
                String submissionId,
                Verdict verdict,
                int passedTests,
                int totalTests,
                long timeMs,
                String details,
                String diagnostics
        ) {
            this(submissionId, verdict, passedTests, totalTests, timeMs, details, diagnostics,
                    false, PlagiarismReport.clean());
        }

        public JudgeResult(
                String submissionId,
                Verdict verdict,
                int passedTests,
                int totalTests,
                long timeMs,
                String details,
                String diagnostics,
                boolean compiled,
                PlagiarismReport plagiarismReport
        ) {
            this.submissionId = submissionId;
            this.verdict = verdict;
            this.passedTests = passedTests;
            this.totalTests = totalTests;
            this.timeMs = timeMs;
            this.details = details;
            this.diagnostics = diagnostics == null ? "" : diagnostics;
            this.compiled = compiled;
            this.plagiarismReport = plagiarismReport == null ? PlagiarismReport.clean() : plagiarismReport;
        }

        public String getSubmissionId() {
            return submissionId;
        }

        public Verdict getVerdict() {
            return verdict;
        }

        public int getPassedTests() {
            return passedTests;
        }

        public int getTotalTests() {
            return totalTests;
        }

        public long getTimeMs() {
            return timeMs;
        }

        public String getDetails() {
            return details;
        }

        public String getDiagnostics() {
            return diagnostics;
        }

        public boolean isCompiled() {
            return compiled;
        }

        public PlagiarismReport getPlagiarismReport() {
            return plagiarismReport;
        }
    }
}
