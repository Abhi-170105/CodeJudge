package codejudge.server;

import codejudge.common.Message;
import codejudge.common.ProblemInfo;
import codejudge.common.Protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final AtomicBoolean stopped = new AtomicBoolean(false);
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

    public static List<String> detectLanIpAddresses() {
        List<String> siteLocal = new ArrayList<>();
        List<String> otherIpv4 = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address
                            && !addr.isLoopbackAddress()
                            && !addr.isLinkLocalAddress()) {
                        String hostAddr = addr.getHostAddress();
                        if (addr.isSiteLocalAddress()) {
                            siteLocal.add(hostAddr);
                        } else {
                            otherIpv4.add(hostAddr);
                        }
                    }
                }
            }
        } catch (SocketException ignored) {
        }
        List<String> result = new ArrayList<>(siteLocal);
        result.addAll(otherIpv4);
        return result;
    }

    public void start() throws IOException {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
            this.serverSocket = ss;
            int boundPort = ss.getLocalPort();
            System.out.println("CodeJudge Server listening on port " + boundPort);

            List<String> lanIps = detectLanIpAddresses();
            if (lanIps.isEmpty()) {
                System.out.println("LAN IP(s): none detected (connect locally via localhost " + boundPort + ")");
            } else {
                System.out.println("LAN IP(s): " + String.join(", ", lanIps));
                System.out.println("Remote client command: java -cp out codejudge.client.CodeJudgeClient "
                        + lanIps.get(0) + " " + boundPort);
            }

            System.out.println("Loaded " + problemRepository.listProblems().size() + " problem(s):");
            for (ProblemInfo p : problemRepository.listProblems()) {
                System.out.println("  [" + p.getId() + "] " + p.getTitle()
                        + " (tests=" + p.getTestCount()
                        + ", timeLimit=" + p.getTimeLimitMs() + "ms"
                        + ", memLimit=" + p.getMemoryLimitMb() + "MB)");
            }
            System.out.println("Admin commands: start <minutes> | status | stop | plagiarism | shutdown | help");

            while (!ss.isClosed() && !stopped.get()) {
                try {
                    Socket socket = ss.accept();
                    if (stopped.get()) {
                        socket.close();
                        break;
                    }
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
                    if (ss.isClosed() || stopped.get()) {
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
            while (!stopped.get() && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                handleAdminCommand(trimmed, out);
            }
        } catch (IOException e) {
            if (!stopped.get()) {
                System.err.println("[Admin] Console reader stopped: " + e.getMessage());
            }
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
            case "shutdown":
            case "exit":
                out.println("[Admin] Shutting down CodeJudge server...");
                stop();
                break;
            case "help":
                out.println("[Admin] Commands: start <minutes> | status | stop | plagiarism | shutdown | help");
                break;
            default:
                out.println("[Admin] Unknown command '" + cmd
                        + "'. Commands: start <minutes> | status | stop | plagiarism | shutdown | help");
                break;
        }
    }

    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        contestManager.shutdown();

        Message shutdownMsg = Message.builder(Protocol.TYPE_SERVER_SHUTDOWN)
                .header("push", "true")
                .header("message", "Server is shutting down.")
                .build();
        for (ClientHandler client : activeClients) {
            try {
                client.send(shutdownMsg);
            } catch (IOException ignored) {
            }
            client.closeQuietly();
        }
        activeClients.clear();

        ServerSocket ss = this.serverSocket;
        if (ss != null && !ss.isClosed()) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
    }

    public static void main(String[] args) {
        int port = Protocol.DEFAULT_PORT;
        Path problemsDir = Path.of("problems");
        Path submissionsDir = Path.of("submissions");

        if (args.length >= 1) {
            try {
                port = Integer.parseInt(args[0]);
                if (port < 1 || port > 65535) {
                    System.err.println("Port out of range (1-65535): " + port);
                    System.exit(1);
                }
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
