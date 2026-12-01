# QuizArena

**Real-Time Multiplayer Quiz, Live Polling & Classroom Competition Platform**

QuizArena is a desktop Java 21 / JavaFX 21 application built to demonstrate real-world **Java Network Programming** concepts end-to-end. A teacher (Host) authenticates over **TLS 1.3** to create and control live rooms, while students (Players) discover the server on the LAN via **UDP**, play quizzes and polls over **Java NIO TCP**, receive best-effort notices via **UDP Multicast**, and have their final scores persisted atomically in **MySQL**.

---

## Architecture & Networking Overview

QuizArena separates each responsibility onto the transport protocol best suited for it:

| Channel | Protocol | Default Port / Group | Role |
|---|---|---|---|
| **Gameplay** | Non-blocking **Java NIO TCP** (`Selector`) | `5000` | Reliable, ordered rooms, lobbies, quiz rounds, answers, buzzer lock, live polls, and leaderboards (newline-delimited JSON frames) |
| **Host Control** | **TLS 1.3** (JSSE `SSLServerSocket` / `SSLSocket`) | `8443` *(or ephemeral in local launcher)* | Encrypted, authenticated teacher commands, question bank management, player moderation, and room announcements |
| **LAN Discovery** | **UDP** broadcast + unicast reply | `5001` | Automatic LAN server discovery (`DISCOVER` → `DISCOVER_RESULT`) |
| **Presence Heartbeats** | **UDP** unicast | `5002` | Lightweight 2-second player liveness heartbeats and stale-connection `PRESENCE_WARNING` detection |
| **Announcements** | **UDP Multicast** (TTL 1) | `239.10.10.10:5003` | Best-effort one-to-many supplementary classroom notices (never answers or scores) |
| **Persistence** | **MySQL 8+ / JDBC** | `3306` | Host credentials (PBKDF2), reusable Question Bank, quiz sessions, and atomic final result snapshots |

---

## Key Features

### Teacher — Host Console
- **Secure TLS 1.3 Sign-In:** Clean centered login screen with PBKDF2 authentication, HTTPS hostname verification, and collapsible `Advanced: Server & TLS` settings.
- **Persistent Room Control Bar:** Create and close rooms, copy join codes with one click, monitor live round status (`answered/total` + remaining time), and force-end an open question (`End question now`).
- **Automatic Room Re-Attach:** If the Host Console is closed and reopened while a room is still active on the server, signing back in automatically reconnects to the open room with live players, polls, and leaderboard intact.
- **Unlimited Quizzes & Live Polls per Room:** Run as many standard questions, buzzer rounds, and live polls as needed until `Close room`. Even after clicking `Save final scores`, the room stays open and continues accumulating scores on a cumulative room leaderboard.
- **Question Bank (MySQL):** Create, load (5-row scrollable dropdown), edit, refresh, and delete reusable questions.
- **Active-Round Composer Lock:** Automatically locks the quiz/poll composer while a question is actively running so overlapping rounds cannot be sent accidentally.
- **Live Polling & Charts:** Dynamic 2–26 option poll composer with real-time vote counts and percentage progress bars.
- **Player Moderation & Rejoin Approval:** Live roster with Kick confirmation dialog; kicked students cannot silently auto-rejoin and must be explicitly approved (`Accept` / `Deny`). Approved students retain their original identity and cumulative score with no duplicate leaderboard rows.
- **Room Announcements:** Broadcast quick notices directly from the `Players` tab over TLS 1.3 → UDP Multicast to every student in the room.
- **Responsive Layout & Leaderboard:** Adapts cleanly to half-screen widths (`680px+`) without header truncation, with Gold / Silver / Bronze vector trophy cups for the top 3 players.

### Student — Player App
- **LAN Discovery & Quick Connect:** Discover QuizArena servers on the local network (with same-machine address deduplication and double-click connect) or connect manually by hostname/IP and TCP port.
- **Seamless Room Flow:** Join rooms by code, view the live Lobby roster, wait cleanly when rejoin approval is required, and switch smoothly between Lobby, Live Poll, and Live Quiz.
- **Live Quiz & Fastest-Finger Buzzer:** Monotonic `System.nanoTime()` countdown timers (immune to client clock skew), pixel-centered radio controls, instant correct/incorrect visual review, buzzer race with `+20` bonus / `-20` penalty, winner name display, and immediate round recovery if a buzzer winner disconnects.
- **Leaderboard Polish:** Highlights the student's own row with a **`(You)`** badge and displays Gold / Silver / Bronze vector trophy cups for the top 3 ranks.
- **Auto-Fading Multicast Notices:** Incoming UDP Multicast announcements appear cleanly in the top header and automatically fade out after 6 seconds (and immediately when a round ends).

### Read-Only Live Network Inspector (Host Only)
- Launch alongside the server (`-Inspector` / `--inspector`) to inspect real, unsimulated server telemetry refreshed live from `NetworkEventBus`:
  - **4 Color-Accented Metric Cards:** `TCP` (active, accepted, disconnected, bytes read/written, rejected frames), `TLS 1.3` (active, handshakes, commands, closed), `UDP` (received/sent packets & bytes, rejected), and `Alerts` (presence warnings, errors, visible event count).
  - **Live Filtering & Controls:** Filter pills (`All`, `TCP`, `UDP`, `TLS 1.3`, `Warnings & Errors`), `Hide UDP heartbeats` checkbox, and `Pause / Resume` toggle.
  - **Color-Coded Event Table:** Distinct pill badges per event kind (`ACCEPT`, `READ`, `WRITE`, `TLS_CONNECTED`, `TLS_COMMAND`, `UDP_RECEIVED`, `UDP_SENT`, `PRESENCE_WARNING`, `ERROR`, etc.) with preserved selection on refresh.

### Security & Concurrency Highlights
- Enforces **TLS 1.3 only** with strict `HTTPS` certificate hostname/IP verification.
- Salted **PBKDF2** host password verification with per-IP/username brute-force rate limiting (`LoginAttemptLimiter`), pre-auth frame/timeout caps, and no retained keystore password arrays.
- Strict server-side room ownership enforcement and server-derived player identity (never trusting client-supplied `playerId`).
- Atomic MySQL transactions with `SELECT ... FOR UPDATE` row locking and idempotent retry verification for `quiz_results`.

---

## Technology Stack & Requirements

- **Language & Runtime:** Java 21 (JDK 21)
- **Desktop UI:** JavaFX 21 (FXML + custom dark CSS theme + smooth transitions)
- **Networking:** Java NIO (`ServerSocketChannel`, `Selector`), TCP sockets, UDP unicast/broadcast/multicast, JSSE TLS 1.3
- **Database:** MySQL 8.0+ with MySQL Connector/J (JDBC)
- **Build & Testing:** Apache Maven 3.9+, JUnit 5

---

## Project Structure

```text
QuizArena/
├── pom.xml                                  # Maven build, JavaFX 21, MySQL JDBC, JUnit 5
├── scripts/
│   └── Start-QuizArena.ps1                  # Windows all-in-one setup & host launcher
├── sql/
│   ├── schema.sql                           # Idempotent MySQL 8 schema & constraints
│   └── README.md                            # Database setup reference
└── src/
    ├── main/
    │   ├── java/com/quizarena/
    │   │   ├── client/
    │   │   │   ├── ClientApp.java           # JavaFX launcher (Player & Local Host modes)
    │   │   │   ├── UiTransitions.java       # Smooth animations & SVG trophy cup helper
    │   │   │   ├── host/                    # Host Console controller & TLS client
    │   │   │   ├── network/                 # Async TCP gameplay client
    │   │   │   ├── player/                  # Student shell, connection, lobby & poll UI
    │   │   │   ├── poll/                    # Live poll result bar components
    │   │   │   └── quiz/                    # Quiz question, buzzer & leaderboard UI
    │   │   ├── db/                          # JDBC DAOs (Quiz, Result, Question Bank, Config)
    │   │   ├── metrics/                     # Real-time NetworkEvent & NetworkEventBus
    │   │   ├── poll/                        # Thread-safe room poll service & handler
    │   │   ├── protocol/                    # JSON-lines MessageCodec & MessageTypes
    │   │   ├── quiz/                        # QuizService, BuzzerService, ScoreService, Scheduler
    │   │   ├── security/                    # PBKDF2 auth, HostCommandCoordinator, TLS 1.3 server
    │   │   ├── server/                      # NioQuizServer, RoomRegistry, ServerMain, Inspector
    │   │   └── udp/                         # Discovery, Presence Heartbeats & Multicast services
    │   └── resources/
    │       ├── css/                         # Dark theme stylesheets (player, quiz, host, inspector)
    │       └── fxml/                        # JavaFX layouts (player, quiz, host, inspector)
    └── test/java/com/quizarena/             # 180+ unit, concurrency, networking, TLS & UI tests
```

---

## Quick Start (Windows — Recommended)

Ensure **MySQL Server** is running locally on `127.0.0.1:3306`, then run these from the repository root in PowerShell:

### 1. First-Time Database & Host Account Setup
Creates the `quizarena` schema from [sql/schema.sql](sql/schema.sql) and provisions your first `host-admin` account:
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\Start-QuizArena.ps1 -InitializeDatabase
```

### 2. Save Your Local MySQL Login (One-Time)
Verifies connectivity and stores your MySQL credential encrypted for your Windows user profile:
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\Start-QuizArena.ps1 -ConfigureDatabase
```

### 3. Start Server + Teacher Host Console
Starts the NIO TCP gameplay server, TLS 1.3 host server (with an auto-generated local certificate), UDP LAN services, and opens the **Host Console**:
```powershell
.\scripts\Start-QuizArena.ps1
```

To also open the live **Network Inspector** window alongside the Host Console:
```powershell
.\scripts\Start-QuizArena.ps1 -Inspector
```

### 4. Start Student Player App(s)
Open one or more additional terminals and run:
```powershell
mvn javafx:run
```
Click **Find servers on LAN** (or enter `127.0.0.1` / host LAN IP and port `5000`), double-click a discovered server, enter the room code shown in Host Console, and join.

### Optional: Reset Quiz Data (Keeps Host Accounts & Saves a Backup)
```powershell
.\scripts\Start-QuizArena.ps1 -ResetQuizData
```

---

## Standalone Server & Separate Host Console

You can also run components independently (useful for multi-machine LAN deployments):

- **Standalone Server (with optional Network Inspector):**
  ```powershell
  mvn compile exec:java "-Dexec.mainClass=com.quizarena.server.ServerMain" "-Dexec.args=--inspector"
  ```
  Supported CLI flags: `--port=<N>`, `--host=<IP>`, `--inspector`, `--dev-room=<CODE>` *(dev-room is ignored when TLS is enabled)*.

- **Dedicated Host Console connecting to a remote TLS server:**
  ```powershell
  mvn javafx:run "-Djavafx.args=--host-console"
  ```

### Environment Variables

| Variable | Default | Purpose |
|---|---|---|
| `QUIZ_BIND_HOST` | `0.0.0.0` | Bind interface for NIO TCP gameplay server |
| `QUIZ_TCP_PORT` | `5000` | Gameplay TCP port |
| `QUIZ_TLS_ENABLED` | `false` | Enable TLS 1.3 host control runtime (`true`/`false`) |
| `QUIZ_TLS_BIND_HOST` | `0.0.0.0` | Bind interface for TLS host control server |
| `QUIZ_TLS_PORT` | `8443` | TLS 1.3 host control port (`0` = ephemeral) |
| `QUIZ_TLS_KEYSTORE_PATH` | — | Path to PKCS12/JKS keystore |
| `QUIZ_TLS_KEYSTORE_PASSWORD` | — | Keystore password |
| `QUIZ_DB_URL` | `jdbc:mysql://127.0.0.1:3306/quizarena` | MySQL JDBC connection URL |
| `QUIZ_DB_USER` / `QUIZ_DB_PASSWORD` | — | MySQL credentials |
| `QUIZ_UDP_DISCOVERY_PORT` | `5001` | UDP LAN discovery port |
| `QUIZ_UDP_HEARTBEAT_PORT` | `5002` | UDP player presence heartbeat port |
| `QUIZ_MULTICAST_GROUP` | `239.10.10.10` | UDP multicast announcement group |
| `QUIZ_MULTICAST_PORT` | `5003` | UDP multicast announcement port |

---

## Database Schema

Defined in [sql/schema.sql](sql/schema.sql) (see [sql/README.md](sql/README.md) for details):

- **`hosts`** — Authenticated host accounts with salted PBKDF2 hashes (`>= 100,000` iterations).
- **`question_bank`** — Per-host reusable standalone questions managed directly from the Host Console.
- **`quizzes`** & **`questions`** — Structured multi-question quiz definitions.
- **`quiz_sessions`** — Lifecycle records (`LOBBY`, `RUNNING`, `FINISHED`, `CLOSED`) per room session.
- **`quiz_results`** — Immutable final standings per session (supports signed scores for buzzer penalties).

---

## Testing & Verification

- **Run core unit, protocol, concurrency, security, and networking tests:**
  ```powershell
  mvn test
  ```
- **Run full suite including JavaFX UI tests (Host Console, Student App, Quiz UI, Network Inspector):**
  ```powershell
  mvn "-Dquizarena.uiTests=true" test
  ```
- **Run live MySQL JDBC & end-to-end integration tests** *(requires `QUIZ_DB_URL`, `QUIZ_DB_USER`, `QUIZ_DB_PASSWORD`)*:
  ```powershell
  mvn "-Dquizarena.uiTests=true" "-Dquizarena.dbTests=true" test
  ```

---

## Team Contributions

- **Member 1:** Java NIO TCP Server, Framing, Selector Loop, Room Registry & Server Telemetry Bus (`NetworkEventBus`)
- **Member 2:** Shared JSON-Lines Protocol & CI, Async TCP Client, Student Player Shell UI, Live Polling, Teacher Host Console UI, Question Bank CRUD, Room Moderation & Announcements, Full-Stack Integration Testing & Launcher
- **Member 3:** Multithreaded Quiz Engine, Fastest-Finger Buzzer (`AtomicReference` CAS), Round Scheduler, Transactional Result Persistence & Quiz/Leaderboard UI
- **Member 4:** UDP LAN Discovery, Presence Heartbeats, IP Multicast Announcements & Read-Only Network Inspector
- **Member 5:** JSSE TLS 1.3 Secure Host Server, PBKDF2 Authentication, Login Rate Limiting, MySQL Schema & Host Command Coordinator

## Git Workflow

- `main` — Stable release branch
- `develop` — Integration branch
- `feature/*` — Feature and polish branches merged into `develop` via Pull Requests
