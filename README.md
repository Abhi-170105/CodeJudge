# CodeJudge

Plain Java multithreaded TCP client-server code submission and auto-evaluation system (no external frameworks).

## Current Progress (Stage 1)

Implemented so far:
- Custom length-prefixed UTF-8 text protocol over TCP (`ServerSocket` / `Socket`)
- Multithreaded TCP server (one dedicated thread per client connection)
- C (`gcc`) and Java (`javac` / `java`) compilation and isolated process execution with a 2-second time limit
- Hidden test case evaluation against `problems/<id>/` with verdicts: `AC`, `WA`, `TLE`, `CE`, `RE`
- Basic interactive console client (`LOGIN`, list problems, view problem statement, submit `.c` / `.java` file)
- Two sample problems (`problems/1/` and `problems/2/`) with 5 hidden test cases each

Planned in subsequent stages:
- **Stage 2**: Contest mode (server-controlled countdown broadcast, live leaderboard push after verdicts, last-5-minute leaderboard freeze, client leaderboard menu & async notifications)
- **Stage 3**: Token-based plagiarism check (>80% similarity flagging per problem, ignoring whitespace, comments, and variable names)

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

Example:
```bash
java -cp out codejudge.server.CodeJudgeServer 9090 problems
```

### 3. Start a Client (in another terminal)

```bash
java -cp out codejudge.client.CodeJudgeClient [host] [port]
```
Defaults: `host = localhost`, `port = 9090`.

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

---

## Custom Text Protocol Format (Stage 1)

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

### Stage 1 Message Types

#### Client -> Server

1. **`LOGIN`**
   ```text
   LOGIN
   username: alice
   ```
2. **`LIST_PROBLEMS`**
   ```text
   LIST_PROBLEMS
   ```
3. **`GET_PROBLEM`**
   ```text
   GET_PROBLEM
   problem: 1
   ```
4. **`SUBMIT`**
   ```text
   SUBMIT
   problem: 1
   language: java
   filename: Main.java

   import java.util.*;
   public class Main {
       public static void main(String[] args) { ... }
   }
   ```
   Supported `language` values: `c`, `java`.
5. **`QUIT`**
   ```text
   QUIT
   ```

#### Server -> Client

1. **`OK`**
   ```text
   OK
   username: alice
   message: Logged in as alice
   ```
2. **`ERROR`**
   ```text
   ERROR
   message: Problem not found: 99
   ```
3. **`PROBLEMS`** (tab-separated rows in body: `id\ttitle\ttimeLimitMs\ttestCount`)
   ```text
   PROBLEMS
   count: 2

   1	Sum of Array	2000	5
   2	Balanced Brackets	2000	5
   ```
4. **`PROBLEM_DETAIL`**
   ```text
   PROBLEM_DETAIL
   id: 1
   title: Sum of Array
   timelimitms: 2000
   tests: 5

   <statement.txt contents>
   ```
5. **`VERDICT`**
   ```text
   VERDICT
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
   Verdict codes:
   - `AC`: Accepted
   - `WA`: Wrong Answer
   - `TLE`: Time Limit Exceeded (2s per test case)
   - `CE`: Compile Error
   - `RE`: Runtime Error
