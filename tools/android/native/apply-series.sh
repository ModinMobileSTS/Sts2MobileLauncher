#!/usr/bin/env bash
# Usage: from the pinned source tree, apply-series.sh PATCH... [-- PATH...]
# Compare each prefix in a private index: later patches may change lines from
# earlier ones, so a reverse check of each patch separately isn't sufficient.
set -euo pipefail
patches=()
while (($#)); do
    if [[ $1 == -- ]]; then shift; break; fi
    patches+=("$1")
    shift
done
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
export GIT_INDEX_FILE="$scratch/index"
git read-tree HEAD
applied=-1
if git diff --quiet -- "$@"; then applied=0; fi
for i in "${!patches[@]}"; do
    git apply --cached "${patches[i]}"
    if git diff --quiet -- "$@"; then applied=$((i + 1)); fi
done
if ((applied < 0)); then
    echo 'Source checkout must match the pinned tree or an exact prefix of the patch series.' >&2
    git diff --stat -- "$@" >&2
    exit 1
fi
for patch in "${patches[@]:applied}"; do
    git apply "$patch"
done
git diff --exit-code --stat -- "$@"
