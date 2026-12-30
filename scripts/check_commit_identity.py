"""Check raw Git metadata introduced by one PR, merge group or branch push."""
import re
import subprocess
import sys

# Offline checks avoid disclosing contributor addresses to external services.
# Passing this check does not verify mailbox ownership or delivery.
RESERVED_SUFFIXES = {
    "local", "localhost", "invalid", "example", "test", "internal", "lan",
    "localdomain", "home", "corp", "arpa", "onion", "none", "fake",
}


def usable(email):
    local, sep, domain = email.casefold().partition("@")
    if not sep or not local or any(c.isspace() or ord(c) < 32 for c in email):
        return False
    if local.startswith(".") or local.endswith(".") or ".." in local:
        return False
    if local in {"placeholder", "your-email", "your_email", "changeme"}:
        return False
    try:
        domain = domain.encode("idna").decode("ascii")
    except UnicodeError:
        return False
    labels = domain.split(".")
    if len(labels) < 2 or len(domain) > 253 or labels[-1] in RESERVED_SUFFIXES:
        return False
    if ".".join(labels[-2:]) in {"example.com", "example.org", "example.net"}:
        return False
    if not re.fullmatch(r"[a-z]{2,63}|xn--[a-z0-9-]+", labels[-1]):
        return False
    return all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label)
               for label in labels)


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
            if not usable(email):
                errors.append(f"{sha} {role} email is missing, malformed, a placeholder or non-routable")
    print(f"Checked {len(records.splitlines())} new commits")
    return errors


if __name__ == "__main__":
    failures = check(*sys.argv[1:])
    for message in failures:
        print("::error::" + message)
    sys.exit(bool(failures))
