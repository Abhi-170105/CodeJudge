package codejudge.common;

/**
 * Evaluation verdicts returned by the CodeJudge evaluation engine.
 */
public enum Verdict {
    AC("Accepted"),
    WA("Wrong Answer"),
    TLE("Time Limit Exceeded"),
    MLE("Memory Limit Exceeded"),
    CE("Compile Error"),
    RE("Runtime Error");

    private final String description;

    Verdict(String description) {
        this.description = description;
    }

    public String getDescription() {
        return description;
    }
}
