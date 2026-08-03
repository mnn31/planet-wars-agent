# Submission Runbook

Everything needed to submit (or resubmit) to the CoG 2026 league.
Deadline: **Aug 30, 2026**.

## Pre-submission checklist

- [ ] CI green on the submission commit (differential tests + Docker build + websocket smoke test)
- [ ] Qualifier check locally: `./gradlew runQuickEval -Pargs="40 40 1000 qualifier"` — average must be well above 60%
- [ ] `AGENT_BUDGET_MS` default in `ours/server/ServerMain.kt` is qualifier-safe (35ms). Since
      Incineroar the league budget no longer needs a resubmission: `TwoPhaseRheaAgent` ramps to
      `AGENT_LEAGUE_BUDGET_MS` (150ms) by itself once it sees league-shaped games. Verify with
      `./gradlew runServerBench -Pargs="session 30 15 20"` — must print SESSION TEST PASSED with
      games 1-12 at 35ms and 13+ at 150ms
- [ ] `Dockerfile` at repo root contains literal `EXPOSE 8080` (evaluator greps for it)
- [ ] Tag the submission commit (Gen 7 version name, e.g. `incineroar`)

## One-time setup (first submission only)

Grant the organizer read access to this private repo:

```bash
gh api repos/mnn31/planet-wars-agent/collaborators/SimonLucas -X PUT -f permission=pull
```

(SimonLucas must accept the invitation before the evaluator can clone — the bot
retries, and issue #145 shows a failed clone recovering after acceptance.)

## Issue draft

File at: https://github.com/SimonLucas/planet-wars-rts-submissions/issues/new

**Title:** `<AGENT-ID> — CoG 2026 entry`

**Body:**

````
```yaml
id: <AGENT-ID>
repo_url: https://github.com/mnn31/planet-wars-agent/commit/<COMMIT-SHA>
commit: <COMMIT-SHA>
```
````

CLI equivalent:

```bash
gh issue create -R SimonLucas/planet-wars-rts-submissions \
  --title "<AGENT-ID> — CoG 2026 entry" \
  --body-file /tmp/submission_body.md
```

## Fill-ins

| Field | Value |
|---|---|
| `<AGENT-ID>` | public leaderboard name — Manan picks (candidate: `incineroar`; leaderboard shows it as `<id>-<commit8>`) |
| `<COMMIT-SHA>` | full SHA of the tagged submission commit on `main` |

## After filing

- Bot comments on the issue: build confirmation → 12-game qualifier table (`AVG=` line) → completion.
- Organizer closes the issue; the league ingests only **closed** issues with `AVG >= 60`.
- Container is launched once and reused — the agent joins the rolling league within ~1 cycle (~4h).
- Watch rank: https://github.com/SimonLucas/planet-wars-rts-submissions/blob/main/results/spring-2026/leaderboard.md
- Resubmission = new issue with a new commit SHA (new leaderboard row; old one keeps playing unless withdrawn).
