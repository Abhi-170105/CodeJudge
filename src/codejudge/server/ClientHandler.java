package codejudge.server;

import codejudge.common.Message;
import codejudge.common.MessageCodec;
import codejudge.common.ProblemInfo;
import codejudge.common.Protocol;
import codejudge.server.ProblemRepository.LoadedProblem;
import codejudge.server.SubmissionJudge.JudgeResult;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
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
    private final Set<ClientHandler> activeClients;
    private final OutputStream out;
    private final InputStream in;

    private volatile String username;

    public ClientHandler(
            long clientId,
            Socket socket,
            ProblemRepository problemRepository,
            SubmissionJudge submissionJudge,
            Set<ClientHandler> activeClients
    ) throws IOException {
        this.clientId = clientId;
        this.socket = socket;
        this.problemRepository = problemRepository;
        this.submissionJudge = submissionJudge;
        this.activeClients = activeClients;
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream());
    }

    public void send(Message message) throws IOException {
        MessageCodec.writeMessage(out, message);
    }

    public String getUsername() {
        return username;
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
                handleListProblems();
                return true;
            case Protocol.TYPE_GET_PROBLEM:
                handleGetProblem(req);
                return true;
            case Protocol.TYPE_SUBMIT:
                handleSubmit(req);
                return true;
            case Protocol.TYPE_QUIT:
                send(Message.builder(Protocol.TYPE_OK)
                        .header("message", "Goodbye")
                        .build());
                return false;
            default:
                sendError("Unknown command: " + type);
                return true;
        }
    }

    private void handleLogin(Message req) throws IOException {
        String candidate = req.getHeader("username");
        if (candidate == null || !USERNAME_PATTERN.matcher(candidate).matches()) {
            sendError("Invalid username. Use 1-32 characters from [A-Za-z0-9_.-]");
            return;
        }
        this.username = candidate;
        System.out.println("[Server] Client #" + clientId + " logged in as '" + candidate + "'");
        send(Message.builder(Protocol.TYPE_OK)
                .header("username", candidate)
                .header("message", "Logged in as " + candidate)
                .build());
    }

    private void handleListProblems() throws IOException {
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
                    .append(p.getTestCount());
        }
        send(Message.builder(Protocol.TYPE_PROBLEMS)
                .header("count", list.size())
                .body(body.toString())
                .build());
    }

    private void handleGetProblem(Message req) throws IOException {
        String problemId = req.getHeader("problem");
        if (problemId == null || problemId.isEmpty()) {
            sendError("Missing required header: problem");
            return;
        }
        Optional<LoadedProblem> found = problemRepository.findProblem(problemId);
        if (found.isEmpty()) {
            sendError("Problem not found: " + problemId);
            return;
        }
        ProblemInfo info = found.get().getInfo();
        send(Message.builder(Protocol.TYPE_PROBLEM_DETAIL)
                .header("id", info.getId())
                .header("title", info.getTitle())
                .header("timelimitms", info.getTimeLimitMs())
                .header("tests", info.getTestCount())
                .body(info.getStatement())
                .build());
    }

    private void handleSubmit(Message req) throws IOException {
        if (this.username == null) {
            sendError("Not logged in. Send LOGIN first.");
            return;
        }

        String problemId = req.getHeader("problem");
        String language = req.getHeader("language");
        String filename = req.getHeaderOrDefault("filename", "");
        String sourceCode = req.getBody();

        if (problemId == null || problemId.isEmpty()) {
            sendError("Missing required header: problem");
            return;
        }
        Optional<LoadedProblem> problemOpt = problemRepository.findProblem(problemId);
        if (problemOpt.isEmpty()) {
            sendError("Problem not found: " + problemId);
            return;
        }

        if (language == null || language.isEmpty()) {
            sendError("Missing required header: language (supported: c, java)");
            return;
        }
        String normalizedLang = language.trim().toLowerCase(Locale.ROOT);
        if (!"c".equals(normalizedLang) && !"java".equals(normalizedLang)) {
            sendError("Unsupported language '" + language + "'. Supported: c, java");
            return;
        }

        if (sourceCode == null || sourceCode.trim().isEmpty()) {
            sendError("Submission source code is empty");
            return;
        }

        LoadedProblem problem = problemOpt.get();
        System.out.println("[Server] Evaluating submission from '" + username
                + "' for problem " + problem.getInfo().getId() + " (" + normalizedLang + ")");

        JudgeResult result = submissionJudge.evaluate(username, problem, normalizedLang, filename, sourceCode);

        System.out.println("[Server] Submission " + result.getSubmissionId()
                + " (" + username + ", problem " + problem.getInfo().getId() + "): "
                + result.getVerdict() + " - " + result.getDetails());

        send(Message.builder(Protocol.TYPE_VERDICT)
                .header("submissionid", result.getSubmissionId())
                .header("problem", problem.getInfo().getId())
                .header("language", normalizedLang)
                .header("verdict", result.getVerdict().name())
                .header("passed", result.getPassedTests())
                .header("total", result.getTotalTests())
                .header("timems", result.getTimeMs())
                .header("details", result.getDetails())
                .body(result.getDiagnostics())
                .build());
    }

    private void sendError(String message) throws IOException {
        send(Message.builder(Protocol.TYPE_ERROR)
                .header("message", message)
                .build());
    }
}
