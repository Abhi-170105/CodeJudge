package codejudge.common;

/**
 * Shared protocol constants for the CodeJudge custom text protocol.
 */
public final class Protocol {
    public static final int DEFAULT_PORT = 9090;
    public static final long DEFAULT_TIME_LIMIT_MS = 2000L;
    public static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

    // Client -> Server message types
    public static final String TYPE_LOGIN = "LOGIN";
    public static final String TYPE_LIST_PROBLEMS = "LIST_PROBLEMS";
    public static final String TYPE_GET_PROBLEM = "GET_PROBLEM";
    public static final String TYPE_SUBMIT = "SUBMIT";
    public static final String TYPE_QUIT = "QUIT";

    // Server -> Client message types
    public static final String TYPE_OK = "OK";
    public static final String TYPE_ERROR = "ERROR";
    public static final String TYPE_PROBLEMS = "PROBLEMS";
    public static final String TYPE_PROBLEM_DETAIL = "PROBLEM_DETAIL";
    public static final String TYPE_VERDICT = "VERDICT";

    private Protocol() {
    }
}
