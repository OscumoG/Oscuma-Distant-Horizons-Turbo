#!/usr/bin/env python3
"""Detect server errors, excluding only the known controlled refresh deferrals."""
import argparse
import pathlib
import re

ANSI = re.compile(r"\x1b\[[0-9;]*m")
SUSPECT = re.compile(r"Exception|ERROR\]|SEVERE\]|Cannot invoke|\b\w*Error\b")
EXPECTED = re.compile(
    r"^\[\d{2}:\d{2}:\d{2} INFO\]: \[DHS\] \[DEBUG\] LOD refresh deferred: "
    r"(?:CancellationException|RejectedExecutionException)$"
)


def server_errors(lines, from_line=1):
    if from_line < 1:
        raise ValueError("Log line numbers start at one")
    errors = []
    for number, raw in enumerate(lines, 1):
        if number < from_line:
            continue
        line = ANSI.sub("", raw).rstrip("\r\n")
        if SUSPECT.search(line) and not EXPECTED.fullmatch(line):
            errors.append(line)
            if len(errors) == 5:
                break
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=pathlib.Path)
    parser.add_argument("from_line", type=int)
    args = parser.parse_args()
    with args.log.open(encoding="utf-8", errors="replace") as stream:
        for error in server_errors(stream, args.from_line):
            print(error)


if __name__ == "__main__":
    main()
