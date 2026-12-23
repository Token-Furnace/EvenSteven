"""Structural mutation helpers for the engineFree guard wiring tests.

Shared by test_check_engine_linphone.py and test_engine_free.py. #831 added
an exclude block and a second (file) dependency inside the `if (!engineFree)`
guard of app/build.gradle.kts, so exact-text str.replace anchors go stale and
the mutation silently does nothing. These helpers locate the guard and the
dependency statements by structure (balanced braces, statement extent), so a
mutation keeps testing the checker whatever the wiring body is.
"""

import re


def brace_span(text, open_index):
    """Index just past the '}' matching the '{' at open_index."""
    depth = 0
    for i in range(open_index, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return i + 1
    raise AssertionError("unbalanced braces")


def guard_around(text, index):
    """(if_start, open_brace, end) of the if (!engineFree) {..} holding index."""
    for m in re.finditer(r"if\s*\(\s*!\s*engineFree\s*\)\s*\{", text):
        open_index = m.end() - 1
        end = brace_span(text, open_index)
        if open_index < index < end:
            return m.start(), open_index, end
    raise AssertionError(f"no if (!engineFree) guard around index {index}")


def statement_span(text, start):
    """Index just past a dependency statement at start: the call, an optional
    trailing { ... } configuration block, and its line end."""
    depth = 0
    i = start
    while i < len(text):
        if text[i] == "(":
            depth += 1
        elif text[i] == ")":
            depth -= 1
            if depth == 0:
                i += 1
                break
        i += 1
    j = i
    while j < len(text) and text[j] in " \t":
        j += 1
    if j < len(text) and text[j] == "{":
        i = brace_span(text, j)
    while i < len(text) and text[i] != "\n":
        i += 1
    return min(i + 1, len(text))


def dedent_guard_body(body):
    """Guard body is indented one level deeper than the dependency block."""
    return "\n".join(
        line[4:] if line.startswith("    ") else line for line in body.split("\n")
    )


def _anchor(text, pattern):
    m = re.search(pattern, text)
    if m is None:
        raise AssertionError(f"no {pattern!r} in app/build.gradle.kts")
    return m


def unwrap_guard(text, anchor_pattern):
    """Remove the if (!engineFree) wrapper around the anchored statement: the
    dependency stays declared, just unguarded."""
    m = _anchor(text, anchor_pattern)
    start, open_index, end = guard_around(text, m.start())
    body = dedent_guard_body(text[open_index + 1:end - 1])
    return text[:start] + body + text[end:]


def move_statement_out_of_guard(text, pattern):
    """Move one dependency statement from inside the guard to just after its
    closing brace; the statement text (exclude block included) is kept."""
    m = _anchor(text, pattern)
    _, _, end = guard_around(text, m.start())
    stmt_end = statement_span(text, m.start())
    stmt = dedent_guard_body(text[m.start():stmt_end])
    removed = stmt_end - m.start()
    mutated = text[:m.start()] + text[stmt_end:]
    newline = mutated.index("\n", end - removed) + 1
    return mutated[:newline] + stmt + mutated[newline:]
