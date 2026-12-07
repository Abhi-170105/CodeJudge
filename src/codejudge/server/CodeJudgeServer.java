package codejudge.server;

import codejudge.common.ProblemInfo;
import codejudge.common.Protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Multithreaded TCP server for CodeJudge (one thread per connected client + admin console thread).
 */
public final class CodeJudgeServer {
    private final int port;
    private final ProblemRepository problemRepository;
    private final PlagiarismDetector plagiarismDetector;
    private final SubmissionJudge submissionJudge;
    private final Set<ClientHandler> activeClients = ConcurrentHashMap.newKeySet();
    private final ContestManager contestManager;
    private final AtomicLong clientCounter = new AtomicLong(1);
    private volatile ServerSocket serverSocket;

    public CodeJudgeServer(int port, Path problemsDir, Path submissionsDir) throws IOException {
        this(
                port,
                problemsDir,
                submissionsDir,
                Path.of("logs", "plagiarism.log"),
                Protocol.DEFAULT_TIMER_INTERVAL_MS,
                Protocol.DEFAULT_FREEZE_WINDOW_MS,
                System::currentTimeMillis
        );
    }

    public CodeJudgeServer(
            int port,
            Path problemsDir,
            Path submissionsDir,
            long timerIntervalMs,
            long freezeWindowMs,
            LongSupplier clockMs
    ) throws IOException {
        this(
                port,
                problemsDir,
                submissionsDir,
                Path.of("logs", "plagiarism.log"),
                timerIntervalMs,
                freezeWindowMs,
                clockMs
        );
    }

    public CodeJudgeServer(
            int port,
            Path problemsDir,
            Path submissionsDir,
            Path plagiarismLogFile,
            long timerIntervalMs,
            long freezeWindowMs,
            LongSupplier clockMs
    ) throws IOException {
        this.port = port;
        this.problemRepository = ProblemRepository.load(problemsDir);
        this.plagiarismDetector = new PlagiarismDetector(plagiarismLogFile);
        this.submissionJudge = new SubmissionJudge(submissionsDir, plagiarismDetector);
        this.contestManager = new ContestManager(activeClients, timerIntervalMs, freezeWindowMs, clockMs);
    }

    public ContestManager getContestManager() {
        return contestManager;
    }

    public PlagiarismDetector getPlagiarismDetector() {
        return plagiarismDetector;
    }

    public int getLocalPort() {
        ServerSocket ss = this.serverSocket;
        return ss != null ? ss.getLocalPort() : port;
    }

    public void start() throws IOException {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
            this.serverSocket = ss;
            System.out.println("CodeJudge Server listening on port " + ss.getLocalPort());
            System.out.println("Loaded " + problemRepository.listProblems().size() + " problem(s):");
            for (ProblemInfo p : problemRepository.listProblems()) {
                System.out.println("  [" + p.getId() + "] " + p.getTitle()
                        + " (tests=" + p.getTestCount() + ", timeLimit=" + p.getTimeLimitMs() + "ms)");
            }
            System.out.println("Admin commands: start <minutes> | status | stop | plagiarism | help");

            while (!ss.isClosed()) {
                try {
                    Socket socket = ss.accept();
                    long clientId = clientCounter.getAndIncrement();
                    ClientHandler handler = new ClientHandler(
                            clientId,
                            socket,
                            problemRepository,
                            submissionJudge,
                            contestManager,
                            activeClients
                    );
                    activeClients.add(handler);
                    Thread t = new Thread(handler, "client-" + clientId);
                    t.start();
                } catch (IOException e) {
                    if (ss.isClosed()) {
                        break;
                    }
                    System.err.println("[Server] Error accepting client: " + e.getMessage());
                }
            }
        }
    }

    public Thread startAdminConsole(InputStream in, PrintStream out) {
        Thread adminThread = new Thread(() -> runAdminConsole(in, out), "admin-console");
        adminThread.setDaemon(true);
        adminThread.start();
        return adminThread;
    }

    void runAdminConsole(InputStream in, PrintStream out) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                handleAdminCommand(trimmed, out);
            }
        } catch (IOException e) {
            System.err.println("[Admin] Console reader stopped: " + e.getMessage());
        }
    }

    public void handleAdminCommand(String line, PrintStream out) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) {
            return;
        }
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        switch (cmd) {
            case "start":
                if (parts.length != 2) {
                    out.println("[Admin] Usage: start <minutes>");
                    return;
                }
                try {
                    double minutes = Double.parseDouble(parts[1]);
                    out.println("[Admin] " + contestManager.startContest(minutes));
                } catch (NumberFormatException e) {
                    out.println("[Admin] Invalid duration '" + parts[1] + "'. Usage: start <minutes>");
                }
                break;
            case "status":
                out.println("[Admin] " + contestManager.getStatusReport());
                break;
            case "stop":
                out.println("[Admin] " + contestManager.stopContest());
                break;
            case "plagiarism":
                out.println("[Admin] " + plagiarismDetector.formatFlaggedPairsReport());
                break;
            case "help":
                out.println("[Admin] Commands: start <minutes> | status | stop | plagiarism | help");
                break;
            default:
                out.println("[Admin] Unknown command '" + cmd
                        + "'. Commands: start <minutes> | status | stop | plagiarism | help");
                break;
        }
    }

    public void stop() {
        contestManager.shutdown();
        ServerSocket ss = this.serverSocket;
        if (ss != null && !ss.isClosed()) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        for (ClientHandler client : activeClients) {
            client.closeQuietly();
        }
    }

    public static void main(String[] args) {
        int port = Protocol.DEFAULT_PORT;
        Path problemsDir = Path.of("problems");
        Path submissionsDir = Path.of("submissions");

        if (args.length >= 1) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                System.err.println("Invalid port: " + args[0]);
                System.exit(1);
            }
        }
        if (args.length >= 2) {
            problemsDir = Path.of(args[1]);
        }

        try {
            CodeJudgeServer server = new CodeJudgeServer(port, problemsDir, submissionsDir);
            Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "server-shutdown"));
            server.startAdminConsole(System.in, System.out);
            server.start();
        } catch (IOException e) {
            System.err.println("Failed to start CodeJudge Server: " + e.getMessage());
            System.exit(1);
        }
    }
}
