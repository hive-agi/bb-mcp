# Sourced by start-bb-mcp.sh. Names the release a bb-mcp checkout runs, for
# serverInfo.version (kanban 20261201102058-3a00e9fa).
#
# Releases are tagged v<major>.<minor>.<patch> on the merge commits of main,
# and a checkout normally sits on staging, which those merge commits are not
# ancestors of. So `git describe` answers an old tag there. A release is in a
# checkout when the tag itself, or the branch the tag's merge commit brought
# in (its second parent), is an ancestor of HEAD.

# bb_mcp_checkout_version DIR [MAX_TAGS]
#   Prints the newest release DIR contains, as x.y.z. When the files of DIR
#   differ from that release it prints x.y.z+dev.g<sha7 of HEAD>. Looks at the
#   MAX_TAGS (default 15) newest release tags. With no git, no repository or
#   no such tag it prints the VERSION file of DIR, else "unknown".
bb_mcp_checkout_version() {
    local dir="$1" max="${2:-15}" tag head ver="" seen=0
    if head="$(git -C "$dir" rev-parse --verify -q HEAD 2>/dev/null)"; then
        while IFS= read -r tag; do
            [[ -n "$tag" ]] || continue
            seen=$(( seen + 1 ))
            if (( seen > max )); then break; fi
            if git -C "$dir" merge-base --is-ancestor "$tag^2" HEAD 2>/dev/null \
               || git -C "$dir" merge-base --is-ancestor "$tag" HEAD 2>/dev/null; then
                ver="${tag#v}"
                if ! git -C "$dir" diff --quiet "$tag" -- 2>/dev/null; then
                    ver="$ver+dev.g${head:0:7}"
                fi
                break
            fi
        done < <(git -C "$dir" tag --list 'v[0-9]*' --sort=-v:refname 2>/dev/null || true)
    fi
    if [[ -z "$ver" && -r "$dir/VERSION" ]]; then
        ver="$(tr -d '[:space:]' < "$dir/VERSION")"
    fi
    echo "${ver:-unknown}"
}
