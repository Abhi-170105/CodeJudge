# CodeJudge

A multithreaded TCP client-server code submission, contest management, and auto-evaluation system built in plain Java (JDK 17+, zero external frameworks).

---

## Overview

CodeJudge enables multiple contestants on localhost or across a LAN to log in, browse problem statements, submit C or Java solutions, receive real-time automated verdicts, and compete on a live ICPC-style leaderboard with contest countdowns, leaderboard freeze, and server-side plagiarism detection.

### Key Capabilities
- **Multithreaded TCP Server**: Dedicated `ClientHandler` thread per connected client over `ServerSocket` / `Socket` using a custom length-prefixed UTF-8 text protocol.
- **Isolated Process Judge**: Compiles C (`gcc`) and Java (`javac`) submissions into isolated `submissions/sub-<n>/` workspaces and executes hidden test cases under `problems/<id>/` with a **2-second time limit** (`TLE`) and **256 MB memory limit** (`-Xmx256m` for Java; `ulimit -v` on POSIX and live RSS monitoring on Windows/Linux for C -> `MLE`).
- **Verdicts**: `AC`, `WA`, `TLE`, `MLE`, `CE`, `RE`.
- **Contest Mode & Live Leaderboard**:
  - Server admin console thread (`start <minutes>`, `status`, `stop`, `plagiarism`, `shutdown`, `help`).
  - `TIMER` countdown broadcast to all logged-in clients every 10 seconds.
  - Live ICPC-style `LEADERBOARD` pushed after every verdict (ranked by solved count, then penalty minutes = elapsed minutes to `AC` + `5` min per wrong attempt before `AC`; `CE` adds no penalty; outside-contest submissions still get judged without affecting standings).
  - Automatic last-5-minute leaderboard freeze (clients see frozen standings plus only their own new results).
  - `CONTEST_END` broadcast with final unfrozen standings on expiration or `stop`.
- **Plagiarism Detection**:
  - Runs automatically after each submission compiles (`CE` skipped).
  - Strips comments/whitespace, replaces identifiers with `ID`, numeric literals with `NUM`, and string/char literals with `STR`, preserving keywords and operators.
  - Compares 5-gram (`k = 5`) fingerprints via Jaccard similarity against previous compiled submissions by other users on the same problem; flags matches `>= 80%` on the server console, in the admin `plagiarism` command, and in `logs/plagiarism.log` (never exposed to students).
- **Hardened & LAN-Ready**:
  - Server prints all detected LAN IPv4 addresses on startup; clients connect via `<serverIP> <port>`.
  - Handles disconnects mid-submit, empty files, files over 64 KB, invalid problem IDs, and broadcasts `SERVER_SHUTDOWN` to all clients before closing.

---

## Architecture Diagram

```text
+----------------------------------+          +----------------------------------+
|     CodeJudgeClient (LAN / Local)|          |     CodeJudgeClient (LAN / Local)|
|  - Main thread (interactive menu)|          |  - Main thread (interactive menu)|
|  - server-listener thread (async)|          |  - server-listener thread (async)|
+----------------+-----------------+          +----------------+-----------------+
                 |                                             |
                 |  TCP Socket (Length-Prefixed UTF-8 Frames)  |
                 +----------------------+----------------------+
                                        |
                                        v
+-------------------------------------------------------------------------------+
|                        CodeJudgeServer (ServerSocket)                         |
|  - Prints LAN IP(s) on startup                                                |
|  - Spawns 1 ClientHandler thread per connection                               |
|  - Runs admin-console thread (start / status / stop / plagiarism / shutdown)  |
+-------+-------------------------------+-------------------------------+-------+
        |                               |                               |
        v                               v                               v
+---------------+             +-------------------+           +-----------------+
| ClientHandler |             |  ContestManager   |           | ProblemRepository|
| (per-client)  |------------>| - contest-timer   |           | problems/<id>/  |
| - LOGIN       |             | - TIMER every 10s |           | - properties    |
| - SUBMIT      |             | - ICPC scoring    |           | - statement.txt |
| - GET_LB      |             | - 5m freeze view  |           | - *.in / *.out  |
+-------+-------+             +---------+---------+           +-----------------+
        |                               |
        v                               v (broadcasts to activeClients)
+-------------------------------------------------------------------------------+
|                              SubmissionJudge                                  |
|  1. Write isolated source in submissions/sub-<n>/ (max 64 KB, strip UTF-8 BOM)|
|  2. Compile: gcc -O2 -std=c11 ... -lm   |   javac -encoding UTF-8 -d . ...    |
|  3. On compile success -> PlagiarismDetector (k=5 Jaccard >= 80% -> log/flag) |
|  4. Run each hidden test in separate Process (2s TLE, 256 MB -Xmx/RSS MLE)    |
+-------------------------------------------------------------------------------+
```

---

## Project Structure

```text
CodeJudge/
├── build.bat                         # Windows build script (compiles src/ -> out/)
├── run-server.bat                    # Windows server launcher
├── run-client.bat                    # Windows client launcher
├── problems/
│   ├── 1/                            # Problem 1: Sum of Array (5 hidden tests)
│   ├── 2/                            # Problem 2: Balanced Brackets (5 hidden tests)
│   └── 3/                            # Problem 3: Reverse Words (5 hidden tests)
├── samples/
│   └── plagiarism/                   # Problem 1 samples: Original, RenamedCopy, DifferentSolution
├── logs/
│   └── plagiarism.log                # Created automatically on first flagged match
└── src/codejudge/
    ├── common/                       # Message, MessageCodec, Protocol, Verdict, ProblemInfo
    ├── server/                       # CodeJudgeServer, ClientHandler, ContestManager,
    │                                 # ProblemRepository, SubmissionJudge, PlagiarismDetector
    └── client/                       # CodeJudgeClient
```

---

## Prerequisites

- **Java JDK 17+** (`javac` and `java` on `PATH`)
- **GCC** (`gcc` on `PATH`, e.g., MinGW on Windows or `gcc` on Linux/macOS) for C submissions

---

## How to Run

### Option A: Windows Batch Scripts

1. **Build**:
   ```bat
   build.bat
   ```
2. **Start the Server** (Terminal 1):
   ```bat
   run-server.bat
   ```
   Optional custom port/problems folder: `run-server.bat 9090 problems`.
   On startup, the server prints its LAN IP addresses and the exact remote client command.
3. **Start a Client** (Terminal 2, or another machine on the same LAN):
   ```bat
   run-client.bat
   ```
   Or connect to a remote machine:
   ```bat
   run-client.bat <serverIP> <port>
   ```

### Option B: Manual `javac` / `java` Commands

#### Compile

Windows (PowerShell):
```powershell
New-Item -ItemType Directory -Force -Path out | Out-Null
$files = Get-ChildItem -Recurse -Filter *.java src | ForEach-Object { $_.FullName }
javac -encoding UTF-8 -d out $files
```

Linux / macOS:
```bash
mkdir -p out
javac -encoding UTF-8 -d out $(find src -name "*.java")
```

#### Run Server

```bash
java -cp out codejudge.server.CodeJudgeServer [port] [problemsDir]
```
Defaults: `port = 9090`, `problemsDir = problems`.

#### Run Client (Local or Remote Machine)

```bash
java -cp out codejudge.client.CodeJudgeClient <serverIP> <port>
```
Defaults when omitted: `localhost` and `9090`.

### Server Admin Console Commands

Type commands directly into the server terminal:
- `start <minutes>`: Starts a contest for `<minutes>` (e.g., `start 10`, `start 30`, `start 0.5`). Broadcasts `TIMER` every 10 seconds and freezes the leaderboard during the last 5 minutes.
- `status`: Prints contest ID, state (`NOT_STARTED`, `RUNNING`, `FROZEN`, `ENDED`), remaining time, connected client count, and current standings.
- `stop`: Stops an active contest early and broadcasts `CONTEST_END` with final unfrozen standings.
- `plagiarism`: Lists all flagged plagiarism pairs detected so far (also appended to `logs/plagiarism.log`).
- `shutdown` (or `exit`): Broadcasts `SERVER_SHUTDOWN` to all connected clients and stops the server cleanly.
- `help`: Prints available admin commands.

### Client Console Menu

1. `List problems`
2. `View problem statement`
3. `Submit solution (C or Java)` (enforces non-empty file <= 64 KB)
4. `View leaderboard`
5. `Exit`

---

## Sample Problems & Test Files

| ID | Title | Time Limit | Memory Limit | Hidden Tests |
|----|-------|------------|--------------|--------------|
| `1` | Sum of Array | 2000 ms | 256 MB | 5 (`problems/1/1.in` .. `5.in`) |
| `2` | Balanced Brackets | 2000 ms | 256 MB | 5 (`problems/2/1.in` .. `5.in`) |
| `3` | Reverse Words | 2000 ms | 256 MB | 5 (`problems/3/1.in` .. `5.in`) |

### Plagiarism Samples (`samples/plagiarism/`)

Files targeting Problem 1 (`Sum of Array`):
- `samples/plagiarism/Original.java`: Reference `AC` solution.
- `samples/plagiarism/RenamedCopy.java`: Variable/method/class-renamed copy (flags `>= 80%` when submitted by a different user).
- `samples/plagiarism/DifferentSolution.java`: Distinct `AC` solution using a buffered byte parser (does not flag).

---

## Protocol Specification

### Wire Framing

Every message in both directions is length-prefixed over the TCP byte stream:

```text
<utf8ByteLength>\n<utf8PayloadBytes>
```

- `<utf8ByteLength>`: ASCII decimal byte count of `<utf8PayloadBytes>` (`1` .. `16777216`).
- `\n`: Single LF byte (`0x0A`).
- `<utf8PayloadBytes>`: Exact `<utf8ByteLength>` bytes of UTF-8 text.

### Payload Structure

```text
<TYPE>
<header-key-1>: <value-1>
<header-key-2>: <value-2>

<optional UTF-8 body (verbatim)>
```

- Line 1 is the uppercase message `TYPE`.
- Subsequent non-empty lines until the first blank line are `key: value` headers (case-insensitive keys).
- Everything after the single blank separator line is the verbatim `body` (omitted when empty).
- **Request Correlation**: Client requests may include `reqid: <id>`. The server echoes `reqid: <id>` on direct replies so clients can distinguish solicited responses from asynchronous pushes (`push: true`).

### Client -> Server Messages

| Type | Headers | Body | Description |
|------|---------|------|-------------|
| `LOGIN` | `username`, optional `reqid` | - | Authenticates session (`[A-Za-z0-9_.-]{1,32}`) |
| `LIST_PROBLEMS` | optional `reqid` | - | Requests problem catalog |
| `GET_PROBLEM` | `problem`, optional `reqid` | - | Requests full statement and limits for `<id>` |
| `SUBMIT` | `problem`, `language` (`c` \| `java`), optional `filename`, optional `reqid` | Source code (<= 64 KB UTF-8, non-empty) | Submits solution for compilation & judging |
| `GET_LEADERBOARD` | optional `reqid` | - | Requests current leaderboard snapshot |
| `QUIT` | optional `reqid` | - | Cleanly closes client session |

### Server -> Client Messages

#### Direct Replies (echo `reqid` if supplied)

- **`OK`**: `username`, `message`
- **`ERROR`**: `message` (invalid username, unknown problem ID, empty source, > 64 KB submission, unauthenticated request, unsupported language)
- **`PROBLEMS`**: `count`; body contains tab-separated rows `id\ttitle\ttimeLimitMs\ttestCount\tmemoryLimitMb`
- **`PROBLEM_DETAIL`**: `id`, `title`, `timelimitms`, `memorylimitmb`, `tests`; body contains `statement.txt`
- **`VERDICT`**: `submissionid`, `problem`, `language`, `verdict` (`AC` | `WA` | `TLE` | `MLE` | `CE` | `RE`), `passed`, `total`, `timems`, `details`; body contains compiler/runtime diagnostics if any (never includes plagiarism flags)
- **`LEADERBOARD`** (when solicited via `GET_LEADERBOARD`): `contestid`, `status` (`NOT_STARTED` | `RUNNING` | `FROZEN` | `ENDED`), `frozen`, `remainingsec`, `count`; body contains tab-separated rows `rank\tusername\tsolvedCount\tpenaltyMinutes\tproblemSummary`

#### Asynchronous Server Pushes (`push: true`, no `reqid`)

- **`TIMER`**: `contestid`, `status` (`RUNNING` | `FROZEN`), `remainingsec`, `durationsec`, `frozen` (sent on contest start, login during active contest, and every 10 seconds)
- **`LEADERBOARD`**: Same headers/body as solicited `LEADERBOARD` plus `push: true` (broadcast after every contest verdict; during freeze, each client receives frozen public standings plus only their own post-freeze attempts)
- **`CONTEST_END`**: `contestid`, `reason` (`TIME_UP` | `STOPPED`), `frozen: false`, `count`; body contains final unfrozen standings
- **`SERVER_SHUTDOWN`**: `message` (broadcast to all connected clients when the server shuts down)

---

## Screenshots

> Add screenshots after capturing your local/LAN run:

- **Server Startup (LAN IPs) & Admin Console**
  `![Server Startup and Admin Console](docs/screenshots/server-console.png)`
- **Client Menu, Live Countdown & Verdict**
  `![Client Menu and Evaluation Verdict](docs/screenshots/client-verdict.png)`
- **Live & Frozen Leaderboard**
  `![Live and Frozen Leaderboard](docs/screenshots/leaderboard.png)`
- **Plagiarism Detection Report & `logs/plagiarism.log`**
  `![Plagiarism Detection Report](docs/screenshots/plagiarism.png)`
