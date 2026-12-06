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
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Scanner;

/**
 * Interactive console client for CodeJudge (Stage 1: login, list/view problems, submit solutions).
 */
public final class CodeJudgeClient {
    private final String host;
    private final int port;

    public CodeJudgeClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public void run() {
        try (Socket socket = new Socket(host, port);
             Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            System.out.println("Connected to CodeJudge server at " + host + ":" + port);
            String username = loginFlow(scanner, in, out);
            if (username == null) {
                return;
            }

            boolean running = true;
            while (running) {
                printMenu(username);
                if (!scanner.hasNextLine()) {
                    sendQuit(in, out);
                    break;
                }
                String choice = scanner.nextLine().trim();
                switch (choice) {
                    case "1":
                        listProblems(in, out);
                        break;
                    case "2":
                        viewProblem(scanner, in, out);
                        break;
                    case "3":
                        submitSolution(scanner, in, out);
                        break;
                    case "4":
                        sendQuit(in, out);
                        running = false;
                        break;
                    default:
                        System.out.println("Invalid option. Enter 1-4.");
                        break;
                }
            }
        } catch (IOException e) {
            System.err.println("Connection error: " + e.getMessage());
        }
    }

    private static String loginFlow(Scanner scanner, InputStream in, OutputStream out) throws IOException {
        while (true) {
            System.out.print("Enter username: ");
            if (!scanner.hasNextLine()) {
                return null;
            }
            String username = scanner.nextLine().trim();
            MessageCodec.writeMessage(out, Message.builder(Protocol.TYPE_LOGIN)
                    .header("username", username)
                    .build());

            Message reply = readRequired(in);
            if (Protocol.TYPE_OK.equals(reply.getType())) {
                String acceptedUser = reply.getHeaderOrDefault("username", username);
                System.out.println(reply.getHeaderOrDefault("message", "Logged in."));
                return acceptedUser;
            }
            System.out.println("Login failed: " + reply.getHeaderOrDefault("message", "Unknown error"));
        }
    }

    private static void printMenu(String username) {
        System.out.println();
        System.out.println("=== CodeJudge Client (Stage 1) ===");
        System.out.println("User: " + username);
        System.out.println("1. List problems");
        System.out.println("2. View problem statement");
        System.out.println("3. Submit solution (C or Java)");
        System.out.println("4. Exit");
        System.out.print("Select option: ");
    }

    private static void listProblems(InputStream in, OutputStream out) throws IOException {
        MessageCodec.writeMessage(out, Message.builder(Protocol.TYPE_LIST_PROBLEMS).build());
        Message reply = readRequired(in);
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
        System.out.printf("%-8s %-28s %-14s %-10s%n", "ID", "Title", "Time Limit", "Tests");
        System.out.println("----------------------------------------------------------------");
        for (String line : body.split("\n")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            String id = parts.length > 0 ? parts[0] : "?";
            String title = parts.length > 1 ? parts[1] : "";
            String timeMs = parts.length > 2 ? parts[2] + " ms" : "";
            String tests = parts.length > 3 ? parts[3] : "";
            System.out.printf("%-8s %-28s %-14s %-10s%n", id, title, timeMs, tests);
        }
    }

    private static void viewProblem(Scanner scanner, InputStream in, OutputStream out) throws IOException {
        System.out.print("Problem ID: ");
        if (!scanner.hasNextLine()) {
            return;
        }
        String problemId = scanner.nextLine().trim();
        MessageCodec.writeMessage(out, Message.builder(Protocol.TYPE_GET_PROBLEM)
                .header("problem", problemId)
                .build());

        Message reply = readRequired(in);
        if (Protocol.TYPE_ERROR.equals(reply.getType())) {
            System.out.println("Error: " + reply.getHeaderOrDefault("message", "Unknown error"));
            return;
        }
        System.out.println();
        System.out.println("----------------------------------------------------------------");
        System.out.println("[" + reply.getHeader("id") + "] " + reply.getHeader("title")
                + " | Time Limit: " + reply.getHeader("timelimitms") + " ms"
                + " | Hidden Tests: " + reply.getHeader("tests"));
        System.out.println("----------------------------------------------------------------");
        System.out.println(reply.getBody());
        System.out.println("----------------------------------------------------------------");
    }

    private static void submitSolution(Scanner scanner, InputStream in, OutputStream out) throws IOException {
        System.out.print("Problem ID: ");
        if (!scanner.hasNextLine()) {
            return;
        }
        String problemId = scanner.nextLine().trim();

        System.out.print("Source file path (.c or .java): ");
        if (!scanner.hasNextLine()) {
            return;
        }
        String rawPath = stripQuotes(scanner.nextLine().trim());
        if (rawPath.isEmpty()) {
            System.out.println("Cancelled: empty file path.");
            return;
        }

        Path filePath = Path.of(rawPath);
        if (!Files.isRegularFile(filePath)) {
            System.out.println("File not found: " + filePath.toAbsolutePath());
            return;
        }

        String fileName = filePath.getFileName().toString();
        String detectedLang = detectLanguage(fileName);
        if (detectedLang != null) {
            System.out.print("Language (c/java) [" + detectedLang + "]: ");
        } else {
            System.out.print("Language (c/java): ");
        }
        if (!scanner.hasNextLine()) {
            return;
        }
        String langInput = scanner.nextLine().trim().toLowerCase(Locale.ROOT);
        String language = langInput.isEmpty() && detectedLang != null ? detectedLang : langInput;
        if (!"c".equals(language) && !"java".equals(language)) {
            System.out.println("Unsupported language '" + language + "'. Use 'c' or 'java'.");
            return;
        }

        String sourceCode = Files.readString(filePath, StandardCharsets.UTF_8);
        System.out.println("Submitting " + fileName + " (" + language + ") to problem " + problemId + "...");

        MessageCodec.writeMessage(out, Message.builder(Protocol.TYPE_SUBMIT)
                .header("problem", problemId)
                .header("language", language)
                .header("filename", fileName)
                .body(sourceCode)
                .build());

        Message reply = readRequired(in);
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

    private static void sendQuit(InputStream in, OutputStream out) throws IOException {
        MessageCodec.writeMessage(out, Message.builder(Protocol.TYPE_QUIT).build());
        Message reply = MessageCodec.readMessage(in);
        if (reply != null && Protocol.TYPE_OK.equals(reply.getType())) {
            System.out.println(reply.getHeaderOrDefault("message", "Disconnected."));
        }
    }

    private static Message readRequired(InputStream in) throws IOException {
        Message msg = MessageCodec.readMessage(in);
        if (msg == null) {
            throw new IOException("Server closed connection unexpectedly");
        }
        return msg;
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
            } catch (NumberFormatException e) {
                System.err.println("Invalid port: " + args[1]);
                System.exit(1);
            }
        }

        new CodeJudgeClient(host, port).run();
    }
}
