package codejudge.server;

import codejudge.common.Message;
import codejudge.common.MessageCodec;
import codejudge.common.ProblemInfo;
import codejudge.common.Protocol;
import codejudge.server.ContestManager.SubmissionContext;
import codejudge.server.PlagiarismDetector.FlaggedPair;
import codejudge.server.ProblemRepository.LoadedProblem;
import codejudge.server.SubmissionJudge.JudgeResult;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Handles a single connected TCP client on its dedicated thread.
 */
public final class ClientHandler implements Runnable {
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,32}$");

    private final long clientId;
    private final Socket socket;
    private final ProblemRepository problemRepository;
    private final SubmissionJudge submissionJudge;
    private final ContestManager contestManager;
    private final Set<ClientHandler> activeClients;
    private final OutputStream out;
    private final InputStream in;

    private volatile String username;

    public ClientHandler(
            long clientId,
            Socket socket,
            ProblemRepository problemRepository,
            SubmissionJudge submissionJudge,
            ContestManager contestManager,
            Set<ClientHandler> activeClients
    ) throws IOException {
        this.clientId = clientId;
        this.socket = socket;
        this.problemRepository = problemRepository;
        this.submissionJudge = submissionJudge;
        this.contestManager = contestManager;
        this.activeClients = activeClients;
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream());
    }

    public void send(Message message) throws IOException {
        MessageCodec.writeMessage(out, message);
    }

    public boolean isLoggedIn() {
        return username != null;
    }

    public String getUsername() {
        return username;
    }

    public void closeQuietly() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void run() {
        String remote = socket.getRemoteSocketAddress().toString();
        System.out.println("[Server] Client #" + clientId + " connected from " + remote);
        try {
            while (true) {
                Message request = MessageCodec.readMessage(in);
                if (request == null) {
                    break;
                }
                boolean shouldContinue = handleRequest(request);
                if (!shouldContinue) {
                    break;
                }
            }
        } catch (IOException e) {
            System.out.println("[Server] Client #" + clientId + " connection closed: " + e.getMessage());
        } finally {
            activeClients.remove(this);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            System.out.println("[Server] Client #" + clientId
                    + (username != null ? " (" + username + ")" : "") + " disconnected");
        }
    }

    private boolean handleRequest(Message req) throws IOException {
        String type = req.getType();
        switch (type) {
            case Protocol.TYPE_LOGIN:
                handleLogin(req);
                return true;
            case Protocol.TYPE_LIST_PROBLEMS:
                handleListProblems(req);
                return true;
            case Protocol.TYPE_GET_PROBLEM:
                handleGetProblem(req);
                return true;
            case Protocol.TYPE_SUBMIT:
                handleSubmit(req);
                return true;
            case Protocol.TYPE_GET_LEADERBOARD:
                handleGetLeaderboard(req);
                return true;
            case Protocol.TYPE_QUIT:
                sendReply(req, Message.builder(Protocol.TYPE_OK)
                        .header("message", "Goodbye"));
                return false;
            default:
                sendError(req, "Unknown command: " + type);
                return true;
        }
    }

    private void handleLogin(Message req) throws IOException {
        String candidate = req.getHeader("username");
        if (candidate == null || !USERNAME_PATTERN.matcher(candidate).matches()) {
            sendError(req, "Invalid username. Use 1-32 characters from [A-Za-z0-9_.-]");
            return;
        }
        sendReply(req, Message.builder(Protocol.TYPE_OK)
                .header("username", candidate)
                .header("message", "Logged in as " + candidate));
        this.username = candidate;
        System.out.println("[Server] Client #" + clientId + " logged in as '" + candidate + "'");

        Optional<Message> activeTimer = contestManager.getCurrentTimerMessage();
        if (activeTimer.isPresent()) {
            send(activeTimer.get());
        }
    }

    private void handleListProblems(Message req) throws IOException {
        List<ProblemInfo> list = problemRepository.listProblems();
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            ProblemInfo p = list.get(i);
            if (i > 0) {
                body.append('\n');
            }
            body.append(p.getId()).append('\t')
                    .append(p.getTitle()).append('\t')
                    .append(p.getTimeLimitMs()).append('\t')
                    .append(p.getTestCount()).append('\t')
                    .append(p.getMemoryLimitMb());
        }
        sendReply(req, Message.builder(Protocol.TYPE_PROBLEMS)
                .header("count", list.size())
                .body(body.toString()));
    }

    private void handleGetProblem(Message req) throws IOException {
        String problemId = req.getHeader("problem");
        if (problemId == null || problemId.isEmpty()) {
            sendError(req, "Missing required header: problem");
            return;
        }
        Optional<LoadedProblem> found = problemRepository.findProblem(problemId);
        if (found.isEmpty()) {
            sendError(req, "Problem not found: " + problemId);
            return;
        }
        ProblemInfo info = found.get().getInfo();
        sendReply(req, Message.builder(Protocol.TYPE_PROBLEM_DETAIL)
                .header("id", info.getId())
                .header("title", info.getTitle())
                .header("timelimitms", info.getTimeLimitMs())
                .header("memorylimitmb", info.getMemoryLimitMb())
                .header("tests", info.getTestCount())
                .body(info.getStatement()));
    }

    private void handleGetLeaderboard(Message req) throws IOException {
        Message reply = contestManager.buildLeaderboardResponse(this.username, req.getHeader("reqid"));
        send(reply);
    }

    private void handleSubmit(Message req) throws IOException {
        if (this.username == null) {
            sendError(req, "Not logged in. Send LOGIN first.");
            return;
        }

        String problemId = req.getHeader("problem");
        String language = req.getHeader("language");
        String filename = req.getHeaderOrDefault("filename", "");
        String sourceCode = req.getBody();

        if (problemId == null || problemId.isEmpty()) {
            sendError(req, "Missing required header: problem");
            return;
        }
        Optional<LoadedProblem> problemOpt = problemRepository.findProblem(problemId);
        if (problemOpt.isEmpty()) {
            sendError(req, "Problem not found: " + problemId);
            return;
        }

        if (language == null || language.isEmpty()) {
            sendError(req, "Missing required header: language (supported: c, java)");
            return;
        }
        String normalizedLang = language.trim().toLowerCase(Locale.ROOT);
        if (!"c".equals(normalizedLang) && !"java".equals(normalizedLang)) {
            sendError(req, "Unsupported language '" + language + "'. Supported: c, java");
            return;
        }

        if (sourceCode == null || sourceCode.trim().isEmpty()) {
            sendError(req, "Submission source code is empty");
            return;
        }

        int sourceByteLength = sourceCode.getBytes(StandardCharsets.UTF_8).length;
        if (sourceByteLength > Protocol.MAX_SUBMISSION_BYTES) {
            sendError(req, "Submission exceeds maximum size of 64 KB ("
                    + sourceByteLength + " > " + Protocol.MAX_SUBMISSION_BYTES + " bytes)");
            return;
        }

        LoadedProblem problem = problemOpt.get();
        SubmissionContext contestCtx = contestManager.captureSubmissionStart();
        System.out.println("[Server] Evaluating submission from '" + username
                + "' for problem " + problem.getInfo().getId() + " (" + normalizedLang + ")");

        JudgeResult result = submissionJudge.evaluate(username, problem, normalizedLang, filename, sourceCode);

        System.out.println("[Server] Submission " + result.getSubmissionId()
                + " (" + username + ", problem " + problem.getInfo().getId() + "): "
                + result.getVerdict() + " - " + result.getDetails()
                + (result.getPlagiarismReport().isFlagged() ? " [FLAGGED]" : ""));

        if (result.getPlagiarismReport().isFlagged()) {
            for (FlaggedPair fp : result.getPlagiarismReport().getMatches()) {
                System.out.println("[Server] [PLAGIARISM FLAGGED] " + fp.toLogLine());
            }
        }

        try {
            sendReply(req, Message.builder(Protocol.TYPE_VERDICT)
                    .header("submissionid", result.getSubmissionId())
                    .header("problem", problem.getInfo().getId())
                    .header("language", normalizedLang)
                    .header("verdict", result.getVerdict().name())
                    .header("passed", result.getPassedTests())
                    .header("total", result.getTotalTests())
                    .header("timems", result.getTimeMs())
                    .header("details", result.getDetails())
                    .body(result.getDiagnostics()));
        } catch (IOException e) {
            System.out.println("[Server] Client #" + clientId + " (" + username
                    + ") disconnected before receiving verdict for " + result.getSubmissionId());
            throw e;
        }

        contestManager.recordVerdict(contestCtx, username, problem.getInfo().getId(), result.getVerdict());
    }

    private void sendReply(Message req, Message.Builder builder) throws IOException {
        String reqId = req.getHeader("reqid");
        if (reqId != null && !reqId.isEmpty()) {
            builder.header("reqid", reqId);
        }
        send(builder.build());
    }

    private void sendError(Message req, String message) throws IOException {
        sendReply(req, Message.builder(Protocol.TYPE_ERROR)
                .header("message", message));
    }
}
