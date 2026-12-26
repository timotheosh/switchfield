# Stopping a pipeline run: design

Date: 2026-12-25. Status: approved.

## Intent

A user can stop a running pipeline from the UI, on every platform. Ctrl+C and
`kill` stop it just as cleanly. A stopped run resumes like any other unfinished run.

## Today (tested 2026-12-25)

- No Stop button or command, and no signal handling in the runner.
- Ctrl+C and `kill` leave a stale lock, which needs `--force-unlock`; the UI
  disables Run and Resume until then.
- `kill` on the runner alone leaves the agent running.
- Killing `opencode run` does not stop its agent, which works inside
  `opencode serve --service`. With `--standalone`, killing the process tree does.
  Step timeouts have the same hole today.
- Killing the process tree of Kiro or Hermes, run as their plugins run them,
  stops the agent.
- Ctrl+C (SIGINT to the process group) stops opencode `--standalone`, Kiro and
  Hermes, leaving no process behind.

## Approaches

1. **The runner stops cleanly when asked: by a stop file from the UI, or by a
   signal.** Chosen: one stop routine for all three ways of stopping. A signal
   from the UI was rejected because on Windows ending a process is forced, so the
   runner could not clean up.
2. **The UI kills everything itself.** Ctrl+C and `kill` stay broken.
3. **Stop after the current stage.** Slow and keeps spending. Could be added to
   1 later.

## Design

### opencode plugin

`build-command` adds `--standalone`. `doc/plugins/writing-a-plugin.org` states
the rule: killing the command's process tree must stop the agent.

### Runner

One stop routine:

1. sets a stop flag;
2. kills the process trees of the running agent and command steps (not the
   runner's own git processes).

Two things call it, both only for the length of a run:

- a watcher that checks for the stop file, `<branch dir>/logs/stop`, about twice
  a second;
- a JVM shutdown hook (Ctrl+C, `kill`), which then waits for the run thread to
  finish, so that a rollback or commit in progress completes.

With the local store, Datalevin cannot be written once the JVM is shutting
down. A Ctrl+C or `kill` that lands just after a stage's agents finish may
therefore lose that stage: it runs again on resume. The stop file does not go
through shutdown, so the Stop button is not affected.

The stop file sits under `logs/`, which the runner's checks and `.gitignore`
already leave out. Acquiring the lock removes any leftover stop file.

The run thread checks the flag before launching and after agents return. When it
is set, the thread unwinds without judging, retrying, rolling back or recording
the stopped attempt, and the existing `finally` removes the lock. A terminal
Ctrl+C reaches the agent at the same moment as the runner, so an agent that
ends abnormally must not be judged before a pending stop has had time to set the
flag.

No terminal entry is written, so the run reads as `:interrupted`, and resume
discards the partial stage as it does now.

### Server

`POST /api/run/stop` writes the stop file when the branch's lock is held. It
works for runs started from the CLI too.

### UI

A **Stop** button beside the running status, in the pipeline view and the live
view. It asks for confirmation ("The current stage's work will be discarded on
resume"), then shows "Stopping…" until the lock is gone. Resume is then offered.
If the lock is still there after 30 s, say so (a run started by an older
Switchfield does not watch for the file); do not force-kill, which would orphan
the agent.

## Limits

- `kill -9`, a power cut or a crash still leave a stale lock.
- **Windows is untested.** CI builds and smoke-tests the jar there but runs the
  tests only on Linux, and no harness has been launched or stopped there.
- With Ctrl+C, a background process started by the agent that ignores the signal
  can survive. Stop and `kill` reach it through the process tree.
- Each harness was tested once per case, with a foreground shell command.
  Kiro's and Hermes's plugins need no change.

## Testing

- Stub harness with a child process: the stop file, SIGTERM and SIGINT each
  leave no process and no lock, and record no attempt.
- A leftover stop file does not stop the next run.
- Resume after a stop, including one during a redirect round: the findings still
  reach the agent.
- One real run per harness for Stop, and one opencode run for Ctrl+C.

## Left to the builder

How agent processes are tracked, wait intervals, button styling.
