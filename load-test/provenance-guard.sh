#!/usr/bin/env bash
# REFUSE TO GENERATE TRAFFIC FROM A TREE THAT CANNOT SAY WHAT IT IS.
#
# A passing run whose provenance is ambiguous is not evidence, and one was nearly lost that way:
# the harness was deployed by copying files over a Git checkout, so the run's own status line said
# d986a25b while the operator-written source-commit.txt beside it said cd8920fd. Both were true
# about different things - the gateway came from the commit, the harness from the copy - and
# neither file could tell you that. Reconstructing it afterwards took blob hashes.
#
# So: traffic runs start from a clean checkout at a known commit, or they do not start. The guard
# also WRITES what it verified into the run's evidence, because provenance belongs with the run
# rather than in a tree that the next deploy overwrites.
#
# Sourced, not executed:  . ./provenance-guard.sh   then   provenance_guard <repo-root> <evidence>

# provenance_guard <repo-root> <evidence-dir>   -> 0 clean, 1 refused (reason on stderr)
provenance_guard() {
  local root="$1" evidence="$2" head tree dirty untracked recorded_commit recorded_tree

  if ! git -C "$root" rev-parse --git-dir > /dev/null 2>&1; then
    echo "REFUSED: $root is not a Git checkout, so nothing can say which code this run executed." >&2
    echo "  Deploy a commit (git clone/fetch + reset --hard), not a file copy." >&2
    return 1
  fi

  # Modified TRACKED files are the failure: they are what silently changes the code under test.
  # Untracked files are recorded but tolerated - they are not what the run executes.
  dirty=$(git -C "$root" status --porcelain --untracked-files=no)
  if [ -n "$dirty" ]; then
    echo "REFUSED: the tree at $root has uncommitted changes to tracked files." >&2
    printf '%s\n' "$dirty" | sed 's/^/    /' >&2
    echo "  Commit them and deploy the commit. A run from a modified tree cannot be reproduced" >&2
    echo "  and cannot be cited: its status line would name a commit it did not execute." >&2
    return 1
  fi

  head=$(git -C "$root" rev-parse HEAD)
  tree=$(git -C "$root" rev-parse "HEAD^{tree}")
  untracked=$(git -C "$root" ls-files --others --exclude-standard | head -20)

  # When the deployment recorded what it intended, that intent must match what is actually here.
  for pair in "source-commit.txt:$head" "source-tree.txt:$tree"; do
    local file expected actual
    file="${pair%%:*}"; expected="${pair##*:}"
    if [ -f "$root/$file" ]; then
      actual=$(tr -d '[:space:]' < "$root/$file")
      if [ "$actual" != "$expected" ]; then
        echo "REFUSED: $file says $actual but the checkout is $expected." >&2
        echo "  The deployment and the tree disagree about what this is. Re-deploy the commit." >&2
        return 1
      fi
    else
      printf '%s\n' "$expected" > "$root/$file"
    fi
  done

  if [ -n "$evidence" ]; then
    mkdir -p "$evidence"
    {
      echo "PROVENANCE, verified before traffic started"
      echo "  checkout        $root"
      echo "  commit          $head"
      echo "  tree            $tree"
      local branch; branch=$(git -C "$root" rev-parse --abbrev-ref HEAD 2>/dev/null)
      [ "$branch" = HEAD ] && branch="(detached)"
      echo "  branch          $branch"
      echo "  tracked changes none (the guard refuses otherwise)"
      if [ -n "$untracked" ]; then
        echo "  untracked files present but not executed by the run:"
        printf '%s\n' "$untracked" | sed 's/^/    /'
      else
        echo "  untracked files none"
      fi
      echo
      echo "CLAIM BOUNDARY"
      echo "  This file identifies the CODE. It says nothing about provider-invoice agreement or"
      echo "  identity-level ledger accounting, which are separate reviews with their own evidence."
    } > "$evidence/PROVENANCE.txt"
  fi

  echo "provenance: commit $head, clean tree"
  return 0
}
