package codejudge.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Token-based plagiarism detector using k-gram fingerprinting (k=5) and Jaccard similarity.
 */
public final class PlagiarismDetector {
    public static final int K_GRAM_SIZE = 5;
    public static final double THRESHOLD_PERCENT = 80.0;

    private static final Set<String> C_KEYWORDS = Set.of(
            "auto", "break", "case", "char", "const", "continue", "default", "do",
            "double", "else", "enum", "extern", "float", "for", "goto", "if",
            "inline", "int", "long", "register", "restrict", "return", "short", "signed",
            "sizeof", "static", "struct", "switch", "typedef", "union", "unsigned", "void",
            "volatile", "while", "_Alignas", "_Alignof", "_Atomic", "_Bool", "_Complex",
            "_Generic", "_Imaginary", "_Noreturn", "_Static_assert", "_Thread_local"
    );

    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements",
            "import", "instanceof", "int", "interface", "long", "native", "new", "package",
            "private", "protected", "public", "return", "short", "static", "strictfp", "super",
            "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
            "volatile", "while", "var", "yield", "sealed", "permits", "record",
            "true", "false", "null"
    );

    private static final List<String> MULTI_CHAR_OPS = List.of(
            ">>>=", ">>>", "<<=", ">>=", "...",
            "++", "--", "+=", "-=", "*=", "/=", "%=", "==", "!=", "<=", ">=",
            "&&", "||", "<<", ">>", "&=", "|=", "^=", "->", "::"
    );

    private final Path logFile;
    private final int kGramSize;
    private final Object lock = new Object();
    private final Map<String, List<SubmissionEntry>> entriesByProblem = new HashMap<>();
    private final List<FlaggedPair> flaggedPairs = new ArrayList<>();

    public PlagiarismDetector(Path logFile) {
        this(logFile, K_GRAM_SIZE);
    }

    public PlagiarismDetector(Path logFile, int kGramSize) {
        this.logFile = logFile;
        this.kGramSize = Math.max(1, kGramSize);
    }

    /**
     * Normalizes compiled source code, compares its k-gram fingerprints against previous submissions
     * by other users on the same problem, logs any >= 80% matches, and records this submission.
     */
    public PlagiarismReport checkAndRecord(
            String submissionId,
            String username,
            String problemId,
            String language,
            String sourceCode
    ) {
        List<String> tokens = normalizeTokens(sourceCode, language);
        Set<Long> fingerprints = buildKGramFingerprints(tokens, kGramSize);

        List<FlaggedPair> newFlags = new ArrayList<>();
        synchronized (lock) {
            List<SubmissionEntry> prior = entriesByProblem.computeIfAbsent(problemId, k -> new ArrayList<>());
            Map<String, FlaggedPair> bestPerMatchedUser = new LinkedHashMap<>();

            for (SubmissionEntry prev : prior) {
                if (prev.username.equals(username)) {
                    continue;
                }
                JaccardResult sim = computeJaccard(fingerprints, prev.fingerprints);
                if (sim.isFlagged()) {
                    FlaggedPair candidate = new FlaggedPair(
                            Instant.now(),
                            problemId,
                            submissionId,
                            username,
                            prev.submissionId,
                            prev.username,
                            language,
                            sim.percentage
                    );
                    FlaggedPair existing = bestPerMatchedUser.get(prev.username);
                    if (existing == null || candidate.similarityPercent > existing.similarityPercent) {
                        bestPerMatchedUser.put(prev.username, candidate);
                    }
                }
            }

            if (!bestPerMatchedUser.isEmpty()) {
                newFlags.addAll(bestPerMatchedUser.values());
                newFlags.sort(Comparator.comparingDouble((FlaggedPair f) -> f.similarityPercent).reversed()
                        .thenComparing(f -> f.matchedUsername));
                flaggedPairs.addAll(newFlags);
                appendToLog(newFlags);
            }

            prior.add(new SubmissionEntry(submissionId, username, language, fingerprints));
        }

        if (newFlags.isEmpty()) {
            return PlagiarismReport.clean();
        }
        return new PlagiarismReport(true, newFlags.get(0), Collections.unmodifiableList(newFlags));
    }

    public List<FlaggedPair> getFlaggedPairs() {
        synchronized (lock) {
            return Collections.unmodifiableList(new ArrayList<>(flaggedPairs));
        }
    }

    public String formatFlaggedPairsReport() {
        List<FlaggedPair> snapshot = getFlaggedPairs();
        if (snapshot.isEmpty()) {
            return "No plagiarism flags recorded.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Flagged Plagiarism Pairs (").append(snapshot.size()).append("):\n");
        sb.append(String.format("%-8s %-10s %-14s %-10s %-14s %-6s %-10s%n",
                "Problem", "SubID", "User", "MatchSub", "MatchUser", "Lang", "Similarity"));
        sb.append("--------------------------------------------------------------------------------\n");
        for (FlaggedPair fp : snapshot) {
            sb.append(String.format(Locale.ROOT, "%-8s %-10s %-14s %-10s %-14s %-6s %.1f%%%n",
                    fp.problemId,
                    fp.submissionId,
                    fp.username,
                    fp.matchedSubmissionId,
                    fp.matchedUsername,
                    fp.language,
                    fp.similarityPercent));
        }
        return sb.toString().trim();
    }

    private void appendToLog(List<FlaggedPair> pairs) {
        if (logFile == null) {
            return;
        }
        try {
            Path parent = logFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            StringBuilder lines = new StringBuilder();
            for (FlaggedPair fp : pairs) {
                lines.append(fp.toLogLine()).append(System.lineSeparator());
            }
            Files.writeString(
                    logFile,
                    lines.toString(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            System.err.println("[Plagiarism] Failed to write log file " + logFile + ": " + e.getMessage());
        }
    }

    /**
     * Strips comments and whitespace, keeps keywords and operators, and maps identifiers to {@code ID},
     * numeric literals to {@code NUM}, and string/char literals to {@code STR}.
     */
    public static List<String> normalizeTokens(String sourceCode, String language) {
        if (sourceCode == null || sourceCode.isEmpty()) {
            return List.of();
        }
        String src = sourceCode.startsWith("\uFEFF") ? sourceCode.substring(1) : sourceCode;
        Set<String> keywords = "c".equalsIgnoreCase(language) ? C_KEYWORDS : JAVA_KEYWORDS;

        List<String> tokens = new ArrayList<>();
        int n = src.length();
        int i = 0;

        while (i < n) {
            char c = src.charAt(i);

            // 1. Whitespace
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }

            // 2. Line comments // ...
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }

            // 3. Block comments /* ... */
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i < n) {
                    if (src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
                        i += 2;
                        break;
                    }
                    i++;
                }
                continue;
            }

            // 4. Java text blocks """ ... """
            if (c == '"' && i + 2 < n && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                i += 3;
                while (i < n) {
                    char tc = src.charAt(i);
                    if (tc == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (tc == '"' && i + 2 < n && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                        i += 3;
                        break;
                    }
                    i++;
                }
                tokens.add("STR");
                continue;
            }

            // 5. String or char literal
            if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < n) {
                    char sc = src.charAt(i);
                    if (sc == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (sc == quote) {
                        i++;
                        break;
                    }
                    if (sc == '\n') {
                        break;
                    }
                    i++;
                }
                tokens.add("STR");
                continue;
            }

            // 6. Numeric literal (e.g. 42, 0xFF, 3.14f, .5, 1e-9, 1_000L)
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(src.charAt(i + 1)))) {
                boolean isHex = (c == '0' && i + 1 < n && (src.charAt(i + 1) == 'x' || src.charAt(i + 1) == 'X'));
                while (i < n) {
                    char nc = src.charAt(i);
                    if (Character.isLetterOrDigit(nc) || nc == '_' || nc == '.') {
                        if ((!isHex && (nc == 'e' || nc == 'E')) || (isHex && (nc == 'p' || nc == 'P'))) {
                            i++;
                            if (i < n && (src.charAt(i) == '+' || src.charAt(i) == '-')) {
                                i++;
                            }
                            continue;
                        }
                        i++;
                    } else {
                        break;
                    }
                }
                tokens.add("NUM");
                continue;
            }

            // 7. Identifiers and keywords
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                String word = src.substring(start, i);
                if (keywords.contains(word)) {
                    tokens.add(word);
                } else {
                    tokens.add("ID");
                }
                continue;
            }

            // 8. Multi-character operators
            String matchedOp = matchMultiCharOperator(src, i);
            if (matchedOp != null) {
                tokens.add(matchedOp);
                i += matchedOp.length();
                continue;
            }

            // 9. Single-character operator or delimiter
            tokens.add(String.valueOf(c));
            i++;
        }

        return tokens;
    }

    public static Set<Long> buildKGramFingerprints(List<String> tokens, int k) {
        if (tokens == null || tokens.size() < k || k <= 0) {
            return Set.of();
        }
        Set<Long> fps = new HashSet<>(Math.max(16, tokens.size() - k + 1));
        for (int i = 0; i <= tokens.size() - k; i++) {
            fps.add(hashKGram(tokens, i, k));
        }
        return fps;
    }

    public static JaccardResult computeJaccard(Set<Long> a, Set<Long> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return new JaccardResult(0L, a.size() + (long) b.size(), 0.0);
        }
        Set<Long> smaller = a.size() <= b.size() ? a : b;
        Set<Long> larger = a.size() <= b.size() ? b : a;
        long intersection = 0L;
        for (Long fp : smaller) {
            if (larger.contains(fp)) {
                intersection++;
            }
        }
        long union = (long) a.size() + b.size() - intersection;
        double percentage = union == 0L ? 0.0 : (intersection * 100.0) / union;
        return new JaccardResult(intersection, union, percentage);
    }

    private static long hashKGram(List<String> tokens, int start, int k) {
        long h = 0xcbf29ce484222325L;
        final long prime = 0x100000001b3L;
        for (int i = 0; i < k; i++) {
            String tok = tokens.get(start + i);
            for (int j = 0; j < tok.length(); j++) {
                h ^= tok.charAt(j);
                h *= prime;
            }
            h ^= 0x1f;
            h *= prime;
        }
        return h;
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$';
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static String matchMultiCharOperator(String src, int index) {
        for (String op : MULTI_CHAR_OPS) {
            if (src.startsWith(op, index)) {
                return op;
            }
        }
        return null;
    }

    private static final class SubmissionEntry {
        final String submissionId;
        final String username;
        final String language;
        final Set<Long> fingerprints;

        SubmissionEntry(String submissionId, String username, String language, Set<Long> fingerprints) {
            this.submissionId = submissionId;
            this.username = username;
            this.language = language;
            this.fingerprints = fingerprints;
        }
    }

    public static final class JaccardResult {
        public final long intersection;
        public final long union;
        public final double percentage;

        public JaccardResult(long intersection, long union, double percentage) {
            this.intersection = intersection;
            this.union = union;
            this.percentage = percentage;
        }

        public boolean isFlagged() {
            return union > 0L && (intersection * 5L >= union * 4L);
        }
    }

    public static final class FlaggedPair {
        public final Instant timestamp;
        public final String problemId;
        public final String submissionId;
        public final String username;
        public final String matchedSubmissionId;
        public final String matchedUsername;
        public final String language;
        public final double similarityPercent;

        public FlaggedPair(
                Instant timestamp,
                String problemId,
                String submissionId,
                String username,
                String matchedSubmissionId,
                String matchedUsername,
                String language,
                double similarityPercent
        ) {
            this.timestamp = timestamp;
            this.problemId = problemId;
            this.submissionId = submissionId;
            this.username = username;
            this.matchedSubmissionId = matchedSubmissionId;
            this.matchedUsername = matchedUsername;
            this.language = language;
            this.similarityPercent = similarityPercent;
        }

        public String toLogLine() {
            return String.format(
                    Locale.ROOT,
                    "%s FLAGGED problem=%s submission=%s user=%s matchedSubmission=%s matchedUser=%s language=%s similarity=%.2f%%",
                    timestamp,
                    problemId,
                    submissionId,
                    username,
                    matchedSubmissionId,
                    matchedUsername,
                    language,
                    similarityPercent
            );
        }
    }

    public static final class PlagiarismReport {
        private static final PlagiarismReport CLEAN = new PlagiarismReport(false, null, List.of());

        private final boolean flagged;
        private final FlaggedPair topMatch;
        private final List<FlaggedPair> matches;

        private PlagiarismReport(boolean flagged, FlaggedPair topMatch, List<FlaggedPair> matches) {
            this.flagged = flagged;
            this.topMatch = topMatch;
            this.matches = matches;
        }

        public static PlagiarismReport clean() {
            return CLEAN;
        }

        public boolean isFlagged() {
            return flagged;
        }

        public FlaggedPair getTopMatch() {
            return topMatch;
        }

        public List<FlaggedPair> getMatches() {
            return matches;
        }
    }
}
