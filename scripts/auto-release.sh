#!/usr/bin/env bash
# ShabbyFork: unattended "new upstream release -> tested jar -> GitHub release -> upgraded server".
#
#   bash scripts/auto-release.sh --preflight  # check the environment, change nothing
#   bash scripts/auto-release.sh --check      # is there a newer upstream release? change nothing
#   bash scripts/auto-release.sh --dry-run     # rebase, build and test, but do not tag, push or deploy
#   bash scripts/auto-release.sh --deploy-only # rehearse stop/backup/start/health on the installed jar
#   bash scripts/auto-release.sh --develop     # build the develop branch, test it and upgrade THIS server only
#   bash scripts/auto-release.sh --release-fork # release our own new commits on the current upstream release
#   bash scripts/auto-release.sh               # the real thing
#
# Branch model: fork changes land on `develop`; `--develop` builds that branch and upgrades the
# local running server, making NO GitHub release, tag or release notes -- it is a private test
# deploy. Releasing is still only the ShabbyFork branch (WORK, below): merge develop -> ShabbyFork,
# then the nightly run (or --release-fork) tags, publishes and deploys exactly as before. So release
# notes and GitHub releases are only ever produced when the ShabbyFork release branch changes.
#
# Keeping develop current: the nightly run rebases WORK onto each new upstream release, which leaves
# WORK and develop on different upstream bases, so after a release+deploy the run also rebases
# `develop` onto the new WORK tip and pushes it (rebase_develop). Without this develop silently
# strands its fork commits on the superseded base -- `--develop` would then build (and downgrade
# this server to) the old version, and develop could no longer fast-forward into WORK at release
# time. A conflict there never touches the release that already shipped: the rebase is aborted,
# develop is left exactly as it was, and a standalone issue (DEVELOP_ISSUE_TITLE, which a good run
# never closes) asks for a hand rebase.
#
# Exit codes: 0 = nothing to do, or released and deployed
#             1 = stopped safely before touching anything that matters
#             2 = deploy failed and was rolled back
#             3 = error
#
# With CLAUDE_ASSIST=1 (the default) each upstream release is first put to Claude, through
# scripts/claude-assist.sh: does it now ship a feature the fork added (if fully, upstream wins and
# our commits are dropped), and, when the rebase conflicts, can the conflict be resolved safely?
# Claude only advises and edits; this script checks its work and the full tests still gate it.
#
# Komga runs its Flyway migrations on startup and Flyway has no undo, so starting a newer jar
# moves the database forward permanently. Rolling back therefore means restoring the database
# as well as the jar, which is why the service is stopped before the backup is taken: a copy of
# a live SQLite file is not guaranteed to be consistent.

set -uo pipefail

# Without a UTF-8 locale the JVM encodes file paths as ASCII, and every test with a non-ASCII file
# name fails (InvalidPathException on "/Éric_le_rouge"), so the release gate would depend on
# whatever locale the caller happened to pass down. systemd hands services the system locale,
# but a stripped environment does not, so make sure of it here.
if [ "$(locale charmap 2>/dev/null)" != "UTF-8" ]; then
  export LC_ALL=C.UTF-8
fi

WORK=ShabbyFork
# Where fork changes land and are tested before release. --develop builds and deploys this branch
# to the local server only; it is merged into WORK to cut an actual release.
DEVELOP=develop
CONF="${KOMGA_AUTO_CONF:-$HOME/.config/komga-auto.conf}"
LOCK=/tmp/komga-auto-release.lock

# ---------------------------------------------------------------- logging

log() { printf '%s  %s\n' "$(date +'%Y-%m-%d %H:%M:%S')" "$*"; }
die() { log "ERROR: $*" >&2; exit 3; }

# ---------------------------------------------------------------- config

load_config() {
  # Defaults are only a starting point; the config file is what a real install goes by.
  KOMGA_SERVICE=komga.service
  KOMGA_JAR=/opt/komga/komga.jar
  KOMGA_CONFIG_DIR=/var/lib/komga
  KOMGA_URL=http://localhost:25600
  BACKUP_DIR=/var/backups/komga
  KEEP_BACKUPS=3
  GH_REPO=ShabbyDog/komga
  HEALTH_TIMEOUT=600
  ISSUE_TITLE='Automated release pipeline failed'
  OVERLAP_ISSUE_TITLE='Upstream overlaps a fork feature'
  DEVELOP_ISSUE_TITLE='develop needs rebasing onto the release branch'
  CLAUDE_ASSIST=1
  CLAUDE_BIN=claude
  CLAUDE_MODEL=claude-opus-5-5
  CLAUDE_TIMEOUT=1800
  CLAUDE_LOG_DIR=$HOME/.local/state/komga-auto-release
  CLAUDE_MAX_CONFLICTS=10

  # shellcheck source=/dev/null
  [ -f "$CONF" ] && . "$CONF"
  export WORK CLAUDE_BIN CLAUDE_MODEL CLAUDE_TIMEOUT CLAUDE_LOG_DIR
}

# Komga usually runs as an ordinary user, so the pipeline does too and reaches for sudo only
# to start and stop the unit. Running the whole thing as root would leave root-owned files in
# the jar folder and build caches in root's home.
systemctl_cmd() {
  if [ "$(id -u)" -eq 0 ]; then
    systemctl "$@"
  else
    sudo -n systemctl "$@"
  fi
}

# ---------------------------------------------------------------- notification

# One open issue at a time: a failing run opens or comments on it, a good run closes it, so a
# recurring failure does not bury the notifications it is trying to deliver.
open_issue_number() {
  gh issue list --repo "$GH_REPO" --state open --search "\"$ISSUE_TITLE\" in:title" \
    --json number --jq '.[0].number' 2>/dev/null
}

# Which releases a run is about, so a failure report says what failed rather than only that
# something did. Set by release_context once tags are fetched; empty before that.
TARGET_VERSION=""
BASE_VERSION=""
PENDING_RELEASES=""
MODE=run
# A snapshot of scripts/claude-assist.sh taken before any rebase: while one is stopped, the working
# tree holds only the commits applied so far, which may predate the helper.
CLAUDE_ASSIST_SH=""

# Per release step: what Claude did, for that release's notes, and our commits to drop.
RELEASE_NOTES_EXTRA=""
DROP_COMMITS=""

# The release this step is taking (the next one, since releases are taken in order), the tag our
# branch sits on, and every release still to take. sync-release.sh owns the ordering.
release_context() {
  local base
  base=$(git merge-base "$WORK" upstream/master 2>/dev/null) || return 0
  BASE_VERSION=$(git describe --tags --exact-match "$base" 2>/dev/null || git rev-parse --short "$base")
  PENDING_RELEASES=$(bash scripts/sync-release.sh --pending 2>/dev/null | paste -sd' ')
  # Nothing pending but still being released means the base itself is what is being taken.
  TARGET_VERSION=${PENDING_RELEASES%% *}
  TARGET_VERSION=${TARGET_VERSION:-$BASE_VERSION}
}

last_fork_release() {
  git tag -l '*-ShabbyFork-build*' --sort=-creatordate | head -1
}

# Delivery is reported rather than swallowed: a notification channel that has quietly stopped
# working is worse than none, because the run log then looks like everything was fine.
notify_failure() {
  local body="$1" num out title last
  log "NOTIFY: $body"
  command -v gh >/dev/null || { log "notify: gh is not installed, so that was only logged"; return 0; }

  last=$(last_fork_release)
  title=$ISSUE_TITLE
  [ -n "$TARGET_VERSION" ] && title="$ISSUE_TITLE: upstream $TARGET_VERSION"
  body="$body

| | |
| --- | --- |
| Upstream release being taken | ${TARGET_VERSION:-unknown} |
| \`$WORK\` was built on | ${BASE_VERSION:-unknown} |
| Upstream releases still to take, in order | ${PENDING_RELEASES:-none} |
| Last fork release | ${last:-none} |
| Host / time | $(hostname) / $(date +'%Y-%m-%d %H:%M:%S %Z') |"

  num=$(open_issue_number)
  if [ -n "${num:-}" ] && [ "$num" != "null" ]; then
    out=$(gh issue comment "$num" --repo "$GH_REPO" --body "$body" 2>&1) ||
      log "notify: could not comment on issue #$num: $out"
    # One issue spans repeated failures, so keep its title naming the release now failing.
    out=$(gh issue edit "$num" --repo "$GH_REPO" --title "$title" 2>&1) ||
      log "notify: could not retitle issue #$num: $out"
  else
    out=$(gh issue create --repo "$GH_REPO" --title "$title" --body "$body" 2>&1) ||
      log "notify: could not open an issue ($out). Enable issues: gh repo edit $GH_REPO --enable-issues"
  fi
}

notify_success() {
  local body="$1" num out
  log "$body"
  command -v gh >/dev/null || return 0
  num=$(open_issue_number)
  if [ -n "${num:-}" ] && [ "$num" != "null" ]; then
    out=$(gh issue close "$num" --repo "$GH_REPO" --comment "$body" 2>&1) ||
      log "notify: could not close issue #$num: $out"
  fi
}

# Overlaps go to an issue of their own, which the pipeline never closes: a fork feature that
# upstream has started to cover is a judgement for a human, not a failure a good run clears.
notify_overlap() {
  local body="$1" num out
  log "OVERLAP: $body"
  if [ "$MODE" = "--dry-run" ]; then log "dry run: overlap only logged"; return 0; fi
  command -v gh >/dev/null || return 0
  num=$(gh issue list --repo "$GH_REPO" --state open --search "\"$OVERLAP_ISSUE_TITLE\" in:title" \
    --json number --jq '.[0].number' 2>/dev/null)
  if [ -n "${num:-}" ] && [ "$num" != "null" ]; then
    out=$(gh issue comment "$num" --repo "$GH_REPO" --body "$body" 2>&1) ||
      log "notify: could not comment on issue #$num: $out"
  else
    out=$(gh issue create --repo "$GH_REPO" --title "$OVERLAP_ISSUE_TITLE" --body "$body" 2>&1) ||
      log "notify: could not open an overlap issue ($out)"
  fi
}

# A develop-rebase that could not be done automatically is, like an overlap, a judgement for a
# human and not a release failure -- the release itself shipped fine. So it gets its own issue that
# a good run never closes (notify_success only closes ISSUE_TITLE), rather than the release issue.
notify_develop() {
  local body="$1" num out
  log "DEVELOP: $body"
  if [ "$MODE" = "--dry-run" ]; then log "dry run: develop-rebase note only logged"; return 0; fi
  command -v gh >/dev/null || return 0
  num=$(gh issue list --repo "$GH_REPO" --state open --search "\"$DEVELOP_ISSUE_TITLE\" in:title" \
    --json number --jq '.[0].number' 2>/dev/null)
  if [ -n "${num:-}" ] && [ "$num" != "null" ]; then
    out=$(gh issue comment "$num" --repo "$GH_REPO" --body "$body" 2>&1) ||
      log "notify: could not comment on issue #$num: $out"
  else
    out=$(gh issue create --repo "$GH_REPO" --title "$DEVELOP_ISSUE_TITLE" --body "$body" 2>&1) ||
      log "notify: could not open a develop-rebase issue ($out)"
  fi
}

# ---------------------------------------------------------------- preflight

preflight() {
  local ok=0

  need() {
    if command -v "$1" >/dev/null; then
      log "  ok      $1"
    else
      log "  MISSING $1${2:+  ($2)}"
      ok=1
    fi
  }

  log "Tools:"
  need git; need curl; need flock; need gh "gh auth login"
  need node "needed to build the frontends"; need npm; need systemctl; need java "a JVM to run Gradle"

  # This build declares no Java toolchain, so Gradle compiles with the JVM it runs on. What matters
  # is therefore not whether *some* javac is on PATH but whether the home Gradle picks has one --
  # otherwise the build dies much later with "Toolchain installation ... does not provide the
  # required capabilities: [JAVA_COMPILER]". Resolve that home the way Gradle does.
  local jhome="" v
  if [ -n "${JAVA_HOME:-}" ]; then
    jhome=$JAVA_HOME
  elif command -v java >/dev/null; then
    jhome=$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")
  fi
  if [ -z "$jhome" ]; then
    log "  MISSING jdk    (no JAVA_HOME set and no java on PATH)"
    ok=1
  elif [ ! -x "$jhome/bin/javac" ]; then
    log "  FAILED  jdk    $jhome has no bin/javac, so it is a JRE and Gradle cannot compile with it"
    if command -v javac >/dev/null; then
      log "                 javac on PATH is $(readlink -f "$(command -v javac)") -- a different"
      log "                 installation; point JAVA_HOME at a home that owns it"
    else
      log "                 install a JDK, e.g. openjdk-25-jdk-headless"
    fi
    ok=1
  else
    v=$("$jhome/bin/javac" -version 2>&1 | head -1)
    if printf '%s' "$v" | grep -qE ' (2[1-9]|[3-9][0-9])'; then
      log "  ok      jdk    $v  ($jhome)"
    else
      log "  TOO OLD jdk    $v  ($jhome)  (JDK 21+ required)"
      ok=1
    fi
  fi

  log "GitHub:"
  if gh auth status >/dev/null 2>&1; then log "  ok      gh authenticated"; else log "  FAILED  gh not authenticated"; ok=1; fi
  # Forks have their issue tracker off by default, and without it a failing unattended run has no
  # way to tell anyone. Not fatal to the pipeline, but it is the difference between a failure you
  # hear about and one you do not.
  if [ "$(gh repo view "$GH_REPO" --json hasIssuesEnabled --jq .hasIssuesEnabled 2>/dev/null)" = "true" ]; then
    log "  ok      issues enabled, so failures can be reported"
  else
    log "  WARNING issues are disabled on $GH_REPO - failures will only reach the run log."
    log "          Enable with: gh repo edit $GH_REPO --enable-issues"
  fi

  log "Claude (CLAUDE_ASSIST=$CLAUDE_ASSIST):"
  # Not fatal: without Claude the pipeline still releases, exactly as it did before Claude was
  # added. Each release then says in its notes that the overlap review did not run.
  if [ "$CLAUDE_ASSIST" != "1" ]; then
    log "  note    disabled; no overlap review and no automatic conflict resolution"
  elif ! command -v "$CLAUDE_BIN" >/dev/null; then
    log "  WARNING $CLAUDE_BIN not found; releases will go out without the overlap review"
  elif [ "$("$CLAUDE_BIN" auth status 2>/dev/null | jq -r '.loggedIn' 2>/dev/null)" != "true" ]; then
    log "  WARNING $CLAUDE_BIN is not logged in (run 'claude auth login' as $(id -un))"
  else
    # claude-assist.sh refuses to run unless this is the claude.ai subscription; say so up front
    # rather than letting every release quietly go out unreviewed.
    local auth billing_var=""
    for v in ANTHROPIC_API_KEY ANTHROPIC_AUTH_TOKEN CLAUDE_CODE_USE_BEDROCK CLAUDE_CODE_USE_VERTEX CLAUDE_CODE_USE_FOUNDRY; do
      [ -n "${!v:-}" ] && billing_var=$v
    done
    auth=$("$CLAUDE_BIN" auth status 2>/dev/null | jq -r '"\(.authMethod)/\(.apiProvider) \(.subscriptionType // "")"' 2>/dev/null)
    if [ -n "$billing_var" ]; then
      log "  WARNING $billing_var is set, so Claude will refuse to run (it would bill API tokens);"
      log "          releases will go out without the overlap review until it is unset"
    elif [ "${auth%% *}" != "claude.ai/firstParty" ]; then
      log "  WARNING claude is authenticated as '$auth', not a claude.ai subscription; Claude will refuse to run"
    else
      log "  ok      $("$CLAUDE_BIN" --version 2>/dev/null | head -1), subscription (${auth#* }), model $CLAUDE_MODEL"
    fi
  fi
  command -v jq >/dev/null || { log "  MISSING jq  (needed to read Claude's verdicts)"; [ "$CLAUDE_ASSIST" = "1" ] && ok=1; }

  log "Repository:"
  git rev-parse --show-toplevel >/dev/null 2>&1 || { log "  FAILED  not a git repository"; ok=1; }
  git remote get-url upstream >/dev/null 2>&1 || { log "  FAILED  no 'upstream' remote"; ok=1; }
  git remote get-url origin   >/dev/null 2>&1 || { log "  FAILED  no 'origin' remote"; ok=1; }
  git rev-parse --verify --quiet "$WORK" >/dev/null || { log "  FAILED  no '$WORK' branch"; ok=1; }

  log "Config ($CONF):"
  [ -f "$CONF" ] && log "  ok      present" || log "  note    absent, using defaults - copy scripts/auto-release.conf.example"

  log "Service and paths:"
  if systemctl cat "$KOMGA_SERVICE" >/dev/null 2>&1; then
    log "  ok      $KOMGA_SERVICE"
  else
    log "  FAILED  $KOMGA_SERVICE not found"; ok=1
  fi
  if [ "$(id -u)" -eq 0 ]; then
    log "  ok      running as root"
  elif sudo -n systemctl show "$KOMGA_SERVICE" >/dev/null 2>&1; then
    log "  ok      passwordless sudo systemctl"
  else
    log "  FAILED  cannot run 'sudo -n systemctl' - see the sudoers line in auto-release.conf.example"
    ok=1
  fi
  [ -f "$KOMGA_JAR" ] && log "  ok      jar      $KOMGA_JAR" || { log "  FAILED  jar not found: $KOMGA_JAR"; ok=1; }
  [ -w "$(dirname "$KOMGA_JAR")" ] && log "  ok      writable $(dirname "$KOMGA_JAR")" || { log "  FAILED  cannot write $(dirname "$KOMGA_JAR") - run as root?"; ok=1; }
  [ -f "$KOMGA_CONFIG_DIR/database.sqlite" ] && log "  ok      database $KOMGA_CONFIG_DIR/database.sqlite" || { log "  FAILED  no database.sqlite in $KOMGA_CONFIG_DIR"; ok=1; }

  mkdir -p "$BACKUP_DIR" 2>/dev/null
  [ -w "$BACKUP_DIR" ] && log "  ok      backups  $BACKUP_DIR" || { log "  FAILED  cannot write $BACKUP_DIR"; ok=1; }

  log "Health endpoint:"
  if curl -fsS -o /dev/null -m 10 "$KOMGA_URL/" 2>/dev/null; then
    log "  ok      $KOMGA_URL responding"
  else
    log "  note    $KOMGA_URL not responding (fine if Komga is stopped)"
  fi

  log "Disk:"
  local jar_dir
  jar_dir=$(dirname "$KOMGA_JAR")
  if [ -d "$jar_dir" ]; then
    log "  $(df -h "$jar_dir" | tail -1)"
  else
    log "  skipped, $jar_dir does not exist yet"
  fi

  if [ "$ok" -eq 0 ]; then log "Preflight passed."; else log "Preflight found problems above."; fi
  return "$ok"
}

# ---------------------------------------------------------------- pipeline steps

# Moves onto the next upstream release, not the newest: every upstream release gets a fork
# release of its own, so the two release lists line up. main() loops this until caught up.
# The checkout here is not the only place the fork is worked on: commits are also pushed to origin
# from elsewhere, and nothing else brings them here. Without this a run builds whatever this
# checkout last had, and its push is then refused because origin has moved on underneath it.
#
# Whether origin moved is judged against what this checkout last knew of it, not against the local
# branch, because the local branch is allowed to be ahead: a rebase resolved by hand here, or a run
# whose push failed, leaves work that exists nowhere else and must not be thrown away. So:
#   origin unchanged                     -> keep the local branch, whatever it holds
#   origin moved, nothing local of ours  -> move the local branch to origin (backup branch first)
#   origin moved, and so did we          -> stop for a human; both sides have work the other lacks
sync_with_origin() {
  local old new head backup
  if [ -d "$(git rev-parse --git-path rebase-merge)" ] || [ -d "$(git rev-parse --git-path rebase-apply)" ]; then
    log "A rebase is in progress; leaving the checkout to the existing handling and not syncing with origin."
    return 0
  fi
  old=$(git rev-parse --verify --quiet "refs/remotes/origin/$WORK") || old=""
  log "Fetching origin ..."
  git fetch --quiet --tags origin "+refs/heads/$WORK:refs/remotes/origin/$WORK" || {
    notify_failure "Could not fetch \`$WORK\` from origin, so the run stopped before building: it would otherwise build without whatever was pushed there. Check the network and the tags (a fork tag that differs between here and origin makes the fetch refuse)."
    return 1
  }
  new=$(git rev-parse "refs/remotes/origin/$WORK")
  head=$(git rev-parse "$WORK")

  if [ "$new" = "$head" ] || git merge-base --is-ancestor "$new" "$head"; then
    return 0
  fi
  if [ -n "$old" ] && [ "$new" = "$old" ]; then
    log "origin/$WORK has not moved; keeping the local $WORK, which has work of its own on top."
    return 0
  fi
  if [ -n "$old" ] && [ "$head" != "$old" ] && ! git merge-base --is-ancestor "$head" "$new"; then
    notify_failure "\`$WORK\` has moved on origin since this checkout last saw it, and the checkout also has commits of its own that origin lacks, so neither can simply replace the other. The run stopped before building. Compare \`$WORK\` with \`origin/$WORK\` on $(hostname), keep what should survive, and push it."
    return 1
  fi
  if [ -z "$old" ] && ! git merge-base --is-ancestor "$head" "$new"; then
    notify_failure "This checkout has never seen \`origin/$WORK\`, and the two have diverged, so the run stopped rather than guess which to keep. Compare them on $(hostname) and push what should survive."
    return 1
  fi

  if ! git diff --quiet || ! git diff --cached --quiet; then
    notify_failure "\`origin/$WORK\` has new commits, but the checkout on $(hostname) has uncommitted changes, so it was not moved and the run stopped before building."
    return 1
  fi
  backup="backup/$WORK-$(date +%Y%m%d-%H%M%S)-before-origin"
  git branch "$backup" "$head" || return 1
  { git checkout --quiet "$WORK" && git reset --quiet --hard "$new"; } || return 1
  log "Moved $WORK to origin ($(git log -1 --format='%h %s' "$new")); the previous state is on $backup."
}

rebase_onto_next() {
  local rc version stopped files
  bash scripts/sync-release.sh --check; rc=$?
  case "$rc" in 0|1) ;; *) die "release check failed (exit $rc)" ;; esac
  release_context

  # Sitting on a release is not the same as having released it: a rebase that conflicted and was
  # resolved by hand leaves the branch on that release with no build of it anywhere. It has to be
  # released before moving on -- whether or not newer releases are waiting -- or the catch-up
  # would skip it. Only a version with no fork tag at all qualifies, so ordinary commits on a
  # released version are not shipped behind anyone's back.
  git checkout --quiet "$WORK" || die "cannot check out $WORK"
  version=$(grep '^version' gradle.properties | cut -d= -f2 | tr -d '[:space:]')
  if [ "$BASE_VERSION" = "$version" ] && [ -z "$(git tag -l "$version-ShabbyFork-build*")" ]; then
    TARGET_VERSION=$version
    log "On upstream $version but nothing has been released for it (rebase resolved by hand?); releasing it first."
    return 0
  fi

  if [ "$rc" -eq 0 ]; then
    log "Already on the latest upstream release and it has been released; nothing to do."
    return 10
  fi
  log "Taking upstream $TARGET_VERSION next (still to take, in order: $PENDING_RELEASES)."

  claude_on && review_overlap

  SYNC_DROP="$DROP_COMMITS" bash scripts/sync-release.sh; rc=$?
  if [ "$rc" -eq 2 ] && claude_on; then
    if resolve_conflicts; then
      rc=0
    else
      log "Claude did not resolve the conflict: $RESOLVE_REASON"
    fi
  fi
  case "$rc" in
    0) log "Rebased onto $TARGET_VERSION." ;;
    2)
      # sync-release leaves the rebase in progress on purpose; record what stopped it, then back
      # out so the checkout is left usable for whoever resolves it.
      stopped=$(git log -1 --format='`%h` %s' REBASE_HEAD 2>/dev/null || echo unknown)
      files=$(git diff --name-only --diff-filter=U | sed 's/^/- `/; s/$/`/')
      git rebase --abort 2>/dev/null
      notify_failure "Rebasing \`$WORK\` from **$BASE_VERSION** onto upstream **$TARGET_VERSION** hit conflicts, so the pipeline stopped before building. The branch is untouched and a backup branch was left behind.

Stopped on: $stopped
$(claude_on && printf '\nClaude did not resolve it automatically: %s\n' "$RESOLVE_REASON")
Conflicted files:
${files:-- (none listed)}

To resolve: run \`bash scripts/sync-release.sh\` (it rebases onto $TARGET_VERSION, the next release in order), fix the conflicts, \`git rebase --continue\`, then \`bash scripts/auto-release.sh\`. It sees $TARGET_VERSION has not been released yet and releases it, then carries on through any later releases, deploys the newest, and closes this issue."
      return 11
      ;;
    *) die "rebase failed (exit $rc)" ;;
  esac
}

# ---------------------------------------------------------------- Claude

claude_on() {
  [ "$CLAUDE_ASSIST" = "1" ] && [ -f "$CLAUDE_ASSIST_SH" ] && command -v "$CLAUDE_BIN" >/dev/null && command -v jq >/dev/null
}

# True if $1 is one of our feature commits on top of the current base: never an upstream commit,
# and never fork tooling (the "(fork)" scope), which no upstream release can make redundant.
droppable() {
  local c="$1" base
  base=$(git merge-base "$WORK" upstream/master) || return 1
  c=$(git rev-parse --verify --quiet "$c^{commit}") || return 1
  [ "$c" != "$base" ] && git merge-base --is-ancestor "$base" "$c" && git merge-base --is-ancestor "$c" "$WORK" &&
    ! git log -1 --format=%s "$c" | grep -qE '^[a-z]+\(fork\)'
}

# Asks Claude whether the release being taken already provides one of our features. Fully
# superseded features are dropped -- upstream wins -- and partial overlaps are left alone and
# raised for a human. Never fatal: if Claude cannot answer, the release goes out as before and
# its notes say the review did not run.
review_overlap() {
  local v n i entry commits ok c list body
  if ! v=$(bash "$CLAUDE_ASSIST_SH" overlap "$BASE_VERSION" "$TARGET_VERSION"); then
    log "WARNING: the overlap review did not run; releasing without it."
    RELEASE_NOTES_EXTRA+=$'\n\n> **Overlap review did not run** (Claude was unavailable, or refused to run because it would have billed API tokens), so this release was not checked for fork features upstream now provides.'
    return 0
  fi
  log "Overlap review: $(jq -r '.summary' <<< "$v")"

  n=$(jq '.superseded | length' <<< "$v")
  for ((i = 0; i < n; i++)); do
    entry=$(jq -c ".superseded[$i]" <<< "$v")
    commits=$(jq -r '.commits[]' <<< "$entry")
    ok=1
    for c in $commits; do droppable "$c" || { ok=0; log "overlap: refusing to drop $c (not one of our feature commits)"; }; done
    [ -n "$commits" ] || ok=0
    list=$(for c in $commits; do git log -1 --format='`%h` %s' "$c" 2>/dev/null || echo "\`$c\`"; done | sed 's/^/  - /')
    if [ "$ok" -eq 1 ]; then
      for c in $commits; do DROP_COMMITS+=" $(git rev-parse "$c")"; done
      body="**$(jq -r '.feature' <<< "$entry")** — upstream $TARGET_VERSION now provides it, so our commits were dropped (upstream wins):
$list
  Upstream: $(jq -r '.upstream_evidence' <<< "$entry")"
      RELEASE_NOTES_EXTRA+=$'\n\n### Dropped in favour of upstream\n\n'"$body"
      notify_overlap "Upstream **$TARGET_VERSION** fully provides a fork feature, so the pipeline dropped it.

$body

The commits are still on the \`backup/\` branch left by the sync script. Close this once you agree."
    else
      notify_overlap "Claude judged a fork feature superseded by upstream **$TARGET_VERSION**, but the commits it named failed the safety checks, so nothing was dropped.

**$(jq -r '.feature' <<< "$entry")**
$list
Upstream: $(jq -r '.upstream_evidence' <<< "$entry")"
    fi
  done

  n=$(jq '.partial | length' <<< "$v")
  for ((i = 0; i < n; i++)); do
    entry=$(jq -c ".partial[$i]" <<< "$v")
    list=$(jq -r '.commits[]' <<< "$entry" | while read -r c; do git log -1 --format='`%h` %s' "$c" 2>/dev/null || echo "\`$c\`"; done | sed 's/^/  - /')
    notify_overlap "Upstream **$TARGET_VERSION** partly overlaps a fork feature. Nothing was dropped; the release keeps our commits. Decide whether to keep, trim or drop them.

**$(jq -r '.feature' <<< "$entry")**
$list
Upstream: $(jq -r '.upstream_evidence' <<< "$entry")
What upstream lacks: $(jq -r '.what_upstream_lacks' <<< "$entry")"
  done
}

# With the rebase stopped on conflicts, lets Claude resolve them -- one stop at a time, since
# continuing can stop again on a later commit -- and accepts a resolution only if Claude calls it
# safe AND it checks out here: only the conflicted files changed, no markers left, no tests
# involved, and only both-sides-modified conflicts (never a delete/modify, which is a judgement).
# On any doubt it returns 1 with RESOLVE_REASON set, and the caller aborts as before.
RESOLVE_REASON=""
resolve_conflicts() {
  local attempts=0 files status_before status_after v stopped rebase_dir
  rebase_dir=$(git rev-parse --git-path rebase-merge)
  while [ -d "$rebase_dir" ]; do
    attempts=$((attempts + 1))
    [ "$attempts" -le "$CLAUDE_MAX_CONFLICTS" ] || { RESOLVE_REASON="more than $CLAUDE_MAX_CONFLICTS conflicted commits"; return 1; }
    files=$(git diff --name-only --diff-filter=U)
    [ -n "$files" ] || { RESOLVE_REASON="the rebase stopped, but not on a conflict"; return 1; }
    stopped=$(git log -1 --format='`%h` %s' REBASE_HEAD)

    if git status --porcelain | grep -qE '^(DD|AU|UD|UA|DU|AA) '; then
      RESOLVE_REASON="a delete/add conflict, which needs a decision rather than a merge"; return 1
    fi
    if printf '%s\n' "$files" | grep -qE '(^|/)src/test/|(^|/)tests?/|\.(test|spec)\.[jt]sx?$'; then
      RESOLVE_REASON="the conflict is in a test file, which is never resolved automatically"; return 1
    fi

    status_before=$(git status --porcelain | grep -vF -f <(printf '%s\n' "$files"))
    if ! v=$(bash "$CLAUDE_ASSIST_SH" resolve "$BASE_VERSION" "$TARGET_VERSION"); then
      RESOLVE_REASON="Claude was unavailable, refused to run (API billing), or returned no verdict"; return 1
    fi
    if [ "$(jq -r '.safe and .resolved' <<< "$v")" != "true" ]; then
      RESOLVE_REASON="Claude judged it unsafe: $(jq -r '.reason_if_unsafe // .summary' <<< "$v")"; return 1
    fi
    # Trust, but verify: the verdict is only a claim about the working tree.
    if printf '%s\n' "$files" | xargs grep -lE '^(<<<<<<<|>>>>>>>)( |$)|^=======$' 2>/dev/null | grep -q .; then
      RESOLVE_REASON="Claude reported success but conflict markers remain"; return 1
    fi
    status_after=$(git status --porcelain | grep -vF -f <(printf '%s\n' "$files"))
    if [ "$status_before" != "$status_after" ]; then
      RESOLVE_REASON="Claude changed files outside the conflict"; return 1
    fi

    log "Claude resolved the conflict on $stopped: $(jq -r '.summary' <<< "$v")"
    RELEASE_NOTES_EXTRA+=$'\n\n### Rebase conflict resolved automatically\n\n'"Stopped on $stopped, in $(printf '%s\n' "$files" | sed 's/.*/`&`/' | paste -sd' ').
$(jq -r '.summary' <<< "$v")"
    printf '%s\n' "$files" | xargs git add -- || { RESOLVE_REASON="git add failed"; return 1; }
    GIT_EDITOR=true git rebase --continue >/dev/null 2>&1
  done
  RESOLVE_REASON=""
  return 0
}

# Stock Komga of the same version must always be able to run on our database.sqlite and
# tasks.sqlite, and Flyway refuses to start on a history entry it does not ship. So the fork
# never adds, edits or removes an upstream migration; fork schema lives in shabbyfork.sqlite,
# under komga/src/flyway/resources/shabbyfork. Checked against the release tag we build on.
check_upstream_schema_untouched() {
  local tag changed
  tag=$(grep '^version' gradle.properties | cut -d= -f2 | tr -d '[:space:]')
  changed=$(git diff --name-only "$tag" HEAD -- komga/src/flyway/resources/db komga/src/flyway/resources/tasks komga/src/flyway/kotlin) || return 1
  [ -z "$changed" ] && return 0
  log "ERROR: the fork changes upstream's database migrations, so stock Komga could not run on its database:"
  printf '%s\n' "$changed" | sed 's/^/         /'
  return 1
}

build_and_test() {
  local wlog rc
  log "Checking the fork leaves upstream's database schema alone ..."
  check_upstream_schema_untouched || return 1

  log "Building frontends ..."
  wlog=$(mktemp)
  ( cd komga-webui && npm ci --no-audit --no-fund && npm run build ) 2>&1 | tee "$wlog"
  rc=$?
  if [ "$rc" -ne 0 ]; then rm -f "$wlog"; return 1; fi
  # The legacy webui's type check has never completed on any machine we have: its worker exhausts
  # its heap and is killed, after which webpack prints DONE and exits 0 regardless. Raising the
  # limit moves the ceiling but not the outcome (4 GB and 8 GB both die), so this is reported on
  # every build rather than silently passing -- and not treated as a release blocker, because it
  # predates the pipeline and would otherwise block every release forever. See CLAUDE.md.
  if grep -q 'Issues checking service aborted' "$wlog"; then
    log "WARNING: webui bundle built WITHOUT type checking (checker ran out of heap, known issue)."
  fi
  rm -f "$wlog"
  ( cd next-ui && npm ci --no-audit --no-fund && npm run build:with-i18n ) || return 1

  # Never inherit a running daemon. It caches its probe of the JDK it was started with, so a daemon
  # from before a JDK was installed keeps insisting the home has no compiler, and the build fails on
  # a machine where javac is demonstrably present.
  ./gradlew --stop >/dev/null 2>&1 || true

  # bootJar never removes an older jar, and find_built_jar must not pick up a previous build of the
  # same upstream version: it would be re-tagged under its old number, or published as new.
  rm -f komga/build/libs/komga-*.jar

  log "Building jar ..."
  ./gradlew :komga:webuiCopyIndex :komga:nextuiCopyIndex :komga:bootJar --console=plain || return 1

  log "Testing ..."
  ./gradlew :komga:test ktlintCheck --console=plain || return 1
}

# The build number lives in the jar's name, and it comes from the tags that already exist, so the
# jar has to be built before the tag is created or the number would always be one ahead.
find_built_jar() {
  local version jar
  version=$(grep '^version' gradle.properties | cut -d= -f2 | tr -d '[:space:]')
  jar=$(ls -1 "komga/build/libs/komga-$version-ShabbyFork-build"*.jar 2>/dev/null | head -1)
  [ -n "$jar" ] || return 1
  printf '%s' "$jar"
}

# Every release but the newest is published as not-latest, so a run that catches up on several
# upstream releases leaves GitHub's "Latest" on the newest one rather than on whichever was last.
publish_release() {
  local jar="$1" tag="$2" version="$3" latest="$4" upstream_notes
  upstream_notes="https://github.com/gotson/komga/releases/tag/$version"

  git push --force-with-lease origin "$WORK" || return 1
  git tag -a "$tag" -m "ShabbyFork build on Komga $version" || return 1
  git push origin "$tag" || return 1

  gh release create "$tag" --repo "$GH_REPO" --title "$tag" --latest="$latest" --notes "$(cat <<EOF
Built automatically from upstream **Komga $version** with the ShabbyFork patches on top. No
unreleased upstream code is included: this is exactly the $version release plus our changes.

The server reports its version as \`v$tag\`.

Upstream's own release notes: $upstream_notes

See [FORK_CHANGELOG.md](https://github.com/$GH_REPO/blob/$WORK/FORK_CHANGELOG.md) for what this
fork adds, including which build each change first shipped in.$RELEASE_NOTES_EXTRA
EOF
)" "$jar" || return 1
}

# ---------------------------------------------------------------- deploy

# The databases run in WAL mode, so `database.sqlite` is only part of the story. A clean
# shutdown checkpoints the -wal away, but a stop that times out and gets killed leaves
# committed transactions in it. Worse, restoring a database while a newer -wal is still lying
# next to it lets SQLite replay that foreign WAL onto it, so the sidecars have to travel with
# the database in both directions.
backup_sqlite() {
  local dir="$1" name="$2" side
  [ -f "$KOMGA_CONFIG_DIR/$name" ] || return 0
  cp -p "$KOMGA_CONFIG_DIR/$name" "$dir/" || return 1
  for side in -wal -shm; do
    [ -f "$KOMGA_CONFIG_DIR/$name$side" ] && { cp -p "$KOMGA_CONFIG_DIR/$name$side" "$dir/" || return 1; }
  done
  return 0
}

restore_sqlite() {
  local dir="$1" name="$2" side
  [ -f "$dir/$name" ] || return 0
  rm -f "$KOMGA_CONFIG_DIR/$name-wal" "$KOMGA_CONFIG_DIR/$name-shm"
  cp -p "$dir/$name" "$KOMGA_CONFIG_DIR/$name" || return 1
  for side in -wal -shm; do
    [ -f "$dir/$name$side" ] && { cp -p "$dir/$name$side" "$KOMGA_CONFIG_DIR/$name$side" || return 1; }
  done
  return 0
}

deploy() {
  local jar="$1" stamp backup
  stamp=$(date +%Y%m%d-%H%M%S)
  backup="$BACKUP_DIR/$stamp"
  mkdir -p "$backup" || return 1

  log "Stopping $KOMGA_SERVICE ..."
  systemctl_cmd stop "$KOMGA_SERVICE" || return 1

  # A clean stop checkpoints the WAL into the database and removes the sidecars, so normally
  # there is nothing but database.sqlite to copy. A sidecar still being here means the stop was
  # cut short by its systemd timeout, which is the one case where copying the database alone
  # would produce a backup that is not just stale but unreadable.
  if [ -f "$KOMGA_CONFIG_DIR/database.sqlite-wal" ] || [ -f "$KOMGA_CONFIG_DIR/tasks.sqlite-wal" ] || [ -f "$KOMGA_CONFIG_DIR/shabbyfork.sqlite-wal" ]; then
    log "NOTE: a -wal is still present after stopping $KOMGA_SERVICE, so the shutdown was not clean."
    log "      Backing the sidecars up with their databases. Consider raising TimeoutStopSec."
  fi

  # With the service down the SQLite files are quiescent, so a plain copy is consistent.
  log "Backing up jar and databases to $backup ..."
  cp -p "$KOMGA_JAR" "$backup/" || return 1
  backup_sqlite "$backup" database.sqlite || return 1
  backup_sqlite "$backup" tasks.sqlite || return 1
  # The fork's own data, kept out of database.sqlite so stock Komga can run on it. Absent before
  # the first jar that creates it, which backup_sqlite and restore_sqlite both allow for.
  backup_sqlite "$backup" shabbyfork.sqlite || return 1

  # Keep the versioned jar alongside the live one, so the jar folder stays a history of what
  # has run and a manual rollback is just a copy. Installing the jar that is already in place is
  # a no-op rather than an error, which is what lets --deploy-only rehearse this path harmlessly.
  if [ "$(readlink -f "$jar")" = "$(readlink -f "$KOMGA_JAR")" ]; then
    log "Installing: $(basename "$jar") is already the jar in place, nothing to copy."
  else
    log "Installing $(basename "$jar") ..."
    cp -p "$jar" "$(dirname "$KOMGA_JAR")/" || return 1
    cp -p "$jar" "$KOMGA_JAR" || return 1
  fi

  log "Starting $KOMGA_SERVICE ..."
  systemctl_cmd start "$KOMGA_SERVICE" || { rollback "$backup"; return 2; }

  if wait_healthy; then
    log "Healthy."
    prune_backups
    return 0
  fi

  log "Did not come up healthy within ${HEALTH_TIMEOUT}s; rolling back."
  rollback "$backup"
  return 2
}

# Migrations on a large library can take a while, so this waits rather than probing once.
wait_healthy() {
  local deadline=$((SECONDS + HEALTH_TIMEOUT))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if curl -fsS -o /dev/null -m 10 "$KOMGA_URL/" 2>/dev/null; then return 0; fi
    sleep 10
  done
  return 1
}

rollback() {
  local backup="$1"
  log "ROLLBACK from $backup"
  systemctl_cmd stop "$KOMGA_SERVICE" 2>/dev/null
  cp -p "$backup/$(basename "$KOMGA_JAR")" "$KOMGA_JAR" || log "rollback: could not restore jar"
  restore_sqlite "$backup" database.sqlite || log "rollback: could not restore database.sqlite"
  restore_sqlite "$backup" tasks.sqlite || log "rollback: could not restore tasks.sqlite"
  restore_sqlite "$backup" shabbyfork.sqlite || log "rollback: could not restore shabbyfork.sqlite"
  systemctl_cmd start "$KOMGA_SERVICE" 2>/dev/null
  if wait_healthy; then log "Rolled back and healthy again."; else log "ROLLED BACK BUT STILL UNHEALTHY - needs a human."; fi
}

prune_backups() {
  local n
  n=$(ls -1d "$BACKUP_DIR"/*/ 2>/dev/null | wc -l)
  [ "$n" -gt "$KEEP_BACKUPS" ] || return 0
  ls -1d "$BACKUP_DIR"/*/ | sort | head -n "$((n - KEEP_BACKUPS))" | while read -r d; do
    log "Pruning old backup $d"
    rm -rf "$d"
  done
}

# What a failing pass should say about the passes before it in the same run: either nothing
# shipped, or which releases did and that production is being moved onto the newest of them.
released_note() {
  if [ -n "$1" ]; then
    printf 'Earlier in this run %s was released, so production is being upgraded to that instead. ' "$1"
  else
    printf 'Nothing was released and production was not touched. '
  fi
}

# ---------------------------------------------------------------- fork-only release

# The nightly run only ever releases on a new upstream release; our own commits on an upstream
# release we have already shipped are never released behind anyone's back. This is how they ship:
# started by a human, and otherwise exactly the nightly path -- same tests, the next build number,
# a GitHub release, and the same stop/backup/deploy/rollback.
release_fork() {
  local version last range commits jar tag rc
  git checkout --quiet "$WORK" || die "cannot check out $WORK"
  release_context
  version=$(grep '^version' gradle.properties | cut -d= -f2 | tr -d '[:space:]')
  TARGET_VERSION=$version
  if [ "$BASE_VERSION" != "$version" ]; then
    notify_failure "\`--release-fork\` needs \`$WORK\` to sit on an upstream release tag, but it is built on $BASE_VERSION while gradle.properties says $version. Nothing was built."
    return 1
  fi

  last=$(git tag -l "$version-ShabbyFork-build*" --sort=-v:refname | head -1)
  if [ -n "$last" ] && [ "$(git rev-parse "$last^{commit}")" = "$(git rev-parse "$WORK")" ]; then
    log "$WORK is exactly $last; nothing new to release."
    return 0
  fi
  if [ -n "$last" ] && git merge-base --is-ancestor "$last" "$WORK"; then range="$last..$WORK"; else range="$version..$WORK"; fi
  commits=$(git log --reverse --format='- %s' "$range")
  [ -n "$PENDING_RELEASES" ] && log "Note: upstream releases are waiting ($PENDING_RELEASES); this releases the current base only, the nightly run takes those."
  RELEASE_NOTES_EXTRA="

**Fork-only release.** No upstream change: this is upstream $version again, with fork commits ${last:+not in $last}${last:-not released before}:

$commits"

  if ! build_and_test; then
    notify_failure "\`--release-fork\`: build or tests failed on upstream **$version**. Nothing was tagged, published or deployed."
    return 1
  fi
  jar=$(find_built_jar) || { notify_failure "\`--release-fork\`: the build reported success but no jar was found."; return 3; }
  tag="$(basename "$jar" .jar | sed "s/^komga-//")"
  log "Built $jar (tag $tag)"

  if ! publish_release "$jar" "$tag" "$version" true; then
    notify_failure "\`--release-fork\`: built and tested **$tag**, but publishing the GitHub release failed. Nothing was deployed."
    return 1
  fi
  log "Released $tag"

  deploy "$jar"; rc=$?
  case "$rc" in
    0) notify_success "Released **$tag** (fork-only) and upgraded production to it. Health check passed."; return 0 ;;
    2) notify_failure "Released **$tag** (fork-only), but production did not come up healthy and was rolled back to the previous jar **and database**."; return 2 ;;
    *) notify_failure "Released **$tag** (fork-only), but the deploy step failed before it could swap anything. Production should be untouched - check \`systemctl status $KOMGA_SERVICE\`."; return 3 ;;
  esac
}

# ---------------------------------------------------------------- develop test deploy

# Build the develop branch, run the full test/ktlint gate, and upgrade only this server to it.
# Deliberately touches NO GitHub release machinery: no tag, no push, no `gh release`, no release
# notes. It is a private "see my unreleased work running on the box" deploy. Releasing stays the
# job of the ShabbyFork branch (nightly run / --release-fork) once develop is merged into it.
#
# The server is only a consumer of develop, so it fast-forwards the local branch to origin/develop
# when it can and otherwise builds whatever is checked out -- it never discards local commits and
# never rewrites a diverged branch on its own.
sync_develop() {
  local has_origin=0
  if git remote get-url origin >/dev/null 2>&1; then
    has_origin=1
    log "Fetching origin/$DEVELOP ..."
    git fetch --quiet origin "+refs/heads/$DEVELOP:refs/remotes/origin/$DEVELOP" 2>/dev/null ||
      log "could not fetch origin/$DEVELOP (using whatever is here)."
  fi

  # First run on a checkout that has never built develop: create the local branch from origin.
  if ! git rev-parse --verify --quiet "$DEVELOP" >/dev/null; then
    if [ "$has_origin" = 1 ] && git rev-parse --verify --quiet "origin/$DEVELOP" >/dev/null; then
      git checkout --quiet -b "$DEVELOP" "origin/$DEVELOP" || die "cannot create $DEVELOP from origin"
      log "Created local $DEVELOP tracking origin ($(git log -1 --format='%h %s' "$DEVELOP"))."
      return 0
    fi
    die "no '$DEVELOP' branch here or on origin to build"
  fi

  git checkout --quiet "$DEVELOP" || die "cannot check out $DEVELOP"
  [ "$has_origin" = 1 ] || { log "No 'origin' remote; building the local $DEVELOP as-is."; return 0; }
  git rev-parse --verify --quiet "origin/$DEVELOP" >/dev/null || { log "origin has no '$DEVELOP'; building the local $DEVELOP as-is."; return 0; }

  local head new
  head=$(git rev-parse "$DEVELOP")
  new=$(git rev-parse "refs/remotes/origin/$DEVELOP")
  [ "$head" = "$new" ] && return 0
  if git merge-base --is-ancestor "$new" "$head"; then
    log "Local $DEVELOP is ahead of origin; building the local commits."
    return 0
  fi
  if ! git merge-base --is-ancestor "$head" "$new"; then
    die "local $DEVELOP and origin/$DEVELOP have diverged; reconcile them by hand before deploying."
  fi
  if ! git diff --quiet || ! git diff --cached --quiet; then
    die "origin/$DEVELOP is ahead but the checkout has uncommitted changes; not fast-forwarding."
  fi
  git reset --quiet --hard "$new" || die "could not fast-forward $DEVELOP to origin"
  log "Fast-forwarded $DEVELOP to origin ($(git log -1 --format='%h %s' "$new"))."
}

deploy_develop() {
  local jar rc version workref
  sync_develop
  version=$(grep '^version' gradle.properties | cut -d= -f2 | tr -d '[:space:]')

  # Defence in depth against the drift the nightly run's rebase_develop prevents: if develop does
  # not contain the release branch, it is sitting on an older upstream base, so this would build --
  # and downgrade this server to -- a version behind production. Best-effort, using whatever WORK
  # ref is already here (no fetch); only a warning, since building old develop may be intended.
  workref=""
  for workref in "refs/remotes/origin/$WORK" "refs/heads/$WORK"; do
    git rev-parse --verify --quiet "$workref" >/dev/null && break || workref=""
  done
  if [ -n "$workref" ] && ! git merge-base --is-ancestor "$workref" "$DEVELOP"; then
    log "WARNING: $DEVELOP does not contain $workref, so it is likely on an older upstream base than the release branch -- this may build/deploy a version behind production. To update: git checkout $DEVELOP && git rebase origin/$WORK (then push --force-with-lease origin $DEVELOP)."
  fi

  log "Building and testing $DEVELOP (upstream base $version) -- no release will be made."

  if ! build_and_test; then
    log "ERROR: build or tests failed on \`$DEVELOP\`. Nothing was deployed; the server is untouched."
    return 1
  fi
  jar=$(find_built_jar) || { log "ERROR: the build reported success but no jar was found."; return 3; }
  log "Built $jar"

  deploy "$jar"; rc=$?
  case "$rc" in
    0) log "Upgraded this server to $(basename "$jar") from \`$DEVELOP\`. No release was made. Health check passed." ;;
    2) log "ERROR: the server did not come up healthy on the \`$DEVELOP\` build and was rolled back to the previous jar AND database." ;;
    *) log "ERROR: the deploy step failed before swapping anything; the server should be untouched. Check: systemctl status $KOMGA_SERVICE" ;;
  esac
  return "$rc"
}

# ---------------------------------------------------------------- keep develop on the new base

# After a nightly pass has released and deployed, WORK sits on a newer upstream base than develop.
# Replay develop's own commits onto the new WORK tip so develop follows -- otherwise it strands
# them on the superseded base (see the "Keeping develop current" note at the top). Called only on
# the clean success path, so WORK here is the freshly built, pushed release tip.
#
# origin is the source of truth for develop (it is worked on elsewhere and pushed), so the rebase
# runs from origin/develop; a stale local develop behind origin is just replaced. A local develop
# that holds commits origin lacks is never touched -- that is unpushed work, left for a human. A
# conflict, a diverged local branch, or a failed push all abort cleanly and open DEVELOP_ISSUE_TITLE
# without disturbing the release that already shipped. Returns 0 when develop is current (whether it
# needed a rebase or not), non-zero when a human must step in (already notified).
rebase_develop() {
  local devref backup
  [ "$MODE" = "--dry-run" ] && { log "dry run: not rebasing $DEVELOP"; return 0; }
  git rev-parse --verify --quiet "refs/heads/$WORK" >/dev/null || return 0

  git fetch --quiet origin "+refs/heads/$DEVELOP:refs/remotes/origin/$DEVELOP" 2>/dev/null || true

  if git rev-parse --verify --quiet "refs/remotes/origin/$DEVELOP" >/dev/null; then
    devref="refs/remotes/origin/$DEVELOP"
    # Protect unpushed local develop work: if a local develop exists and is not fully contained in
    # origin/develop, it has commits that live nowhere else -- do not rebase over them.
    if git rev-parse --verify --quiet "refs/heads/$DEVELOP" >/dev/null &&
       ! git merge-base --is-ancestor "$DEVELOP" "refs/remotes/origin/$DEVELOP"; then
      notify_develop "Local \`$DEVELOP\` on $(hostname) has commits that \`origin/$DEVELOP\` does not, so the pipeline did not rebase it onto the new \`$WORK\` base automatically (it never discards local commits). The release shipped fine. Reconcile \`$DEVELOP\` with origin by hand, then: git checkout $DEVELOP && git rebase origin/$WORK && git push --force-with-lease origin $DEVELOP."
      return 1
    fi
  elif git rev-parse --verify --quiet "refs/heads/$DEVELOP" >/dev/null; then
    devref="refs/heads/$DEVELOP"
  else
    log "No '$DEVELOP' branch here or on origin; nothing to keep current."
    return 0
  fi

  # Already contains the new WORK tip (e.g. just merged, or no fork commits of its own): current.
  if git merge-base --is-ancestor "$WORK" "$devref"; then
    log "$DEVELOP already contains $WORK; no rebase needed."
    return 0
  fi

  if ! git diff --quiet || ! git diff --cached --quiet; then
    notify_develop "Wanted to rebase \`$DEVELOP\` onto the new \`$WORK\` base, but the checkout on $(hostname) has uncommitted changes, so it was left alone. The release shipped fine. Rebase by hand: git checkout $DEVELOP && git rebase origin/$WORK && git push --force-with-lease origin $DEVELOP."
    return 1
  fi

  log "Rebasing $DEVELOP onto $WORK to follow the new upstream base ..."
  backup="backup/$DEVELOP-$(date +%Y%m%d-%H%M%S)-before-rebase"
  git branch -f "$backup" "$devref" || true
  git checkout --quiet -B "$DEVELOP" "$devref" || { log "could not check out $DEVELOP"; return 1; }

  if GIT_EDITOR=true git rebase "$WORK" >/dev/null 2>&1; then
    if git push --force-with-lease origin "$DEVELOP"; then
      log "Rebased $DEVELOP onto $WORK and pushed it (previous state on $backup)."
      git checkout --quiet "$WORK" 2>/dev/null || true
      return 0
    fi
    notify_develop "Rebased \`$DEVELOP\` onto the new \`$WORK\` base, but pushing it to origin failed -- \`origin/$DEVELOP\` likely moved meanwhile. The rebased branch is local on $(hostname) (previous state on \`$backup\`); push it by hand. The release shipped fine."
    git checkout --quiet "$WORK" 2>/dev/null || true
    return 1
  fi

  git rebase --abort 2>/dev/null
  git checkout --quiet "$WORK" 2>/dev/null || true
  notify_develop "\`$DEVELOP\` could not be rebased onto the new \`$WORK\` base automatically (conflicts), so it still sits on the old upstream base. The release shipped fine, but until \`$DEVELOP\` is rebased, \`--develop\` will build the superseded version and \`$DEVELOP\` cannot fast-forward into \`$WORK\`. Resolve on $(hostname): git checkout $DEVELOP && git rebase origin/$WORK (fix conflicts, git rebase --continue), then git push --force-with-lease origin $DEVELOP."
  return 1
}

# ---------------------------------------------------------------- main

main() {
  local mode="${1:-run}" rc jar tag version
  MODE=$mode

  load_config
  cd "$(git rev-parse --show-toplevel)" || die "not in a git repository"

  case "$mode" in
    --preflight) preflight; exit $? ;;
    --check)     bash scripts/sync-release.sh --check; exit $? ;;
  esac

  preflight || die "preflight failed; fix the above first"

  # --deploy-only touches no git state, and --develop syncs its own branch, so only the modes that
  # build the ShabbyFork release branch sync it with origin first.
  if [ "$mode" != "--deploy-only" ] && [ "$mode" != "--develop" ]; then
    sync_with_origin || exit 1
  fi

  if [ "$CLAUDE_ASSIST" = "1" ] && [ -f scripts/claude-assist.sh ]; then
    CLAUDE_ASSIST_SH=$(mktemp --suffix=-claude-assist.sh) && cp scripts/claude-assist.sh "$CLAUDE_ASSIST_SH" &&
      trap 'rm -f "$CLAUDE_ASSIST_SH"' EXIT
  fi

  # Exercises the riskiest and least testable part of the pipeline against the jar that is
  # already installed: a real stop, a real backup, a real start and a real health check, with
  # nothing actually changed. Worth running once before trusting the timer.
  if [ "$mode" = "--deploy-only" ]; then
    log "Deploy rehearsal using the installed jar: $KOMGA_JAR"
    deploy "$KOMGA_JAR"; rc=$?
    case "$rc" in
      0) log "Deploy path is sound: stop, backup, install, start and health check all passed."; exit 0 ;;
      2) notify_failure "A deploy rehearsal (\`--deploy-only\`) failed its health check and was rolled back. The jar was unchanged, so this points at the service or the health check rather than at a build."; exit 2 ;;
      *) die "deploy rehearsal failed before it changed anything" ;;
    esac
  fi

  if [ "$mode" = "--develop" ]; then
    deploy_develop
    exit $?
  fi

  if [ "$mode" = "--release-fork" ]; then
    release_fork
    exit $?
  fi

  local released="" jar_out="" fail_rc=0 more dry_note=""
  [ "$mode" = "--dry-run" ] && dry_note=" during a \`--dry-run\` rehearsal"

  # One upstream release per pass, oldest first, each built, tested and released on its own.
  # Only the newest one released is deployed: Komga's migrations are cumulative, so stepping the
  # server through each intermediate version would only add downtime. A dry run takes a single
  # step, since its rebases are never tagged and would otherwise be retaken forever.
  while :; do
    RELEASE_NOTES_EXTRA="" DROP_COMMITS=""
    rebase_onto_next; rc=$?
    case "$rc" in
      0)  ;;
      10)
        # A dry run is a rehearsal, so it builds and tests even when there is nothing new to take.
        [ "$mode" = "--dry-run" ] || break
        log "Nothing new upstream; rehearsing the build and tests anyway."
        ;;
      11) fail_rc=1; break ;;
      *)  exit 3 ;;
    esac

    version=$(grep '^version' gradle.properties | cut -d= -f2 | tr -d '[:space:]')

    if ! build_and_test; then
      notify_failure "Build or tests failed on upstream **$version**${dry_note}. $(released_note "$released")If a rebase did happen, the pre-rebase state is on the \`backup/\` branch left by the sync script."
      fail_rc=1; break
    fi

    jar=$(find_built_jar) || {
      notify_failure "The build reported success but no jar matching komga-$version-ShabbyFork-build*.jar was found. $(released_note "$released")"
      fail_rc=3; break
    }
    tag="$(basename "$jar" .jar | sed "s/^komga-//")"
    log "Built $jar (tag $tag)"

    if [ "$mode" = "--dry-run" ]; then
      log "Dry run: stopping before tag, push, release and deploy."
      exit 0
    fi

    more=$(bash scripts/sync-release.sh --pending 2>/dev/null | head -1)
    if ! publish_release "$jar" "$tag" "$version" "$([ -z "$more" ] && echo true || echo false)"; then
      notify_failure "Built and tested **$tag**, but publishing the GitHub release failed. $(released_note "$released")"
      fail_rc=1; break
    fi
    log "Released $tag"
    released="${released:+$released, }**$tag**"
    jar_out=$jar

    [ -n "$more" ] || break
  done

  [ -n "$jar_out" ] || exit "$fail_rc"

  deploy "$jar_out"; rc=$?
  case "$rc" in
    0)
      if [ "$fail_rc" -ne 0 ]; then
        # The failure is already reported; this keeps the issue open but says production moved.
        notify_failure "Production was upgraded to the newest build this run did release, $(basename "$jar_out" .jar | sed 's/^komga-//'). Health check passed. The failure above still needs resolving."
        exit "$fail_rc"
      fi
      # WORK has moved to a new base, so bring develop along (own issue on failure; release stands).
      if rebase_develop; then
        notify_success "Released $released and upgraded production to the newest of them, and rebased \`$DEVELOP\` onto it. Health check passed."
      else
        notify_success "Released $released and upgraded production to the newest of them. Health check passed. NOTE: \`$DEVELOP\` could not be advanced automatically -- see the open \"$DEVELOP_ISSUE_TITLE\" issue."
      fi
      exit 0
      ;;
    2) notify_failure "Released $released, but production did not come up healthy and was rolled back to the previous jar **and database**. The releases themselves are fine; the server is back on the old build."; exit 2 ;;
    *) notify_failure "Released $released, but the deploy step failed before it could swap anything. Production should be untouched - check \`systemctl status $KOMGA_SERVICE\`."; exit 3 ;;
  esac
}

exec 9>"$LOCK" || die "cannot open lock file $LOCK"
flock -n 9; lock_rc=$?
if [ "$lock_rc" -ne 0 ]; then
  # Exit 1 means another run holds the lock, which is a normal no-op. Anything else -- 127, flock
  # not installed, above all -- means the lock never worked, and treating that as "already running"
  # would report every unattended night as a quiet success while doing nothing at all.
  [ "$lock_rc" -eq 1 ] || die "flock failed (exit $lock_rc); cannot guarantee a single instance"
  echo "another run is in progress"
  exit 0
fi

main "${1:-run}"
