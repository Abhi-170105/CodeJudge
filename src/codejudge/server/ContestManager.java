package codejudge.server;

import codejudge.common.Message;
import codejudge.common.Protocol;
import codejudge.common.Verdict;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Thread-safe contest lifecycle, countdown broadcasting, ICPC-style scoring, and freeze visibility manager.
 */
public final class ContestManager {
    public enum ContestState {
        NOT_STARTED,
        RUNNING,
        ENDED
    }

    private final Set<ClientHandler> activeClients;
    private final long timerIntervalMs;
    private final long freezeWindowMs;
    private final LongSupplier clockMs;
    private final ScheduledExecutorService scheduler;
    private final Object lock = new Object();

    private long contestId = 0L;
    private ContestState state = ContestState.NOT_STARTED;
    private long startTimeMs = 0L;
    private long durationMs = 0L;
    private long endTimeMs = 0L;
    private final List<ContestSubmission> submissions = new ArrayList<>();
    private ScheduledFuture<?> timerTask;
    private ScheduledFuture<?> endTask;

    public ContestManager(Set<ClientHandler> activeClients) {
        this(
                activeClients,
                Protocol.DEFAULT_TIMER_INTERVAL_MS,
                Protocol.DEFAULT_FREEZE_WINDOW_MS,
                System::currentTimeMillis
        );
    }

    public ContestManager(
            Set<ClientHandler> activeClients,
            long timerIntervalMs,
            long freezeWindowMs,
            LongSupplier clockMs
    ) {
        this.activeClients = activeClients;
        this.timerIntervalMs = Math.max(50L, timerIntervalMs);
        this.freezeWindowMs = Math.max(0L, freezeWindowMs);
        this.clockMs = clockMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "contest-timer");
            t.setDaemon(true);
            return t;
        });
    }

    public String startContest(double minutes) {
        if (!Double.isFinite(minutes) || minutes <= 0.0) {
            return "Invalid duration. Usage: start <positive_minutes>";
        }
        long durMs = Math.max(1000L, Math.round(minutes * 60_000.0));
        return startContestDurationMs(durMs);
    }

    public String startContestDurationMs(long durMs) {
        if (durMs <= 0L) {
            return "Invalid duration. Must be > 0 ms.";
        }

        Message initialTimer;
        long startedId;
        long remainingSec;
        boolean frozen;

        synchronized (lock) {
            if (state == ContestState.RUNNING) {
                long rem = Math.max(0L, endTimeMs - clockMs.getAsLong());
                return "Contest #" + contestId + " is already running (remaining: "
                        + formatSeconds((rem + 999L) / 1000L) + "). Use 'stop' first.";
            }

            cancelScheduledTasksLocked();

            contestId++;
            startedId = contestId;
            state = ContestState.RUNNING;
            startTimeMs = clockMs.getAsLong();
            durationMs = durMs;
            endTimeMs = startTimeMs + durMs;
            submissions.clear();

            remainingSec = (durMs + 999L) / 1000L;
            frozen = durMs <= freezeWindowMs;
            initialTimer = buildTimerMessage(startedId, remainingSec, (durMs + 999L) / 1000L, frozen);

            timerTask = scheduler.scheduleAtFixedRate(
                    this::onTimerTick,
                    timerIntervalMs,
                    timerIntervalMs,
                    TimeUnit.MILLISECONDS
            );
            endTask = scheduler.schedule(
                    this::onTimeExpired,
                    durMs,
                    TimeUnit.MILLISECONDS
            );
        }

        broadcastToLoggedIn(viewer -> initialTimer);
        return "Contest #" + startedId + " started for " + formatSeconds(remainingSec)
                + (frozen ? " (started within freeze window)" : "") + ".";
    }

    public String stopContest() {
        EndSnapshot ended = finishContestLocked("STOPPED");
        if (ended == null) {
            return "No contest is currently running.";
        }
        broadcastEnd(ended);
        return "Contest #" + ended.contestId + " stopped. Final standings broadcast to clients.";
    }

    public String getStatusReport() {
        Snapshot snap;
        synchronized (lock) {
            snap = captureSnapshotLocked();
        }
        int loggedInCount = 0;
        for (ClientHandler c : activeClients) {
            if (c.isLoggedIn()) {
                loggedInCount++;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Contest #").append(snap.contestId)
                .append(" | State: ").append(snap.effectiveStatusLabel())
                .append(" | Remaining: ").append(formatSeconds(snap.remainingSec))
                .append(" | Frozen: ").append(snap.frozenNow)
                .append(" | Submissions: ").append(snap.submissions.size())
                .append(" | Connected Clients: ").append(activeClients.size())
                .append(" (logged in: ").append(loggedInCount).append(")");

        if (snap.state != ContestState.NOT_STARTED) {
            List<StandingRow> rows = computeStandings(snap.submissions, null, true);
            if (!rows.isEmpty()) {
                sb.append('\n').append(formatStandingsTable(rows));
            }
        }
        return sb.toString();
    }

    public Optional<Message> getCurrentTimerMessage() {
        synchronized (lock) {
            if (state != ContestState.RUNNING) {
                return Optional.empty();
            }
            long remainingMs = Math.max(0L, endTimeMs - clockMs.getAsLong());
            if (remainingMs <= 0L) {
                return Optional.empty();
            }
            long remSec = (remainingMs + 999L) / 1000L;
            long durSec = (durationMs + 999L) / 1000L;
            boolean frozen = remainingMs <= freezeWindowMs;
            return Optional.of(buildTimerMessage(contestId, remSec, durSec, frozen));
        }
    }

    public SubmissionContext captureSubmissionStart() {
        synchronized (lock) {
            if (state != ContestState.RUNNING) {
                return SubmissionContext.outsideContest();
            }
            long now = clockMs.getAsLong();
            if (now >= endTimeMs) {
                return SubmissionContext.outsideContest();
            }
            long elapsedMs = Math.max(0L, now - startTimeMs);
            long remainingMs = endTimeMs - now;
            boolean duringFreeze = remainingMs <= freezeWindowMs;
            return new SubmissionContext(true, contestId, elapsedMs, duringFreeze);
        }
    }

    public void recordVerdict(SubmissionContext ctx, String username, String problemId, Verdict verdict) {
        if (ctx == null || !ctx.inContest) {
            return;
        }

        Snapshot snap;
        synchronized (lock) {
            if (state != ContestState.RUNNING || contestId != ctx.contestId) {
                return;
            }
            long now = clockMs.getAsLong();
            boolean frozenNow = (endTimeMs - now) <= freezeWindowMs;
            boolean duringFreeze = ctx.duringFreeze || frozenNow;
            submissions.add(new ContestSubmission(username, problemId, verdict, ctx.elapsedMs, duringFreeze));
            snap = captureSnapshotLocked();
        }

        broadcastLeaderboard(snap);
    }

    public Message buildLeaderboardResponse(String viewerUsername, String reqId) {
        Snapshot snap;
        synchronized (lock) {
            snap = captureSnapshotLocked();
        }
        boolean revealAll = (snap.state != ContestState.RUNNING) || !snap.frozenNow;
        return buildLeaderboardMessage(snap, viewerUsername, revealAll, false, reqId);
    }

    public void shutdown() {
        synchronized (lock) {
            cancelScheduledTasksLocked();
        }
        scheduler.shutdownNow();
    }

    private void onTimerTick() {
        Message timerMsg = null;
        EndSnapshot expired = null;

        synchronized (lock) {
            if (state != ContestState.RUNNING) {
                return;
            }
            long now = clockMs.getAsLong();
            long remainingMs = endTimeMs - now;
            if (remainingMs <= 0L) {
                expired = finishContestLocked("TIME_UP");
            } else {
                long remSec = (remainingMs + 999L) / 1000L;
                long durSec = (durationMs + 999L) / 1000L;
                boolean frozen = remainingMs <= freezeWindowMs;
                timerMsg = buildTimerMessage(contestId, remSec, durSec, frozen);
            }
        }

        if (expired != null) {
            broadcastEnd(expired);
        } else if (timerMsg != null) {
            Message msg = timerMsg;
            broadcastToLoggedIn(viewer -> msg);
        }
    }

    private void onTimeExpired() {
        EndSnapshot ended = finishContestLocked("TIME_UP");
        if (ended != null) {
            broadcastEnd(ended);
        }
    }

    private EndSnapshot finishContestLocked(String reason) {
        synchronized (lock) {
            if (state != ContestState.RUNNING) {
                return null;
            }
            state = ContestState.ENDED;
            cancelScheduledTasksLocked();
            Snapshot snap = captureSnapshotLocked();
            return new EndSnapshot(snap.contestId, reason, snap);
        }
    }

    private void cancelScheduledTasksLocked() {
        if (timerTask != null) {
            timerTask.cancel(false);
            timerTask = null;
        }
        if (endTask != null) {
            endTask.cancel(false);
            endTask = null;
        }
    }

    private Snapshot captureSnapshotLocked() {
        long now = clockMs.getAsLong();
        long remMs = (state == ContestState.RUNNING) ? Math.max(0L, endTimeMs - now) : 0L;
        long remSec = (remMs + 999L) / 1000L;
        boolean frozenNow = (state == ContestState.RUNNING) && (remMs <= freezeWindowMs);
        return new Snapshot(contestId, state, remSec, frozenNow, new ArrayList<>(submissions));
    }

    private void broadcastLeaderboard(Snapshot snap) {
        if (!snap.frozenNow) {
            Message shared = buildLeaderboardMessage(snap, null, true, true, null);
            broadcastToLoggedIn(viewer -> shared);
        } else {
            broadcastToLoggedIn(viewer -> buildLeaderboardMessage(snap, viewer, false, true, null));
        }
    }

    private void broadcastEnd(EndSnapshot ended) {
        List<StandingRow> rows = computeStandings(ended.snapshot.submissions, null, true);
        Message endMsg = Message.builder(Protocol.TYPE_CONTEST_END)
                .header("push", "true")
                .header("contestid", ended.contestId)
                .header("reason", ended.reason)
                .header("frozen", "false")
                .header("count", rows.size())
                .body(serializeStandings(rows))
                .build();

        System.out.println("[Contest] Contest #" + ended.contestId + " ended (" + ended.reason + ").");
        if (!rows.isEmpty()) {
            System.out.println(formatStandingsTable(rows));
        }
        broadcastToLoggedIn(viewer -> endMsg);
    }

    private void broadcastToLoggedIn(Function<String, Message> factory) {
        for (ClientHandler client : activeClients) {
            String user = client.getUsername();
            if (user == null) {
                continue;
            }
            try {
                Message msg = factory.apply(user);
                if (msg != null) {
                    client.send(msg);
                }
            } catch (IOException e) {
                activeClients.remove(client);
                client.closeQuietly();
            }
        }
    }

    private static Message buildTimerMessage(long contestId, long remainingSec, long durationSec, boolean frozen) {
        return Message.builder(Protocol.TYPE_TIMER)
                .header("push", "true")
                .header("contestid", contestId)
                .header("status", frozen ? "FROZEN" : "RUNNING")
                .header("remainingsec", remainingSec)
                .header("durationsec", durationSec)
                .header("frozen", Boolean.toString(frozen))
                .build();
    }

    private static Message buildLeaderboardMessage(
            Snapshot snap,
            String viewerUsername,
            boolean revealAll,
            boolean isPush,
            String reqId
    ) {
        List<StandingRow> rows = computeStandings(snap.submissions, viewerUsername, revealAll);
        Message.Builder builder = Message.builder(Protocol.TYPE_LEADERBOARD)
                .header("contestid", snap.contestId)
                .header("status", snap.effectiveStatusLabel())
                .header("frozen", Boolean.toString(snap.frozenNow))
                .header("remainingsec", snap.remainingSec)
                .header("count", rows.size())
                .body(serializeStandings(rows));
        if (isPush) {
            builder.header("push", "true");
        }
        if (reqId != null) {
            builder.header("reqid", reqId);
        }
        return builder.build();
    }

    static List<StandingRow> computeStandings(
            List<ContestSubmission> submissions,
            String viewerUsername,
            boolean revealAll
    ) {
        Map<String, UserStats> byUser = new LinkedHashMap<>();
        for (ContestSubmission s : submissions) {
            if (!revealAll && s.duringFreeze && !s.username.equals(viewerUsername)) {
                continue;
            }
            UserStats user = byUser.computeIfAbsent(s.username, UserStats::new);
            ProblemStats ps = user.problems.computeIfAbsent(s.problemId, ProblemStats::new);
            if (ps.solved) {
                continue;
            }
            if (s.verdict == Verdict.AC) {
                ps.solved = true;
                ps.solveMinutes = s.elapsedMs / 60_000L;
                ps.updatedDuringFreeze = ps.updatedDuringFreeze || s.duringFreeze;
                user.solvedCount++;
                user.totalPenaltyMinutes += ps.solveMinutes
                        + (ps.wrongAttempts * Protocol.WRONG_ATTEMPT_PENALTY_MINUTES);
                user.lastAcElapsedMs = Math.max(user.lastAcElapsedMs, s.elapsedMs);
            } else if (s.verdict != Verdict.CE) {
                ps.wrongAttempts++;
                ps.updatedDuringFreeze = ps.updatedDuringFreeze || s.duringFreeze;
            }
        }

        List<UserStats> sorted = new ArrayList<>(byUser.values());
        sorted.sort(Comparator
                .comparingInt((UserStats u) -> u.solvedCount).reversed()
                .thenComparingLong(u -> u.totalPenaltyMinutes)
                .thenComparingLong(u -> u.lastAcElapsedMs)
                .thenComparing(u -> u.username));

        List<StandingRow> rows = new ArrayList<>(sorted.size());
        int currentRank = 0;
        int prevSolved = -1;
        long prevPenalty = -1;
        for (int i = 0; i < sorted.size(); i++) {
            UserStats u = sorted.get(i);
            if (i == 0 || u.solvedCount != prevSolved || u.totalPenaltyMinutes != prevPenalty) {
                currentRank = i + 1;
                prevSolved = u.solvedCount;
                prevPenalty = u.totalPenaltyMinutes;
            }
            rows.add(new StandingRow(
                    currentRank,
                    u.username,
                    u.solvedCount,
                    u.totalPenaltyMinutes,
                    u.formatProblemSummary()
            ));
        }
        return rows;
    }

    private static String serializeStandings(List<StandingRow> rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            StandingRow r = rows.get(i);
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(r.rank).append('\t')
                    .append(r.username).append('\t')
                    .append(r.solvedCount).append('\t')
                    .append(r.penaltyMinutes).append('\t')
                    .append(r.problemSummary);
        }
        return sb.toString();
    }

    public static String formatStandingsTable(List<StandingRow> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-6s %-18s %-8s %-12s %s%n", "Rank", "User", "Solved", "Penalty(m)", "Problems"));
        sb.append("----------------------------------------------------------------------\n");
        for (StandingRow r : rows) {
            sb.append(String.format("%-6d %-18s %-8d %-12d %s%n",
                    r.rank, r.username, r.solvedCount, r.penaltyMinutes, r.problemSummary));
        }
        return sb.toString().trim();
    }

    public static String formatSeconds(long totalSeconds) {
        long clamped = Math.max(0L, totalSeconds);
        long hours = clamped / 3600L;
        long mins = (clamped % 3600L) / 60L;
        long secs = clamped % 60L;
        if (hours > 0) {
            return String.format("%02d:%02d:%02d", hours, mins, secs);
        }
        return String.format("%02d:%02d", mins, secs);
    }

    public static final class SubmissionContext {
        private final boolean inContest;
        private final long contestId;
        private final long elapsedMs;
        private final boolean duringFreeze;

        private SubmissionContext(boolean inContest, long contestId, long elapsedMs, boolean duringFreeze) {
            this.inContest = inContest;
            this.contestId = contestId;
            this.elapsedMs = elapsedMs;
            this.duringFreeze = duringFreeze;
        }

        private static SubmissionContext outsideContest() {
            return new SubmissionContext(false, -1L, 0L, false);
        }
    }

    static final class ContestSubmission {
        final String username;
        final String problemId;
        final Verdict verdict;
        final long elapsedMs;
        final boolean duringFreeze;

        ContestSubmission(String username, String problemId, Verdict verdict, long elapsedMs, boolean duringFreeze) {
            this.username = username;
            this.problemId = problemId;
            this.verdict = verdict;
            this.elapsedMs = elapsedMs;
            this.duringFreeze = duringFreeze;
        }
    }

    public static final class StandingRow {
        public final int rank;
        public final String username;
        public final int solvedCount;
        public final long penaltyMinutes;
        public final String problemSummary;

        StandingRow(int rank, String username, int solvedCount, long penaltyMinutes, String problemSummary) {
            this.rank = rank;
            this.username = username;
            this.solvedCount = solvedCount;
            this.penaltyMinutes = penaltyMinutes;
            this.problemSummary = problemSummary;
        }
    }

    private static final class Snapshot {
        final long contestId;
        final ContestState state;
        final long remainingSec;
        final boolean frozenNow;
        final List<ContestSubmission> submissions;

        Snapshot(long contestId, ContestState state, long remainingSec, boolean frozenNow,
                 List<ContestSubmission> submissions) {
            this.contestId = contestId;
            this.state = state;
            this.remainingSec = remainingSec;
            this.frozenNow = frozenNow;
            this.submissions = submissions;
        }

        String effectiveStatusLabel() {
            if (state == ContestState.RUNNING && frozenNow) {
                return "FROZEN";
            }
            return state.name();
        }
    }

    private static final class EndSnapshot {
        final long contestId;
        final String reason;
        final Snapshot snapshot;

        EndSnapshot(long contestId, String reason, Snapshot snapshot) {
            this.contestId = contestId;
            this.reason = reason;
            this.snapshot = snapshot;
        }
    }

    private static final class ProblemStats {
        final String problemId;
        boolean solved = false;
        long solveMinutes = 0L;
        int wrongAttempts = 0;
        boolean updatedDuringFreeze = false;

        ProblemStats(String problemId) {
            this.problemId = problemId;
        }

        String format() {
            StringBuilder sb = new StringBuilder();
            sb.append(problemId).append(':');
            if (solved) {
                sb.append("+(").append(solveMinutes).append('m');
                if (wrongAttempts > 0) {
                    sb.append(",-").append(wrongAttempts);
                }
                sb.append(')');
            } else if (wrongAttempts > 0) {
                sb.append('-').append(wrongAttempts);
            }
            if (updatedDuringFreeze) {
                sb.append('*');
            }
            return sb.toString();
        }
    }

    private static final class UserStats {
        final String username;
        int solvedCount = 0;
        long totalPenaltyMinutes = 0L;
        long lastAcElapsedMs = 0L;
        final Map<String, ProblemStats> problems = new TreeMap<>();

        UserStats(String username) {
            this.username = username;
        }

        String formatProblemSummary() {
            if (problems.isEmpty()) {
                return "-";
            }
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (ProblemStats ps : problems.values()) {
                if (!ps.solved && ps.wrongAttempts == 0) {
                    continue;
                }
                if (!first) {
                    sb.append(' ');
                }
                sb.append(ps.format());
                first = false;
            }
            return sb.length() == 0 ? "-" : sb.toString();
        }
    }
}
