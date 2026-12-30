"""Check raw Git metadata introduced by one PR, merge group or branch push."""
import re
import subprocess
import sys

# Verified public noreply identities only. Add reviewed contributors here.
# A matching email prevents accidental attribution errors, not impersonation.
KNOWN = {
    "8437963+wikisteve@users.noreply.github.com",
    "wikisteve@users.noreply.github.com",
    "373314608+tokenfurnacebot[bot]@users.noreply.github.com",
    "49699333+dependabot[bot]@users.noreply.github.com",
    "228544399+noizemind@users.noreply.github.com",
    "noreply@github.com",
}


def git(*args):
    return subprocess.check_output(["git", "--no-replace-objects", *args])


def check(base, head):
    for rev in (base, head):
        if not re.fullmatch("[0-9a-f]{40}", rev) or rev == "0" * 40:
            raise ValueError("Missing or invalid revision. Refusing an unbounded history check.")
        git("cat-file", "-e", rev + "^{commit}")
    if git("rev-parse", "--is-shallow-repository").strip() != b"false":
        raise ValueError("Full history required to identify new commits.")
    git("merge-base", base, head)
    records = git("log", "--format=%H%x00%ae%x00%ce", base + ".." + head, "--")
    errors = []
    for record in records.splitlines():
        sha, author, committer = record.decode("utf-8", "replace").split("\0")
        for role, email in (("author", author), ("committer", committer)):
            if email.lower() not in KNOWN:
                errors.append(f"{sha} {role} email is not a reviewed GitHub noreply address")
    print(f"Checked {len(records.splitlines())} new commits")
    return errors


if __name__ == "__main__":
    failures = check(*sys.argv[1:])
    for message in failures:
        print("::error::" + message)
    sys.exit(bool(failures))
