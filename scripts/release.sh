#!/bin/sh
# release.sh - build, verify and publish an app-launcher release from this machine (no GitHub Actions needed).
# (Windows: scripts\release.cmd runs this very script through Git for Windows' bash - same steps, same options.)
#
# A release is the launcher, the web console (DESIGN 9.7) and the app integration library at one version: pom.xml, the
# <parent> of launcher/pom.xml, console/pom.xml and dist/pom.xml (the install zip), and integration/pom.xml (which has
# no parent on purpose, DESIGN 9.5) all carry the same <version>. The launcher does not update itself (DESIGN 1.3):
# operators install the zip by hand (docs/INSTALLATION.md) and apps vendor the library jar + pom
# (docs/JAVA-APP-INTEGRATION.md). The console is an app the launcher runs: its update source is this very release
# (the console jar + .sha256), so installed consoles see it through the launcher's normal update.
#
# What it does, in this order:
#   1. preflight   checked first, before anything else: the current branch is main (releases are made from main only),
#                  nothing is uncommitted (no modified, staged or untracked files) and no merge / rebase / cherry-pick /
#                  revert / bisect is in progress. Then: not behind origin, tag not taken, the five poms agree on the
#                  version, Maven (./mvnw first) + Java 21, gh logged in. Nothing has been changed yet - a failure here
#                  costs nothing.
#   2. build       sets the release version in the five poms and runs "mvn clean package" with ALL tests - the scenario
#                  tests too (@Tag("scenario"): real child processes, about a minute), even if test.excludedGroups is set
#                  elsewhere - unless -st/--skip-test. A failure puts the poms back.
#   3. verify      the launcher jar must say Implementation-Version <v> and Main-Class com.applauncher.Main; the console
#                  jar must say <v> both in its manifest and in META-INF/build-info.properties at the jar root (the
#                  launcher's update check reads it there) and start com.applauncher.console.ConsoleApplication; the
#                  install zip must hold launcher.cmd, launcher.sh, that very launcher jar and that very console jar at
#                  console/versions/<v>/; the library jar must say <v> and carry its Spring Boot auto-configuration; the
#                  library pom must say <v> and have no <parent>. Writes target/release/:
#                    app-launcher-<v>-install.zip         what operators install (the wrappers, the launcher, the console)
#                    app-launcher-<v>.jar                 the launcher alone - an upgrade replaces only this file
#                    app-launcher-console-<v>.jar         the web console - installed consoles update from it (update.source=github)
#                    app-launcher-console-<v>.jar.sha256  its checksum, which the launcher's update requires next to the jar
#                    app-launcher-integration-<v>.jar     the library apps depend on
#                    app-launcher-integration-<v>.pom     its pom (integration/pom.xml), named for a file-based Maven repository
#                    SHA256SUMS                           sha256sum format, one line per file above ("sha256sum -c SHA256SUMS")
#   4. git         commit "release: v<v>" (skipped when the poms already say <v>), annotated tag v<v>, then bump the poms
#                  to the next -SNAPSHOT and commit that (so later builds do not pass for the release).
#   5. publish     pushes the branch and the tag, creates the GitHub release as a DRAFT with its seven files and publishes
#                  it once the upload is done, so nobody can see a half-uploaded release.
#
#   With --pr (the branch only accepts pull requests) steps 4-5 change: the commits go on a new branch release/<v>
#   instead of the current branch, which stays untouched; the script pushes that branch and the tag, creates the
#   release as a DRAFT and opens a pull request into the branch you started on. It does NOT publish: merge the PR
#   with "Create a merge commit" (a squash or rebase merge creates new commits, so the tag would no longer be part
#   of the branch history), then publish with: gh release edit v<v> --draft=false
#
# Usage:  scripts/release.sh [VERSION] [options]
#   VERSION         release version X.Y.Z. Default: the pom version without -SNAPSHOT. When the poms hold a plain X.Y.Z
#                   (no -SNAPSHOT), give that version explicitly: the tag then goes on the current commit.
#   --build-only    stop after step 3: artifacts are built and verified, the poms are restored, git is untouched.
#   --no-publish    do steps 1-4 locally; print the push / gh commands instead of running them.
#   --pr            release through a pull request (see above). Needs the GitHub CLI unless --no-publish is given.
#   -st, --skip-test  pass -DskipTests to Maven (skip the tests). Default: run all tests, the scenario ones too.
#                   (--skip-tests is still accepted.)
#   --next X.Y.Z-SNAPSHOT   version to continue with; must be higher than VERSION. Default: patch + 1.
#   --notes-file F  release notes from file F (also used in the commands --no-publish prints). Default: let GitHub
#                   generate them from the merged work.
#                   --next and --notes-file need their value: given without one, the script stops.
#                   Every run except --build-only asks before building: is this a release, and is the version right?
#                   It asks once more before committing. The answers cannot be skipped (-y/--yes is no longer accepted).
#   -h, --help
#   Every mode, --build-only included, runs only on main with nothing uncommitted (--any-branch was removed).
# Environment: RELEASE_MVN, RELEASE_GH (command names/paths).
#              Maven: RELEASE_MVN if set, else the project's ./mvnw, else mvn on PATH.
# Publishing needs the GitHub CLI (https://cli.github.com, "gh auth login"); without it use --no-publish and upload the seven
# files from target/release/ on the release page by hand.

POMS="pom.xml launcher/pom.xml integration/pom.xml console/pom.xml dist/pom.xml"
RELEASE_BRANCH="main"            # releases are made from main only - no option or variable changes this
GH="${RELEASE_GH:-gh}"
POM_DIRTY=0

die() { echo "release: ERROR: $*" >&2; exit 1; }
info() { echo "release: $*"; }
# run_mvn <args...> - runs the Maven chosen in preflight ($MVN); the wrapper through sh (see preflight).
run_mvn() { if [ "$MVN" = "./mvnw" ]; then sh ./mvnw "$@"; else "$MVN" "$@"; fi; }

usage() { sed -n '2,/^POMS=/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; }

restore_pom() {
  if [ "$POM_DIRTY" -eq 1 ]; then
    # shellcheck disable=SC2086
    git checkout -- $POMS 2>/dev/null
    POM_DIRTY=0
    info "poms restored"
  fi
}

# --- poms -------------------------------------------------------------------------------------------------------------

# Git Bash's sed and awk read files in "text mode" and silently DROP the CR of CRLF line endings (measured: a 80-byte CRLF file
# came back as 67 bytes), which would turn a one-line version change into a whole-file diff. GNU sed's -b stops that; BSD sed
# (macOS) has no -b and does not need it.
if printf x | sed -b p >/dev/null 2>&1; then SED="sed -b"; else SED="sed"; fi

# Where the project version lives: in each pom, the <version> on the line right after the given <artifactId>.
#   pom.xml               app-launcher-parent        the parent's own version (it has no parent of its own)
#   launcher/pom.xml      app-launcher-parent        inside <parent> - the module inherits it
#   integration/pom.xml   app-launcher-integration   its own version - it does not inherit (DESIGN 9.5)
#   console/pom.xml       app-launcher-parent        inside <parent> - the web console module inherits it (DESIGN 9.7)
#   dist/pom.xml          app-launcher-parent        inside <parent> - the install zip module inherits it
VERSION_SITES="pom.xml:app-launcher-parent launcher/pom.xml:app-launcher-parent integration/pom.xml:app-launcher-integration console/pom.xml:app-launcher-parent dist/pom.xml:app-launcher-parent"

version_at() {  # version_at <pom> <artifactId>
  $SED -n "/<artifactId>$2<\/artifactId>/{n;s|.*<version>\([^<]*\)</version>.*|\1|p;}" "$1" | tr -d '\r' | head -n 1
}

pom_versions() {  # one line per pom: <pom> <version>
  for _site in $VERSION_SITES; do echo "${_site%%:*} $(version_at "${_site%%:*}" "${_site#*:}")"; done
}

# the version the five poms share; empty when one has none or they disagree
pom_version() {
  pom_versions | awk '{ if ($2 == "") bad = 1; else if (v == "") v = $2; else if ($2 != v) bad = 1 } END { if (!bad) print v }'
}

set_pom_version() {  # set_pom_version <new> - in all five poms
  for _site in $VERSION_SITES; do
    _pom="${_site%%:*}"
    _aid="${_site#*:}"
    _tmp="$_pom.tmp.$$"
    $SED "/<artifactId>$_aid<\/artifactId>/{n;s|<version>[^<]*</version>|<version>$1</version>|;}" "$_pom" > "$_tmp" \
      || { rm -f "$_tmp"; return 1; }
    cat "$_tmp" > "$_pom" && rm -f "$_tmp"
    [ "$(version_at "$_pom" "$_aid")" = "$1" ] || return 1
  done
}

# --- versions ---------------------------------------------------------------------------------------------------------

is_release_version() { echo "$1" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$'; }
is_snapshot_version() { echo "$1" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+-SNAPSHOT$'; }

strip_snapshot() { echo "${1%-SNAPSHOT}"; }

# version_cmp <a> <b> - X.Y.Z each; prints 1, 0 or -1. awk, not $(( )): "08" is no valid octal number in the shell.
version_cmp() {
  awk -v a="$1" -v b="$2" 'BEGIN {
    split(a, x, "."); split(b, y, ".")
    for (i = 1; i <= 3; i++) { if (x[i] + 0 > y[i] + 0) { print 1; exit } if (x[i] + 0 < y[i] + 0) { print -1; exit } }
    print 0
  }'
}

# sh_quote <s> - <s> in single quotes, for a command printed to be copied into a shell
sh_quote() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }

next_snapshot() {  # X.Y.Z -> X.Y.(Z+1)-SNAPSHOT
  major=${1%%.*}
  rest=${1#*.}
  minor=${rest%%.*}
  patch=${rest#*.}
  echo "$major.$minor.$((patch + 1))-SNAPSHOT"
}

# --- files ------------------------------------------------------------------------------------------------------------

# The data goes in through stdin on purpose: given a NAME, GNU sha256sum prefixes the hash with a backslash when the
# name contains one (a Windows path).
sha256_stdin() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 | cut -d' ' -f1
  else
    openssl dgst -sha256 | sed 's/^.*= //'
  fi
}

sha256_of() { sha256_stdin < "$1"; }

# print one entry of a zip/jar to stdout
jar_entry() {  # jar_entry <jar> <entry>
  if command -v unzip >/dev/null 2>&1; then
    unzip -p "$1" "$2" 2>/dev/null
  else
    d="$(mktemp -d)" || return 1
    (cd "$d" && jar xf "$OLDPWD/$1" "$2" 2>/dev/null) && cat "$d/$2"
    rm -rf "$d"
  fi
}

# the entry names of a zip/jar, one per line
zip_names() {  # zip_names <zip>
  if command -v unzip >/dev/null 2>&1; then unzip -Z1 "$1" 2>/dev/null; else jar tf "$1" 2>/dev/null; fi | tr -d '\r'
}

# one main attribute of META-INF/MANIFEST.MF (the values checked here are short: no continuation lines)
manifest_attr() {  # manifest_attr <jar> <name>
  jar_entry "$1" META-INF/MANIFEST.MF | tr -d '\r' | sed -n "s/^$2: //p" | head -n 1
}

# a merge, rebase, cherry-pick, revert or bisect left half done - releasing on top of it would ship its state
check_no_git_operation() {
  for _op in MERGE_HEAD:merge rebase-merge:rebase rebase-apply:rebase CHERRY_PICK_HEAD:cherry-pick REVERT_HEAD:revert \
             BISECT_LOG:bisect; do
    _path=$(git rev-parse --git-path "${_op%%:*}")
    [ ! -e "$_path" ] || die "a ${_op#*:} is in progress - finish or abort it first (git status shows how)"
  done
}

# modified, staged and untracked files (ignored ones such as target/ do not count): they would end up in the build
# without being in the release commit, so the tag would not reproduce what was shipped
check_nothing_uncommitted() {
  _st=$(git status --porcelain --untracked-files=all)
  [ -z "$_st" ] && return 0
  _staged=$(echo "$_st" | grep -c '^[MADRCU]')
  _changed=$(echo "$_st" | grep -c '^.[MADRCU]')
  _new=$(echo "$_st" | grep -c '^??')
  die "uncommitted work: $_staged staged, $_changed modified, $_new untracked - commit, stash or remove it first:
$(git status --short --untracked-files=all)"
}

# creates the DRAFT release $TAG with $RELEASE_FILES; the notes file stays one argument even with spaces in its path
gh_release_create() {
  # shellcheck disable=SC2086
  if [ -n "$NOTES_FILE" ]; then
    "$GH" release create "$TAG" $RELEASE_FILES --title "$VERSION" --notes-file "$NOTES_FILE" --verify-tag --draft
  else
    "$GH" release create "$TAG" $RELEASE_FILES --title "$VERSION" --generate-notes --verify-tag --draft
  fi
}

confirm() {  # confirm <question> - always asks; anything but y/yes (or end of input) is a no
  printf '%s [y/N] ' "$1"
  read -r answer || answer=""
  case "$answer" in y | Y | yes | YES) return 0 ;; *) return 1 ;; esac
}

# --- main -------------------------------------------------------------------------------------------------------------

main() {
  VERSION=""
  NEXT=""
  BUILD_ONLY=0
  NO_PUBLISH=0
  SKIP_TESTS=0
  VIA_PR=0
  NOTES_FILE=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --build-only) BUILD_ONLY=1 ;;
      --no-publish) NO_PUBLISH=1 ;;
      --pr) VIA_PR=1 ;;
      -st | --skip-test | --skip-tests) SKIP_TESTS=1 ;;
      --any-branch) die "--any-branch is no longer accepted: releases are made from '$RELEASE_BRANCH' only - git switch $RELEASE_BRANCH" ;;
      -y | --yes) die "$1 is no longer accepted: a release always asks for confirmation (use --build-only to build without asking)" ;;
      --next | --notes-file)
        # a missing value must not fall back to the default silently (nor take the next option as the value)
        case "${2:-}" in
          "" | -*) die "$1 needs a value (see --help)" ;;
        esac
        if [ "$1" = "--next" ]; then NEXT="$2"; else NOTES_FILE="$2"; fi
        shift ;;
      -h | --help) usage; exit 0 ;;
      -*) die "unknown option: $1 (see --help)" ;;
      *) [ -z "$VERSION" ] || die "more than one version given"; VERSION="$1" ;;
    esac
    shift
  done

  # the notes file is named relative to where the script was started: make it absolute before the cd below, so the
  # check, gh and the commands --no-publish prints all mean the same file
  case "$NOTES_FILE" in
    "" | /* | [A-Za-z]:[\\/]*) ;;
    *) NOTES_FILE="$(pwd)/$NOTES_FILE" ;;
  esac

  ROOT="$(cd "$(dirname "$0")/.." && pwd)" || exit 1
  cd "$ROOT" || exit 1
  trap 'restore_pom' EXIT
  trap 'restore_pom; exit 130' INT TERM

  PUBLISH=1
  if [ "$BUILD_ONLY" -eq 1 ] || [ "$NO_PUBLISH" -eq 1 ]; then PUBLISH=0; fi

  # ---- 1. preflight -----------------------------------------------------------------------------------------------
  # The branch and the working tree come first: they are the usual mistakes, and nothing else is worth checking
  # (or waiting for, like Maven starting) until they are right.
  command -v git >/dev/null 2>&1 || die "git not found"
  git rev-parse --is-inside-work-tree >/dev/null 2>&1 || die "$ROOT is not a git working tree"
  BRANCH=$(git symbolic-ref --quiet --short HEAD) || die "detached HEAD - releases are made from '$RELEASE_BRANCH': git switch $RELEASE_BRANCH"
  [ "$BRANCH" = "$RELEASE_BRANCH" ] || die "on branch '$BRANCH' - releases are made from '$RELEASE_BRANCH' only: git switch $RELEASE_BRANCH"
  check_no_git_operation
  check_nothing_uncommitted
  stashes=$(git stash list | wc -l | tr -d ' ')
  [ "$stashes" -eq 0 ] || info "note: $stashes stash entr$( [ "$stashes" -eq 1 ] && echo y || echo ies) (git stash list) - not part of the release; make sure nothing meant for it is left there"
  for _pom in $POMS; do [ -f "$_pom" ] || die "$_pom not found in $ROOT"; done

  # The project's Maven wrapper comes first: it pins the Maven version (.mvn/wrapper/maven-wrapper.properties), so the
  # release is built by the same Maven on every machine. A system mvn is only a fallback for a checkout without it.
  # The wrapper runs through sh: git may keep mvnw without the executable bit, so ./mvnw alone can fail on macOS/Linux.
  if [ -n "${RELEASE_MVN:-}" ]; then
    MVN="$RELEASE_MVN"
  elif [ -f ./mvnw ]; then
    MVN="./mvnw"
  elif command -v mvn >/dev/null 2>&1; then
    MVN="mvn"
  else
    die "Maven not found (the mvnw wrapper is missing and no mvn is on PATH)"
  fi
  java_major=$(run_mvn -v 2>&1 | sed -n 's/^Java version: \([0-9][0-9]*\).*/\1/p' | head -n 1)
  [ -n "$java_major" ] || die "could not read the Java version from '$MVN -v'"
  [ "$java_major" -ge 21 ] || die "Java 21+ is required to build (Maven runs on Java $java_major)"
  if [ "$PUBLISH" -eq 1 ]; then
    command -v "$GH" >/dev/null 2>&1 || die "GitHub CLI '$GH' not found - install it (https://cli.github.com) or use --no-publish and upload target/release/* by hand"
    "$GH" auth status >/dev/null 2>&1 || die "GitHub CLI is not logged in - run: $GH auth login"
  fi


  git fetch --quiet origin || die "git fetch origin failed"
  if git rev-parse -q --verify "refs/remotes/origin/$BRANCH" >/dev/null; then
    behind=$(git rev-list --count "HEAD..origin/$BRANCH")
    [ "$behind" -eq 0 ] || die "branch is $behind commit(s) behind origin/$BRANCH - pull first"
    ahead=$(git rev-list --count "origin/$BRANCH..HEAD")
    [ "$ahead" -eq 0 ] || info "note: $ahead local commit(s) not on origin yet - they are pushed together with the release"
  fi

  CURRENT=$(pom_version)
  [ -n "$CURRENT" ] || die "the poms do not agree on the project version - make them equal first:
$(pom_versions)"
  if [ -z "$VERSION" ]; then
    is_snapshot_version "$CURRENT" || die "pom version is '$CURRENT' (not X.Y.Z-SNAPSHOT) - pass the release version explicitly"
    VERSION=$(strip_snapshot "$CURRENT")
  fi
  is_release_version "$VERSION" || die "release version must look like 1.2.3 (got '$VERSION')"
  [ -n "$NEXT" ] || NEXT=$(next_snapshot "$VERSION")
  is_snapshot_version "$NEXT" || die "--next must look like 1.2.4-SNAPSHOT (got '$NEXT')"
  # 1.2.3-SNAPSHOT after the release 1.2.3 (or anything lower) would let later builds pass for that release
  [ "$(version_cmp "$(strip_snapshot "$NEXT")" "$VERSION")" -gt 0 ] \
    || die "--next must be higher than the release version $VERSION (got '$NEXT')"
  if [ -n "$NOTES_FILE" ]; then [ -f "$NOTES_FILE" ] || die "notes file not found: $NOTES_FILE"; fi

  TAG="v$VERSION"
  LAUNCHER_JAR="app-launcher-$VERSION.jar"
  INSTALL_ZIP="app-launcher-$VERSION-install.zip"
  CONSOLE_JAR="app-launcher-console-$VERSION.jar"
  LIB_JAR="app-launcher-integration-$VERSION.jar"
  LIB_POM="app-launcher-integration-$VERSION.pom"
  if git rev-parse -q --verify "refs/tags/$TAG" >/dev/null; then die "tag $TAG already exists locally"; fi
  if git ls-remote --exit-code --tags origin "refs/tags/$TAG" >/dev/null 2>&1; then die "tag $TAG already exists on origin"; fi
  RBRANCH="release/$VERSION"
  if [ "$VIA_PR" -eq 1 ]; then
    if git rev-parse -q --verify "refs/heads/$RBRANCH" >/dev/null; then die "branch $RBRANCH already exists locally (a previous --pr run? delete it or finish that release)"; fi
    if git ls-remote --exit-code --heads origin "refs/heads/$RBRANCH" >/dev/null 2>&1; then die "branch $RBRANCH already exists on origin (a previous --pr run? delete it or finish that release)"; fi
  fi

  if [ "$CURRENT" = "$VERSION" ]; then
    same=" - the poms already say $VERSION: no release commit, the tag goes on the current commit"
  else
    same=""
  fi
  if [ "$VIA_PR" -eq 1 ]; then
    info "releasing $VERSION through a pull request: commits go on $RBRANCH, '$BRANCH' stays untouched (pom is $CURRENT, next will be $NEXT)"
  else
    info "releasing $VERSION from '$BRANCH' (pom is $CURRENT, next will be $NEXT)"
  fi

  # ask before the build (a minute or more) - a wrong version or an accidental run stops here with nothing changed
  if [ "$BUILD_ONLY" -ne 1 ]; then
    if [ "$VIA_PR" -eq 1 ] && [ "$PUBLISH" -eq 1 ]; then
      what="build, commit on $RBRANCH, push it with tag $TAG, create a DRAFT GitHub release and open a pull request into '$BRANCH'"
    elif [ "$VIA_PR" -eq 1 ]; then
      what="build and commit on $RBRANCH locally (nothing is pushed)"
    elif [ "$PUBLISH" -eq 1 ]; then
      what="build, commit, push '$BRANCH' + tag $TAG to origin and PUBLISH the GitHub release"
    else
      what="build and commit on '$BRANCH' locally (nothing is pushed)"
    fi
    confirm "Make a release now? ($what)" || die "aborted before building (nothing changed)"
    confirm "Release version $VERSION (tag $TAG; pom is $CURRENT, next will be $NEXT$same) - is this the right version?" \
      || die "aborted before building (nothing changed) - pass the version explicitly: scripts/release.sh X.Y.Z"
  fi

  # ---- 2. build ---------------------------------------------------------------------------------------------------
  # shellcheck disable=SC2086
  set_pom_version "$VERSION" || { git checkout -- $POMS 2>/dev/null; die "could not set the version in the poms"; }
  POM_DIRTY=1
  if [ "$SKIP_TESTS" -eq 1 ]; then
    info "building (tests skipped): $MVN -B clean package -DskipTests"
    run_mvn -B clean package -DskipTests || die "build failed"
  else
    # -Dtest.excludedGroups= : the scenario tests run too, even if a settings file or MAVEN_OPTS excludes them
    info "building with all tests: $MVN -B clean package -Dtest.excludedGroups=   (the scenario tests take about a minute)"
    run_mvn -B clean package -Dtest.excludedGroups= || die "build failed"
  fi

  # ---- 3. verify + artifacts --------------------------------------------------------------------------------------
  OUT="target/release"
  rm -rf "$OUT"
  mkdir -p "$OUT" || die "cannot create $OUT"
  for built in "launcher/target/$LAUNCHER_JAR" "dist/target/$INSTALL_ZIP" "console/target/$CONSOLE_JAR" "integration/target/$LIB_JAR"; do
    [ -f "$built" ] || die "the build did not produce $built"
  done
  cp "launcher/target/$LAUNCHER_JAR" "dist/target/$INSTALL_ZIP" "console/target/$CONSOLE_JAR" "integration/target/$LIB_JAR" "$OUT/" \
    && cp integration/pom.xml "$OUT/$LIB_POM" || die "cannot copy the release files to $OUT"

  # the launcher
  got=$(manifest_attr "$OUT/$LAUNCHER_JAR" Implementation-Version)
  [ "$got" = "$VERSION" ] || die "$LAUNCHER_JAR says Implementation-Version '$got', expected '$VERSION' - not releasing"
  got=$(manifest_attr "$OUT/$LAUNCHER_JAR" Main-Class)
  [ "$got" = "com.applauncher.Main" ] || die "unexpected Main-Class '$got' in $LAUNCHER_JAR - not releasing"
  # the console: the launcher's update check (update.verify.build-info) reads build.version from META-INF/build-info.properties
  # at the jar ROOT, and the version display falls back to the manifest
  got=$(manifest_attr "$OUT/$CONSOLE_JAR" Implementation-Version)
  [ "$got" = "$VERSION" ] || die "$CONSOLE_JAR says Implementation-Version '$got', expected '$VERSION' - not releasing"
  got=$(jar_entry "$OUT/$CONSOLE_JAR" META-INF/build-info.properties | tr -d '\r' | sed -n 's/^build\.version=//p' | head -n 1)
  [ "$got" = "$VERSION" ] || die "$CONSOLE_JAR has build.version '$got' in META-INF/build-info.properties, expected '$VERSION' - installed consoles would refuse the update - not releasing"
  got=$(manifest_attr "$OUT/$CONSOLE_JAR" Start-Class)
  [ "$got" = "com.applauncher.console.ConsoleApplication" ] || die "unexpected Start-Class '$got' in $CONSOLE_JAR - not releasing"
  # the install zip: both wrappers and that very launcher jar (launcher.cmd/.sh pick app-launcher-<version>.jar next to
  # them), and that very console jar in the console's version layout ("launcher --install" points console/current.txt at it)
  CONSOLE_IN_ZIP="console/versions/$VERSION/$CONSOLE_JAR"
  names=$(zip_names "$OUT/$INSTALL_ZIP")
  for entry in launcher.cmd launcher.sh "$LAUNCHER_JAR" "$CONSOLE_IN_ZIP"; do
    echo "$names" | grep -qxF "$entry" || die "$INSTALL_ZIP has no $entry - not releasing"
  done
  [ "$(jar_entry "$OUT/$INSTALL_ZIP" "$LAUNCHER_JAR" | sha256_stdin)" = "$(sha256_of "$OUT/$LAUNCHER_JAR")" ] \
    || die "the $LAUNCHER_JAR inside $INSTALL_ZIP differs from the built one - not releasing"
  [ "$(jar_entry "$OUT/$INSTALL_ZIP" "$CONSOLE_IN_ZIP" | sha256_stdin)" = "$(sha256_of "$OUT/$CONSOLE_JAR")" ] \
    || die "the $CONSOLE_JAR inside $INSTALL_ZIP differs from the built one - not releasing"
  # the library: jar + pom are all an app needs (DESIGN 9.5)
  got=$(manifest_attr "$OUT/$LIB_JAR" Implementation-Version)
  [ "$got" = "$VERSION" ] || die "$LIB_JAR says Implementation-Version '$got', expected '$VERSION' - not releasing"
  zip_names "$OUT/$LIB_JAR" | grep -qxF META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports \
    || die "$LIB_JAR has no Spring Boot auto-configuration entry - not releasing"
  got=$(version_at "$OUT/$LIB_POM" app-launcher-integration)
  [ "$got" = "$VERSION" ] || die "$LIB_POM says version '$got', expected '$VERSION' - not releasing"
  # an element at the start of a line - the pom's comments mention "<parent>" in running text
  if grep -qE '^[[:space:]]*<parent>' "$OUT/$LIB_POM"; then
    die "$LIB_POM has a <parent> - an app could not resolve the library from the jar and pom alone (DESIGN 9.5)"
  fi

  # the console's own checksum file - the launcher's GitHub update source needs <jar>.sha256 next to the jar
  (cd "$OUT" && printf '%s  %s\n' "$(sha256_of "$CONSOLE_JAR")" "$CONSOLE_JAR") > "$OUT/$CONSOLE_JAR.sha256" \
    || die "cannot write $OUT/$CONSOLE_JAR.sha256"
  (cd "$OUT" && for f in "$INSTALL_ZIP" "$LAUNCHER_JAR" "$CONSOLE_JAR" "$CONSOLE_JAR.sha256" "$LIB_JAR" "$LIB_POM"; do
    printf '%s  %s\n' "$(sha256_of "$f")" "$f"
  done) > "$OUT/SHA256SUMS" || die "cannot write $OUT/SHA256SUMS"
  while read -r sum name; do
    [ "$(sha256_of "$OUT/$name")" = "$sum" ] || die "the checksum of $name changed while writing"
  done < "$OUT/SHA256SUMS"
  info "built and verified in $OUT/:"
  for f in "$INSTALL_ZIP" "$LAUNCHER_JAR" "$CONSOLE_JAR" "$CONSOLE_JAR.sha256" "$LIB_JAR" "$LIB_POM"; do
    info "  $f ($(wc -c < "$OUT/$f" | tr -d ' ') bytes, sha256 $(sha256_of "$OUT/$f" | cut -c1-16)...)"
  done

  if [ "$BUILD_ONLY" -eq 1 ]; then
    restore_pom
    info "--build-only: git was not touched; artifacts are in $OUT/"
    exit 0
  fi

  # ---- 4. git -----------------------------------------------------------------------------------------------------
  if [ "$VIA_PR" -eq 1 ] && [ "$PUBLISH" -eq 1 ]; then
    confirm "Create branch $RBRANCH with the release commit, tag $TAG and the bump to $NEXT, push the branch + tag, create the DRAFT release and open a pull request into '$BRANCH'?" || die "aborted (nothing committed)"
  elif [ "$VIA_PR" -eq 1 ]; then
    confirm "Create branch $RBRANCH with the release commit, tag $TAG and the bump to $NEXT locally (nothing is pushed)?" || die "aborted (nothing committed)"
  elif [ "$PUBLISH" -eq 1 ]; then
    confirm "Commit, tag $TAG, bump to $NEXT, push '$BRANCH' + $TAG to origin and publish the GitHub release?" || die "aborted (nothing committed)"
  else
    confirm "Commit, tag $TAG and bump to $NEXT locally (nothing is pushed)?" || die "aborted (nothing committed)"
  fi
  if [ "$VIA_PR" -eq 1 ]; then
    # the uncommitted pom changes come along; the starting branch is not touched
    git checkout -q -b "$RBRANCH" || die "could not create branch $RBRANCH"
  fi
  if [ "$CURRENT" = "$VERSION" ]; then
    info "the poms already say $VERSION - no release commit, $TAG goes on the current commit"
  else
    # shellcheck disable=SC2086
    { git add $POMS && git commit -q -m "release: $TAG"; } || die "git commit failed (is user.name / user.email set?)"
  fi
  POM_DIRTY=0
  git tag -a "$TAG" -m "Release $VERSION" || die "git tag failed - tag the release commit by hand: git tag -a $TAG -m 'Release $VERSION'"
  set_pom_version "$NEXT" || die "could not set the next version - set the five poms to $NEXT by hand and commit"
  # shellcheck disable=SC2086
  { git add $POMS && git commit -q -m "chore: begin $NEXT"; } || die "git commit failed for the version bump - commit the poms ($NEXT) by hand"
  if [ "$VIA_PR" -eq 1 ]; then
    info "committed release: $TAG on $RBRANCH, now on $NEXT ('$BRANCH' is untouched)"
  else
    info "committed release: $TAG, now on $NEXT"
  fi

  RELEASE_FILES="$OUT/$INSTALL_ZIP $OUT/$LAUNCHER_JAR $OUT/$CONSOLE_JAR $OUT/$CONSOLE_JAR.sha256 $OUT/$LIB_JAR $OUT/$LIB_POM $OUT/SHA256SUMS"
  # notes_shown: the notes option as the printed commands spell it (quoted: the path may hold spaces). The gh call
  # itself passes "$NOTES_FILE" as one argument (gh_release_create).
  if [ -n "$NOTES_FILE" ]; then
    notes_shown="--notes-file $(sh_quote "$NOTES_FILE")"
  else
    notes_shown="--generate-notes"
  fi
  PR_BODY="Release $VERSION ($TAG). Merge this pull request with \"Create a merge commit\" - not squash or rebase: the tag $TAG points at a commit of this branch and has to stay reachable from $BRANCH.

After merging, publish the draft release: $GH release edit $TAG --draft=false"

  if [ "$PUBLISH" -eq 0 ]; then
    info "not publishing (--no-publish). To finish by hand:"
    if [ "$VIA_PR" -eq 1 ]; then
      echo "  git push origin $RBRANCH && git push origin $TAG"
      echo "  $GH release create $TAG $RELEASE_FILES --title $VERSION $notes_shown --verify-tag --draft"
      echo "  $GH pr create --base $BRANCH --head $RBRANCH --title \"release: $TAG\" --body \"Merge with 'Create a merge commit' (not squash/rebase) so $TAG stays reachable from $BRANCH\""
      echo "  (merge the pull request with 'Create a merge commit', then publish the draft:)"
      echo "  $GH release edit $TAG --draft=false"
      git checkout -q "$BRANCH" || info "could not switch back to '$BRANCH' - run: git checkout $BRANCH"
    else
      echo "  git push origin $BRANCH && git push origin $TAG"
      echo "  $GH release create $TAG $RELEASE_FILES --title $VERSION $notes_shown --verify-tag --draft"
      echo "  $GH release edit $TAG --draft=false"
      echo "  (or upload the seven files from $OUT/ on the release page of tag $TAG)"
      echo "  ('$BRANCH' only accepts pull requests? run the whole script with --pr instead, or:"
      echo "   git branch $RBRANCH && git push origin $RBRANCH $TAG, open a pull request into $BRANCH and merge it with 'Create a merge commit')"
    fi
    exit 0
  fi

  # ---- 5. publish -------------------------------------------------------------------------------------------------
  if [ "$VIA_PR" -eq 1 ]; then
    git push origin "$RBRANCH" || die "pushing $RBRANCH failed. Everything is committed and tagged locally on $RBRANCH; retry: git push origin $RBRANCH && git push origin $TAG, then create the draft release and the pull request (see --no-publish output)"
    git push origin "$TAG" || die "pushing the tag failed. Retry: git push origin $TAG, then create the draft release and the pull request (files are in $OUT/)"
  else
    git push origin "$BRANCH" || die "pushing the branch failed. The release is committed and tagged locally. If '$BRANCH' only accepts pull requests (a protected branch): git branch $RBRANCH && git push origin $RBRANCH $TAG, open a pull request into $BRANCH and merge it with 'Create a merge commit' (not squash/rebase), then create the release (see --no-publish output) - or start over with --pr. Otherwise fix the push, then: git push origin $BRANCH && git push origin $TAG && create the release"
    git push origin "$TAG" || die "pushing the tag failed. Retry: git push origin $TAG, then create the release (files are in $OUT/)"
  fi
  gh_release_create \
    || die "creating the draft release failed. The branch and tag are pushed; retry: $GH release create $TAG $RELEASE_FILES --title $VERSION $notes_shown --verify-tag --draft"
  if [ "$VIA_PR" -eq 1 ]; then
    # the release stays a DRAFT until the pull request is merged: the tag is only part of '$BRANCH' after a merge commit
    "$GH" pr create --base "$BRANCH" --head "$RBRANCH" --title "release: $TAG" --body "$PR_BODY" \
      || die "the draft release $TAG was created but the pull request was not - open it by hand ($RBRANCH -> $BRANCH), merge it with 'Create a merge commit', then: $GH release edit $TAG --draft=false"
    git checkout -q "$BRANCH" || info "could not switch back to '$BRANCH' - run: git checkout $BRANCH"
    info "pull request opened ($RBRANCH -> $BRANCH); the release $TAG is still a DRAFT"
    info "next: merge it with 'Create a merge commit' (not squash/rebase), then: $GH release edit $TAG --draft=false"
    exit 0
  fi
  "$GH" release edit "$TAG" --draft=false \
    || die "the draft release $TAG was created with its files but not published - publish it on GitHub (Releases > Draft) or: $GH release edit $TAG --draft=false"
  info "published $TAG: $(git remote get-url origin 2>/dev/null)"
}

# `RELEASE_LIB_ONLY=1 . scripts/release.sh` loads the functions without running anything (to try them out or test them).
if [ -z "${RELEASE_LIB_ONLY:-}" ]; then
  main "$@"
fi
