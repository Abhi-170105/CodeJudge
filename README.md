# CodeJudge

Plain Java multithreaded TCP client-server code submission and auto-evaluation system (no external frameworks).

## Features (All Stages Complete)

- Custom length-prefixed UTF-8 text protocol over TCP (`ServerSocket` / `Socket`)
- Multithreaded TCP server (one dedicated thread per client connection)
- C (`gcc`) and Java (`javac` / `java`) compilation and isolated process execution with a 2-second time limit
- Hidden test case evaluation against `problems/<id>/` with verdicts: `AC`, `WA`, `TLE`, `CE`, `RE`
- **Contest Mode & Live Leaderboard**:
  - Server admin console thread supporting `start <minutes>`, `status`, `stop`, `plagiarism`, and `help`
  - Periodic `TIMER` countdown broadcast to all logged-in clients every 10 seconds
  - ICPC-style live `LEADERBOARD` pushed after every verdict during a running contest (ranked by problems solved, then penalty minutes: elapsed minutes to AC + 5 minutes per wrong attempt `WA`/`TLE`/`RE` before AC; `CE` does not add penalty; submissions outside a running contest are still judged without affecting the leaderboard)
  - Automatic last-5-minute leaderboard freeze (clients see frozen standings plus only their own new results)
  - `CONTEST_END` broadcast with final unfrozen standings when time expires or admin runs `stop`
- **Plagiarism Detection**:
  - Runs automatically after each submission compiles successfully
  - Normalizes source code (strips comments and whitespace, replaces identifiers with `ID`, numeric literals with `NUM`, string/char literals with `STR`, preserving keywords and operators)
  - Compares against all prior compiled submissions by other users for the same problem using k-gram fingerprinting (`k = 5`) and Jaccard similarity
  - Flags matches with similarity >= 80% on the server console, in the admin `plagiarism` command, and in `logs/plagiarism.log` (never revealed to students in `VERDICT`)
- Interactive console client with background listener thread for live async pushes and a `View leaderboard` menu option
- Two sample problems (`problems/1/` and `problems/2/`) with 5 hidden test cases each, plus plagiarism test samples in `samples/plagiarism/`

---

## Prerequisites

- **Java JDK 17+** (`javac` and `java` on `PATH`)
- **GCC** (`gcc` on `PATH`, e.g., MinGW on Windows or `gcc` on Linux/macOS) for C submissions

---

## Build & Run

### 1. Compile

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

### 2. Start the Server

```bash
java -cp out codejudge.server.CodeJudgeServer [port] [problemsDir]
```
Defaults: `port = 9090`, `problemsDir = problems`.

#### Server Admin Console Commands

Once running, type commands directly in the server terminal:
- `start <minutes>`: Starts a contest for `<minutes>` minutes (e.g., `start 10`, `start 30`, or fractional `start 0.5`). Broadcasts `TIMER` every 10 seconds and freezes the leaderboard during the last 5 minutes.
- `status`: Prints contest ID, state (`NOT_STARTED`, `RUNNING`, `FROZEN`, `ENDED`), remaining time, connected client count, and current standings.
- `stop`: Stops an active contest early and broadcasts `CONTEST_END` with final unfrozen standings.
- `plagiarism`: Lists all flagged plagiarism pairs detected so far (also persisted in `logs/plagiarism.log`).
- `help`: Displays available admin commands.

### 3. Start a Client (in another terminal)

```bash
java -cp out codejudge.client.CodeJudgeClient [host] [port]
```
Defaults: `host = localhost`, `port = 9090`.

Client menu options:
1. List problems
2. View problem statement
3. Submit solution (C or Java)
4. View leaderboard
5. Exit

While waiting at the menu or while a submission is being judged, the client's background listener thread immediately prints incoming `TIMER`, `LEADERBOARD`, and `CONTEST_END` pushes.

---

## Sample Problems

| ID | Title | Time Limit | Hidden Tests |
|----|-------|------------|--------------|
| `1` | Sum of Array | 2000 ms | 5 (`problems/1/1.in` .. `5.in`) |
| `2` | Balanced Brackets | 2000 ms | 5 (`problems/2/1.in` .. `5.in`) |

### Problem Directory Layout (`problems/<id>/`)

```text
problems/1/
├── problem.properties   # Optional: id, title, timeLimitMs (default 2000)
├── statement.txt        # Problem description and sample I/O
├── 1.in / 1.out         # Hidden test case 1
├── ...
└── 5.in / 5.out         # Hidden test case 5
```

### Plagiarism Sample Files (`samples/plagiarism/`)

Test files targeting Problem 1 (`Sum of Array`):
- `samples/plagiarism/Original.java`: Reference `AC` solution.
- `samples/plagiarism/RenamedCopy.java`: Copy of `Original.java` with renamed identifiers, changed comments, and altered whitespace (flags >= 80% when submitted by a different user).
- `samples/plagiarism/DifferentSolution.java`: Genuinely different `AC` implementation using a buffered byte parser (does not flag).

---

## Custom Text Protocol Format

### Wire Framing

Every message in both directions is length-prefixed over the TCP byte stream:

```text
<utf8ByteLength>\n<utf8PayloadBytes>
```

- `<utf8ByteLength>`: ASCII decimal byte count of `<utf8PayloadBytes>` (`1` .. `16777216`).
- `\n`: Single LF byte (`0x0A`).
- `<utf8PayloadBytes>`: Exact `<utf8ByteLength>` bytes of UTF-8 text.

### Message Payload Structure

```text
<TYPE>
<header-key-1>: <value-1>
<header-key-2>: <value-2>

<optional UTF-8 body (verbatim; e.g., source code or problem statement)>
```

- Line 1 is the uppercase message `TYPE`.
- Subsequent non-empty lines until the first blank line are `key: value` headers (case-insensitive keys).
- Everything after the single blank separator line is the verbatim `body` (omitted when empty).
- Optional request correlation: any client request may include `reqid: <id>`. The server echoes `reqid: <id>` on the direct reply so clients can distinguish command responses from asynchronous server pushes (`push: true`).

### Client -> Server Message Types

1. **`LOGIN`**
   ```text
   LOGIN
   reqid: 1
   username: alice
   ```
2. **`LIST_PROBLEMS`**
   ```text
   LIST_PROBLEMS
   reqid: 2
   ```
3. **`GET_PROBLEM`**
   ```text
   GET_PROBLEM
   reqid: 3
   problem: 1
   ```
4. **`SUBMIT`**
   ```text
   SUBMIT
   reqid: 4
   problem: 1
   language: java
   filename: Main.java

   import java.util.*;
   public class Main {
       public static void main(String[] args) { ... }
   }
   ```
   Supported `language` values: `c`, `java`.
5. **`GET_LEADERBOARD`**
   ```text
   GET_LEADERBOARD
   reqid: 5
   ```
6. **`QUIT`**
   ```text
   QUIT
   reqid: 6
   ```

### Server -> Client Message Types

#### Direct Replies (echo `reqid` if supplied)

1. **`OK`**
   ```text
   OK
   reqid: 1
   username: alice
   message: Logged in as alice
   ```
2. **`ERROR`**
   ```text
   ERROR
   reqid: 3
   message: Problem not found: 99
   ```
3. **`PROBLEMS`** (tab-separated rows in body: `id\ttitle\ttimeLimitMs\ttestCount`)
   ```text
   PROBLEMS
   reqid: 2
   count: 2

   1	Sum of Array	2000	5
   2	Balanced Brackets	2000	5
   ```
4. **`PROBLEM_DETAIL`**
   ```text
   PROBLEM_DETAIL
   reqid: 3
   id: 1
   title: Sum of Array
   timelimitms: 2000
   tests: 5

   <statement.txt contents>
   ```
5. **`VERDICT`**
   ```text
   VERDICT
   reqid: 4
   submissionid: sub-1
   problem: 1
   language: java
   verdict: AC
   passed: 5
   total: 5
   timems: 112
   details: All 5 test cases passed

   <optional compiler or runtime diagnostics>
   ```
   Verdict codes: `AC`, `WA`, `TLE` (2s per test case), `CE`, `RE`.
6. **`LEADERBOARD`** (also sent as a push without `reqid` after contest verdicts)
   ```text
   LEADERBOARD
   reqid: 5
   contestid: 1
   status: RUNNING
   frozen: false
   remainingsec: 540
   count: 2

   1	alice	1	2	1:+(2m)
   2	bob	1	7	1:+(2m,-1)
   ```
   Body rows are tab-separated: `rank\tusername\tsolvedCount\tpenaltyMinutes\tproblemSummary`.

#### Asynchronous Server Pushes (`push: true`, no `reqid`)

1. **`TIMER`** (pushed on contest start, login during an active contest, and every 10 seconds while running)
   ```text
   TIMER
   push: true
   contestid: 1
   status: RUNNING
   remainingsec: 590
   durationsec: 600
   frozen: false
   ```
   When within the last 5 minutes, `status` becomes `FROZEN` and `frozen` is `true`.
2. **`LEADERBOARD`** (pushed to all logged-in clients after every contest verdict)
   Includes `push: true`. During freeze (`frozen: true`), each client receives frozen public standings merged with only their own post-freeze attempts/results.
3. **`CONTEST_END`** (pushed once when contest time expires or admin runs `stop`)
   ```text
   CONTEST_END
   push: true
   contestid: 1
   reason: TIME_UP
   frozen: false
   count: 2

   1	alice	2	12	1:+(2m) 2:+(10m)
   2	bob	1	7	1:+(2m,-1)
   ```
