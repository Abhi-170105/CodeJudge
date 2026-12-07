package codejudge.client;

import codejudge.common.Message;
import codejudge.common.MessageCodec;
import codejudge.common.Protocol;
import codejudge.common.Verdict;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Interactive console client for CodeJudge with remote LAN support, a background server listener
 * thread, and graceful edge-case handling.
 */
public final class CodeJudgeClient {
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final long REQUEST_TIMEOUT_SECONDS = 60L;

    private final String host;
    private final int port;
    private final Object consoleLock = new Object();
    private final ConcurrentHashMap<String, CompletableFuture<Message>> pendingRequests =
            new ConcurrentHashMap<>();
    private final AtomicLong reqSequence = new AtomicLong(1);

    private volatile Socket activeSocket;
    private volatile boolean closing = false;
    private volatile boolean serverShutDown = false;
    private volatile boolean awaitingMenuInput = false;
    private volatile String contestSummary = "NOT_STARTED";

    public CodeJudgeClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public void run() {
        try (Socket socket = new Socket();
             Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8)) {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            this.activeSocket = socket;

            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            Thread listenerThread = new Thread(() -> listenLoop(in), "server-listener");
            listenerThread.setDaemon(true);
            listenerThread.start();

            synchronized (consoleLock) {
                System.out.println("Connected to CodeJudge server at " + host + ":" + port);
            }

            String username = loginFlow(scanner, out);
            if (username == null) {
                return;
            }

            boolean running = true;
            while (running && !serverShutDown) {
                printMenu(username);
                awaitingMenuInput = true;
                boolean hasLine = scanner.hasNextLine();
                awaitingMenuInput = false;
                if (serverShutDown) {
                    break;
                }
                if (!hasLine) {
                    sendQuit(out);
                    break;
                }
                String choice = scanner.nextLine().trim();
                if (serverShutDown) {
                    break;
                }
                try {
                    switch (choice) {
                        case "1":
                            listProblems(out);
                            break;
                        case "2":
                            viewProblem(scanner, out);
                            break;
                        case "3":
                            submitSolution(scanner, out);
                            break;
                        case "4":
                            viewLeaderboard(out);
                            break;
                        case "5":
                            sendQuit(out);
                            running = false;
                            break;
                        default:
                            synchronized (consoleLock) {
                                System.out.println("Invalid option. Enter 1-5.");
                            }
                            break;
                    }
                } catch (IOException e) {
                    synchronized (consoleLock) {
                        if (!serverShutDown) {
                            System.err.println("Connection lost: " + e.getMessage());
                        }
                    }
                    break;
                }
            }
        } catch (IOException e) {
            synchronized (consoleLock) {
                if (!serverShutDown) {
                    System.err.println("Connection error (" + host + ":" + port + "): " + e.getMessage());
                }
            }
        }
    }

    private void listenLoop(InputStream in) {
        String failureReason = "Connection closed";
        try {
            while (!closing) {
                Message msg = MessageCodec.readMessage(in);
                if (msg == null) {
                    break;
                }
                if (Protocol.TYPE_SERVER_SHUTDOWN.equals(msg.getType())) {
                    handlePushMessage(msg);
                    failureReason = msg.getHeaderOrDefault("message", "Server shut down");
                    break;
                }
                String reqId = msg.getHeader("reqid");
                if (reqId != null && !reqId.isEmpty()) {
                    CompletableFuture<Message> future = pendingRequests.remove(reqId);
                    if (future != null) {
                        future.complete(msg);
                        continue;
                    }
                }
                handlePushMessage(msg);
            }
        } catch (IOException e) {
            failureReason = "Disconnected from server: " + e.getMessage();
            if (!closing && !serverShutDown) {
                synchronized (consoleLock) {
                    if (awaitingMenuInput) {
                        System.out.println();
                    }
                    System.err.println("[" + failureReason + "]");
                }
            }
        } finally {
            IOException closedErr = new IOException(failureReason);
            for (Map.Entry<String, CompletableFuture<Message>> entry : pendingRequests.entrySet()) {
                if (pendingRequests.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().completeExceptionally(closedErr);
                }
            }
        }
    }

    private void handlePushMessage(Message msg) {
        String type = msg.getType();
        synchronized (consoleLock) {
            if (awaitingMenuInput) {
                System.out.println();
            }
            switch (type) {
                case Protocol.TYPE_TIMER: {
                    long remSec = parseLongOrZero(msg.getHeader("remainingsec"));
                    boolean frozen = Boolean.parseBoolean(msg.getHeaderOrDefault("frozen", "false"));
                    String status = msg.getHeaderOrDefault("status", "RUNNING");
                    String formattedTime = formatSeconds(remSec);
                    contestSummary = status + " (" + formattedTime + " left)";
                    System.out.println("[TIMER] Contest #" + msg.getHeaderOrDefault("contestid", "?")
                            + " | Remaining: " + formattedTime
                            + " | Status: " + status
                            + (frozen ? " [LEADERBOARD FROZEN]" : ""));
                    break;
                }
                case Protocol.TYPE_LEADERBOARD: {
                    System.out.println();
                    printLeaderboardBlock("[LIVE LEADERBOARD]", msg);
                    break;
                }
                case Protocol.TYPE_CONTEST_END: {
                    contestSummary = "ENDED";
                    System.out.println();
                    System.out.println("================================================================");
                    System.out.println("[CONTEST ENDED] Contest #" + msg.getHeaderOrDefault("contestid", "?")
                            + " (" + msg.getHeaderOrDefault("reason", "ENDED") + ") - Final Standings");
                    System.out.println("================================================================");
                    printLeaderboardTable(msg.getBody());
                    System.out.println("================================================================");
                    break;
                }
                case Protocol.TYPE_SERVER_SHUTDOWN: {
                    serverShutDown = true;
                    closing = true;
                    System.out.println();
                    System.out.println("[SERVER SHUTDOWN] "
                            + msg.getHeaderOrDefault("message", "Server is shutting down."));
                    Socket s = activeSocket;
                    if (s != null) {
                        try {
                            s.close();
                        } catch (IOException ignored) {
                        }
                    }
                    return;
                }
                default:
                    System.out.println("[SERVER " + type + "] " + msg.getHeaderOrDefault("message", msg.getBody()));
                    break;
            }
            if (awaitingMenuInput) {
                System.out.print("Select option: ");
                System.out.flush();
            }
        }
    }

    private Message sendRequest(OutputStream out, Message.Builder builder) throws IOException {
        String reqId = Long.toString(reqSequence.getAndIncrement());
        Message request = builder.header("reqid", reqId).build();
        CompletableFuture<Message> future = new CompletableFuture<>();
        pendingRequests.put(reqId, future);
        try {
            MessageCodec.writeMessage(out, request);
            return future.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for response", e);
        } catch (TimeoutException e) {
            throw new IOException("Timed out waiting for server response to " + request.getType(), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("Request failed: " + cause.getMessage(), cause);
        } finally {
            pendingRequests.remove(reqId, future);
        }
    }

    private String loginFlow(Scanner scanner, OutputStream out) throws IOException {
        while (!serverShutDown) {
            synchronized (consoleLock) {
                System.out.print("Enter username: ");
                System.out.flush();
            }
            if (!scanner.hasNextLine() || serverShutDown) {
                return null;
            }
            String username = scanner.nextLine().trim();
            if (username.isEmpty()) {
                synchronized (consoleLock) {
                    System.out.println("Username cannot be empty.");
                }
                continue;
            }
            Message reply = sendRequest(out, Message.builder(Protocol.TYPE_LOGIN)
                    .header("username", username));

            if (Protocol.TYPE_OK.equals(reply.getType())) {
                String acceptedUser = reply.getHeaderOrDefault("username", username);
                synchronized (consoleLock) {
                    System.out.println(reply.getHeaderOrDefault("message", "Logged in."));
                }
                return acceptedUser;
            }
            synchronized (consoleLock) {
                System.out.println("Login failed: " + reply.getHeaderOrDefault("message", "Unknown error"));
            }
        }
        return null;
    }

    private void printMenu(String username) {
        synchronized (consoleLock) {
            System.out.println();
            System.out.println("=== CodeJudge Client ===");
            System.out.println("User: " + username + " | Contest: " + contestSummary);
            System.out.println("1. List problems");
            System.out.println("2. View problem statement");
            System.out.println("3. Submit solution (C or Java)");
            System.out.println("4. View leaderboard");
            System.out.println("5. Exit");
            System.out.print("Select option: ");
            System.out.flush();
        }
    }

    private void listProblems(OutputStream out) throws IOException {
        Message reply = sendRequest(out, Message.builder(Protocol.TYPE_LIST_PROBLEMS));
        synchronized (consoleLock) {
            if (Protocol.TYPE_ERROR.equals(reply.getType())) {
                System.out.println("Error: " + reply.getHeaderOrDefault("message", "Unknown error"));
                return;
            }
            String body = reply.getBody();
            if (body.isEmpty()) {
                System.out.println("No problems available.");
                return;
            }
            System.out.println();
            System.out.println("Available Problems:");
            System.out.printf("%-8s %-26s %-12s %-12s %-8s%n", "ID", "Title", "Time Limit", "Mem Limit", "Tests");
            System.out.println("----------------------------------------------------------------------");
            for (String line : body.split("\n")) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                String[] parts = line.split("\t", -1);
                String id = parts.length > 0 ? parts[0] : "?";
                String title = parts.length > 1 ? parts[1] : "";
                String timeMs = parts.length > 2 ? parts[2] + " ms" : "";
                String tests = parts.length > 3 ? parts[3] : "";
                String memMb = parts.length > 4 ? parts[4] + " MB" : Protocol.DEFAULT_MEMORY_LIMIT_MB + " MB";
                System.out.printf("%-8s %-26s %-12s %-12s %-8s%n", id, title, timeMs, memMb, tests);
            }
        }
    }

    private void viewProblem(Scanner scanner, OutputStream out) throws IOException {
        synchronized (consoleLock) {
            System.out.print("Problem ID: ");
            System.out.flush();
        }
        if (!scanner.hasNextLine() || serverShutDown) {
            return;
        }
        String problemId = scanner.nextLine().trim();
        if (problemId.isEmpty()) {
            synchronized (consoleLock) {
                System.out.println("Cancelled: problem ID cannot be empty.");
            }
            return;
        }
        Message reply = sendRequest(out, Message.builder(Protocol.TYPE_GET_PROBLEM)
                .header("problem", problemId));

        synchronized (consoleLock) {
            if (Protocol.TYPE_ERROR.equals(reply.getType())) {
                System.out.println("Error: " + reply.getHeaderOrDefault("message", "Unknown error"));
                return;
            }
            System.out.println();
            System.out.println("----------------------------------------------------------------------");
            System.out.println("[" + reply.getHeader("id") + "] " + reply.getHeader("title")
                    + " | Time: " + reply.getHeader("timelimitms") + " ms"
                    + " | Memory: " + reply.getHeaderOrDefault("memorylimitmb",
                            Long.toString(Protocol.DEFAULT_MEMORY_LIMIT_MB)) + " MB"
                    + " | Tests: " + reply.getHeader("tests"));
            System.out.println("----------------------------------------------------------------------");
            System.out.println(reply.getBody());
            System.out.println("----------------------------------------------------------------------");
        }
    }

    private void submitSolution(Scanner scanner, OutputStream out) throws IOException {
        synchronized (consoleLock) {
            System.out.print("Problem ID: ");
            System.out.flush();
        }
        if (!scanner.hasNextLine() || serverShutDown) {
            return;
        }
        String problemId = scanner.nextLine().trim();
        if (problemId.isEmpty()) {
            synchronized (consoleLock) {
                System.out.println("Cancelled: problem ID cannot be empty.");
            }
            return;
        }

        synchronized (consoleLock) {
            System.out.print("Source file path (.c or .java): ");
            System.out.flush();
        }
        if (!scanner.hasNextLine() || serverShutDown) {
            return;
        }
        String rawPath = stripQuotes(scanner.nextLine().trim());
        if (rawPath.isEmpty()) {
            synchronized (consoleLock) {
                System.out.println("Cancelled: empty file path.");
            }
            return;
        }

        Path filePath = Path.of(rawPath);
        if (!Files.isRegularFile(filePath)) {
            synchronized (consoleLock) {
                System.out.println("File not found: " + filePath.toAbsolutePath());
            }
            return;
        }

        long fileSize = Files.size(filePath);
        if (fileSize == 0L) {
            synchronized (consoleLock) {
                System.out.println("Submission rejected: source file is empty.");
            }
            return;
        }
        if (fileSize > Protocol.MAX_SUBMISSION_BYTES) {
            synchronized (consoleLock) {
                System.out.println("Submission rejected: file size (" + fileSize
                        + " bytes) exceeds 64 KB limit (" + Protocol.MAX_SUBMISSION_BYTES + " bytes).");
            }
            return;
        }

        String fileName = filePath.getFileName().toString();
        String detectedLang = detectLanguage(fileName);
        synchronized (consoleLock) {
            if (detectedLang != null) {
                System.out.print("Language (c/java) [" + detectedLang + "]: ");
            } else {
                System.out.print("Language (c/java): ");
            }
            System.out.flush();
        }
        if (!scanner.hasNextLine() || serverShutDown) {
            return;
        }
        String langInput = scanner.nextLine().trim().toLowerCase(Locale.ROOT);
        String language = langInput.isEmpty() && detectedLang != null ? detectedLang : langInput;
        if (!"c".equals(language) && !"java".equals(language)) {
            synchronized (consoleLock) {
                System.out.println("Unsupported language '" + language + "'. Use 'c' or 'java'.");
            }
            return;
        }

        String sourceCode = Files.readString(filePath, StandardCharsets.UTF_8);
        if (sourceCode.trim().isEmpty()) {
            synchronized (consoleLock) {
                System.out.println("Submission rejected: source file is empty.");
            }
            return;
        }
        int utf8Bytes = sourceCode.getBytes(StandardCharsets.UTF_8).length;
        if (utf8Bytes > Protocol.MAX_SUBMISSION_BYTES) {
            synchronized (consoleLock) {
                System.out.println("Submission rejected: source exceeds 64 KB limit ("
                        + utf8Bytes + " > " + Protocol.MAX_SUBMISSION_BYTES + " bytes).");
            }
            return;
        }

        synchronized (consoleLock) {
            System.out.println("Submitting " + fileName + " (" + language + ") to problem " + problemId + "...");
        }

        Message reply = sendRequest(out, Message.builder(Protocol.TYPE_SUBMIT)
                .header("problem", problemId)
                .header("language", language)
                .header("filename", fileName)
                .body(sourceCode));

        synchronized (consoleLock) {
            if (Protocol.TYPE_ERROR.equals(reply.getType())) {
                System.out.println("Submission error: " + reply.getHeaderOrDefault("message", "Unknown error"));
                return;
            }

            String verdictCode = reply.getHeaderOrDefault("verdict", "?");
            String verdictDesc = verdictCode;
            try {
                verdictDesc = Verdict.valueOf(verdictCode).getDescription();
            } catch (IllegalArgumentException ignored) {
            }

            System.out.println();
            System.out.println("=== Evaluation Result ===");
            System.out.println("Submission ID : " + reply.getHeaderOrDefault("submissionid", "-"));
            System.out.println("Problem       : " + reply.getHeaderOrDefault("problem", "-"));
            System.out.println("Language      : " + reply.getHeaderOrDefault("language", "-"));
            System.out.println("Verdict       : " + verdictCode + " (" + verdictDesc + ")");
            System.out.println("Tests Passed  : " + reply.getHeaderOrDefault("passed", "0")
                    + "/" + reply.getHeaderOrDefault("total", "0"));
            System.out.println("Max Time      : " + reply.getHeaderOrDefault("timems", "0") + " ms");
            System.out.println("Details       : " + reply.getHeaderOrDefault("details", ""));
            if (!reply.getBody().isEmpty()) {
                System.out.println("--- Compiler / Runtime Diagnostics ---");
                System.out.println(reply.getBody().trim());
            }
        }
    }

    private void viewLeaderboard(OutputStream out) throws IOException {
        Message reply = sendRequest(out, Message.builder(Protocol.TYPE_GET_LEADERBOARD));
        synchronized (consoleLock) {
            if (Protocol.TYPE_ERROR.equals(reply.getType())) {
                System.out.println("Error: " + reply.getHeaderOrDefault("message", "Unknown error"));
                return;
            }
            System.out.println();
            printLeaderboardBlock("=== Leaderboard ===", reply);
        }
    }

    private void printLeaderboardBlock(String heading, Message msg) {
        String status = msg.getHeaderOrDefault("status", "UNKNOWN");
        boolean frozen = Boolean.parseBoolean(msg.getHeaderOrDefault("frozen", "false"));
        long remSec = parseLongOrZero(msg.getHeader("remainingsec"));

        if ("RUNNING".equals(status) || "FROZEN".equals(status)) {
            contestSummary = status + " (" + formatSeconds(remSec) + " left)";
        } else {
            contestSummary = status;
        }

        if ("NOT_STARTED".equals(status)) {
            System.out.println(heading + " Contest has not started yet.");
            return;
        }

        StringBuilder title = new StringBuilder();
        title.append(heading)
                .append(" Contest #").append(msg.getHeaderOrDefault("contestid", "?"))
                .append(" | Status: ").append(status);
        if ("RUNNING".equals(status) || "FROZEN".equals(status)) {
            title.append(" | Remaining: ").append(formatSeconds(remSec));
        }
        if (frozen) {
            title.append(" [FROZEN: showing your own new results only]");
        }
        System.out.println(title);
        printLeaderboardTable(msg.getBody());
    }

    private static void printLeaderboardTable(String body) {
        if (body == null || body.trim().isEmpty()) {
            System.out.println("(No contest submissions recorded yet)");
            return;
        }
        System.out.printf("%-6s %-18s %-8s %-12s %s%n", "Rank", "User", "Solved", "Penalty(m)", "Problems");
        System.out.println("----------------------------------------------------------------------");
        for (String line : body.split("\n")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            String rank = parts.length > 0 ? parts[0] : "-";
            String user = parts.length > 1 ? parts[1] : "-";
            String solved = parts.length > 2 ? parts[2] : "0";
            String penalty = parts.length > 3 ? parts[3] : "0";
            String problems = parts.length > 4 ? parts[4] : "-";
            System.out.printf("%-6s %-18s %-8s %-12s %s%n", rank, user, solved, penalty, problems);
        }
    }

    private void sendQuit(OutputStream out) {
        closing = true;
        try {
            Message reply = sendRequest(out, Message.builder(Protocol.TYPE_QUIT));
            synchronized (consoleLock) {
                System.out.println(reply.getHeaderOrDefault("message", "Disconnected."));
            }
        } catch (IOException ignored) {
        }
    }

    private static long parseLongOrZero(String value) {
        if (value == null || value.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String formatSeconds(long totalSeconds) {
        long clamped = Math.max(0L, totalSeconds);
        long hours = clamped / 3600L;
        long mins = (clamped % 3600L) / 60L;
        long secs = clamped % 60L;
        if (hours > 0) {
            return String.format("%02d:%02d:%02d", hours, mins, secs);
        }
        return String.format("%02d:%02d", mins, secs);
    }

    private static String detectLanguage(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".c")) {
            return "c";
        }
        if (lower.endsWith(".java")) {
            return "java";
        }
        return null;
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2) {
            if ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'"))) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    public static void main(String[] args) {
        String host = "localhost";
        int port = Protocol.DEFAULT_PORT;

        if (args.length >= 1 && !args[0].isBlank()) {
            host = args[0].trim();
        }
        if (args.length >= 2) {
            try {
                port = Integer.parseInt(args[1]);
                if (port < 1 || port > 65535) {
                    System.err.println("Port out of range (1-65535): " + port);
                    System.exit(1);
                }
            } catch (NumberFormatException e) {
                System.err.println("Invalid port: " + args[1]);
                System.exit(1);
            }
        }

        new CodeJudgeClient(host, port).run();
    }
}
