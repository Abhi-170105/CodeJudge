package codejudge.common;

/**
 * Shared protocol constants for the CodeJudge custom text protocol.
 */
public final class Protocol {
    public static final int DEFAULT_PORT = 9090;
    public static final long DEFAULT_TIME_LIMIT_MS = 2000L;
    public static final long DEFAULT_MEMORY_LIMIT_MB = 256L;
    public static final int MAX_SUBMISSION_BYTES = 64 * 1024;
    public static final long DEFAULT_TIMER_INTERVAL_MS = 10_000L;
    public static final long DEFAULT_FREEZE_WINDOW_MS = 5 * 60 * 1000L;
    public static final long WRONG_ATTEMPT_PENALTY_MINUTES = 5L;
    public static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

    // Client -> Server message types
    public static final String TYPE_LOGIN = "LOGIN";
    public static final String TYPE_LIST_PROBLEMS = "LIST_PROBLEMS";
    public static final String TYPE_GET_PROBLEM = "GET_PROBLEM";
    public static final String TYPE_SUBMIT = "SUBMIT";
    public static final String TYPE_GET_LEADERBOARD = "GET_LEADERBOARD";
    public static final String TYPE_QUIT = "QUIT";

    // Server -> Client message types
    public static final String TYPE_OK = "OK";
    public static final String TYPE_ERROR = "ERROR";
    public static final String TYPE_PROBLEMS = "PROBLEMS";
    public static final String TYPE_PROBLEM_DETAIL = "PROBLEM_DETAIL";
    public static final String TYPE_VERDICT = "VERDICT";
    public static final String TYPE_TIMER = "TIMER";
    public static final String TYPE_LEADERBOARD = "LEADERBOARD";
    public static final String TYPE_CONTEST_END = "CONTEST_END";
    public static final String TYPE_SERVER_SHUTDOWN = "SERVER_SHUTDOWN";

    private Protocol() {
    }
}
