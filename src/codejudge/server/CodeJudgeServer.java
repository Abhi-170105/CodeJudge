package codejudge.server;

import codejudge.common.ProblemInfo;
import codejudge.common.Protocol;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multithreaded TCP server for CodeJudge (one thread per connected client).
 */
public final class CodeJudgeServer {
    private final int port;
    private final ProblemRepository problemRepository;
    private final SubmissionJudge submissionJudge;
    private final Set<ClientHandler> activeClients = ConcurrentHashMap.newKeySet();
    private final AtomicLong clientCounter = new AtomicLong(1);
    private volatile ServerSocket serverSocket;

    public CodeJudgeServer(int port, Path problemsDir, Path submissionsDir) throws IOException {
        this.port = port;
        this.problemRepository = ProblemRepository.load(problemsDir);
        this.submissionJudge = new SubmissionJudge(submissionsDir);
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

            while (!ss.isClosed()) {
                try {
                    Socket socket = ss.accept();
                    long clientId = clientCounter.getAndIncrement();
                    ClientHandler handler = new ClientHandler(
                            clientId,
                            socket,
                            problemRepository,
                            submissionJudge,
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

    public void stop() {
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
            server.start();
        } catch (IOException e) {
            System.err.println("Failed to start CodeJudge Server: " + e.getMessage());
            System.exit(1);
        }
    }
}
