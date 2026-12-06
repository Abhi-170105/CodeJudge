package codejudge.common;

/**
 * Immutable summary metadata for a problem exposed to clients.
 */
public final class ProblemInfo {
    private final String id;
    private final String title;
    private final long timeLimitMs;
    private final int testCount;
    private final String statement;

    public ProblemInfo(String id, String title, long timeLimitMs, int testCount, String statement) {
        this.id = id;
        this.title = title;
        this.timeLimitMs = timeLimitMs;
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

    public int getTestCount() {
        return testCount;
    }

    public String getStatement() {
        return statement;
    }
}
