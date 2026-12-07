package codejudge.common;

/**
 * Immutable summary metadata for a problem exposed to clients.
 */
public final class ProblemInfo {
    private final String id;
    private final String title;
    private final long timeLimitMs;
    private final long memoryLimitMb;
    private final int testCount;
    private final String statement;

    public ProblemInfo(String id, String title, long timeLimitMs, int testCount, String statement) {
        this(id, title, timeLimitMs, Protocol.DEFAULT_MEMORY_LIMIT_MB, testCount, statement);
    }

    public ProblemInfo(
            String id,
            String title,
            long timeLimitMs,
            long memoryLimitMb,
            int testCount,
            String statement
    ) {
        this.id = id;
        this.title = title;
        this.timeLimitMs = timeLimitMs;
        this.memoryLimitMb = memoryLimitMb;
        this.testCount = testCount;
        this.statement = statement == null ? "" : statement;
    }

    public String getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public long getTimeLimitMs() {
        return timeLimitMs;
    }

    public long getMemoryLimitMb() {
        return memoryLimitMb;
    }

    public int getTestCount() {
        return testCount;
    }

    public String getStatement() {
        return statement;
    }
}
