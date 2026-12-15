# Changelog

What changed, in the words of someone who has to decide whether to download the
new version.

This is not the commit log — [the releases page][releases] has that, generated.
An entry here earns its place by telling a *user of the apps* what is different
for them: something the launcher can now do, a behaviour that changed, a bug
whose symptom they may have been living with.

The format is [Keep a Changelog][keepachangelog]; this project follows
[semantic versioning][semver].

**Adding an entry:** put it under `## [Unreleased]`, in the section that fits.
The release workflow renames that heading to the version being tagged and opens
a fresh empty one, so nothing has to be moved by hand at release time. The
entry also becomes the "what is new" half of the release note, above the
evergreen download and installation instructions in
[RELEASE_NOTES.md](RELEASE_NOTES.md).

[releases]: https://github.com/mindconnect-ai/mc-clients/releases
[keepachangelog]: https://keepachangelog.com/en/1.1.0/
[semver]: https://semver.org/spec/v2.0.0.html

## [Unreleased]

### Changed

- **Released servers are downloaded from GitHub.** From the server release
  after 0.8.4 on, the executable jar is attached to the server's GitHub
  release instead of being published on Maven Central; the launcher and the VS
  Code extension take it from there and check it against the `.sha256` published
  beside it. The releases up to 0.8.4 stay installable — for a version
  GitHub has no jar for, Maven Central is asked as before. The launcher's tab
  is called *Releases* now. An older launcher or extension does not find
  server releases newer than 0.8.4.
- **VS Code extension, chat and remote clients:** **speak the MindConnect 0.9 server API.** Sessions,
  directories, agents, tool approvals and the session stream use the server's new names and addresses;
  an approval answered after the turn paused continues from the session stream. Servers before 0.9 are
  no longer supported.
- **Every client says so when it and the server do not fit.** The clients
  ask the server for its version first (`GET /api/version`, new in 0.9,
  answered without sign-in). A server older than 0.9 has no such address:
  instead of empty lists, the chat, the phone client and the VS Code extension
  show that the server is older than 0.9, that they need 0.9 or newer, and a
  link to the clients that work with it (1.5.0). A server that is ahead of the
  client says so the other way round, with a link to the newest clients. The
  VS Code extension shows the server's version in its status. The launcher
  still installs and starts the old versions — their Admin UI works — and says
  on its *Releases* tab what they need.

### Fixed

- **Chat and phone client: a message is no longer refused with HTTP 400.** Both
  sent the message as bare text but called it JSON, which the server (since
  0.5.0) reads as the form with attachments and rejects.
- **Launcher: a server without an executable jar starts again with the server
  after 0.8.4.** Such a version — a local Maven build, above all — is started
  from its resolved classpath by naming the main class, and that class has
  moved; the launcher now takes the one the version's jar holds.

## [1.5.0] - 2026-09-30

### Added

- **VS Code extension:** **a chat window of its own.** The *Chat* view in the
  MindConnect container (⌘⌥M / Ctrl+Alt+M, or as an editor tab) talks to the
  agent without Copilot — it works in VSCodium and Cursor too, and when a
  Copilot quota is used up. Streaming Markdown, tool and sub-agent cards,
  approval buttons, Stop, New chat, and a chip naming the file and selection
  that go with the message.

### Fixed

- **VS Code extension:** **`@mindconnect` knows the open file even when the
  chat tab hides it.** With the chat as a tab in the same editor group, clicking
  it put the file out of sight, and the chat went out with only the workspace
  folder — "which file is open?" got a guess. The last file you were in now
  counts as long as it is still open, and "also open" lists every file tab,
  hidden ones included.

### Added

- **The VS Code extension comes with every release** as
  `mindconnect-vscode-<version>.vsix`, next to the installers — install it
  with *Install from VSIX…* or `code --install-extension`, no Marketplace
  needed. Its version now follows the release's.

## [1.4.0] - 2026-09-29

### Added

- **VS Code extension** (`typescript/mc-vscode`, skeleton — not published yet).
  It runs the MindConnect server locally (the Admin UI app's jar from Maven
  Central, SHA-512 checked, Java 21, bound to 127.0.0.1) and brings the agents
  into the VS Code chat as `@mindconnect`, knowing the workspace folder, file,
  selection and problems you are looking at. The agent changes files through
  VS Code: every change opens as a diff you accept or reject, and an accepted
  one lands on the editor buffer, so undo and unsaved edits keep working. A
  MindConnect view in the activity bar lets you pick the server jar, Java and
  environment — API keys go to the OS keychain — and opens the Admin UI as an
  editor tab without an address bar.

## [1.3.0] - 2026-09-08

### Added

- **Amethyst is the launcher's look.** Violet on a dark ground, with the same
  values the admin web UI's default theme uses, so the launcher and the admin
  UI it opens read as one product. Scroll bars, tooltips and popups go dark
  with it. The light looks are still there behind `-Dlauncher.theme=clody`
  (or `MC_LAUNCHER_THEME=clody`) and `-Dlauncher.theme=default` for the
  framework's own.

### Changed

- **The Versions tab is three tabs now: Maven Central, Snapshots, Local.**
  Central lists the releases, Snapshots only the snapshot channels, and Local
  is new: the server builds in this machine's Maven repository (`~/.m2`) — what
  `mvn install` in a server checkout left behind, newest first. *Install*
  copies the executable jar into the launcher's home; a version with only the
  plain jar is resolved with Maven, which works offline.
- Build times in the version lists read `09-03 15:12` instead of the full
  ISO timestamp — the year is noise in a list of rolling builds.

## [1.2.0] - 2026-09-03

### Added

- **The launcher lists every branch's snapshot channel.** The server now
  publishes one pre-release per branch — `snapshot` for main, `snapshot-<branch>`
  for the rest — and the version list shows them all: main's first, then the
  branches newest build first, each with its branch, commit and build time.
  A branch build is for trying a fix before it is merged; it never becomes the
  version Start picks on its own. When GitHub's API cannot be asked, the list
  falls back to main's channel, as before.
- **Kill next to Stop.** Stop still asks the server to shut down cleanly and
  waits up to 15 seconds before forcing it. Kill sits beside it, armed once
  Stop is under way, and ends the server right away.
- **A Remote tab, switched off by default.** The home end of the mobile relay:
  configure the Firebase connector, start and stop it, watch its log — it runs
  inside the launcher for as long as the window is open. It needs a Firebase
  project of your own, so it only appears when asked for: start the launcher
  with `--remote`, `-Dlauncher.remote=true` or `MC_LAUNCHER_REMOTE=true`.
- **Persistence settings in the Environment tab.** `MC_PERSISTENCE` as a choice
  between `file` and `postgres`, plus the postgres connection — URL, user,
  password — as named fields instead of lines in "Additional variables".

### Changed

- Start and Stop no longer hold the window behind a spinner. A first Start
  downloads the build in the background while the status line and the log
  show what is happening; Stop waits in the background too, which is what
  makes room for Kill.

## [1.1.0] - 2026-08-30

### Changed

- **The clients render on semantic-ui 0.2.0.** The released sheet with the
  spacing/type scale and row alignment work — ahead of the released parent's
  0.1.3 pin, via an override that goes away when the next parent release
  catches up.

### Added

- **Clody, a warm look for the launcher.** Start it with
  `-Dlauncher.theme=clody` (or `MC_LAUNCHER_THEME=clody`) for bone-and-clay
  neutrals instead of the default cool-slate scale, at one type size up. It is
  the desktop half of the theme the admin web UI ships, so the two read as the
  same product. Without the flag nothing changes.

- **The launcher can install development builds.** Next to the releases from
  Maven Central, the version list now offers the current snapshot from the
  server's rolling `snapshot` pre-release, with the commit and build time it
  came from. Because a snapshot keeps its version while the build behind it
  moves on, *Download* fetches it again even when that version is already
  installed.
- Snapshots arrive as a single executable jar, so installing one no longer
  needs a local Maven to resolve a few hundred dependency files.
- **The chat answers approval requests.** When a tool needs a human, the
  transcript shows a card with the call and its arguments and three ways out:
  deny, allow once, allow for the rest of the conversation. Questions raised
  while no window was open are loaded when the conversation is opened, so a
  restart no longer strands a waiting agent.
- **The chat reattaches to a running answer.** Opening a conversation that is
  being answered right now — by a window that was closed, or a second client —
  follows that turn to its end instead of showing a transcript that stops
  mid-thought.

  Both need a server that has the endpoints, which means a snapshot build or
  anything after 0.0.2. Against an older server the chat notices they are
  missing and carries on without them.

### Changed

- Starting without an explicitly chosen version still launches the newest
  *release* — the snapshot heads the list but is never what you land on by
  accident.

## [1.0.0] - 2026-08-28

### Added

- **MindConnect Admin Launcher**, a desktop app that runs the agent server for
  you: pick and download a version from Maven Central, edit the environment
  (encryption key generation included), start and stop the server, and open the
  Admin UI in your browser. A server left running by an earlier session is
  adopted through its pid file and can be stopped from a fresh launcher.
- Installers for macOS (Apple silicon and Intel), Windows and Debian/Ubuntu,
  each with its own bundled Java runtime — nothing to install first. Plus a
  per-platform `-all.jar` for anyone who already has a Java 21 runtime and
  would rather skip the installer (on macOS also the way around Gatekeeper
  while the app is not yet notarized).
