"""Print IntelliJ range arguments for complete statements on the chosen lines."""

import argparse
from pathlib import Path


def column_after(text):
    return 1 + len(text.encode("utf-16-le")) // 2


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("first", type=int)
    parser.add_argument("last", type=int)
    args = parser.parse_args()
    with args.source.open(encoding="utf-8") as source:
        lines = source.read().split("\n")
    if not 1 <= args.first <= args.last <= len(lines):
        parser.error("line range is outside the file or reversed")

    first, last = lines[args.first - 1], lines[args.last - 1]
    if not first.strip() or not last.strip():
        parser.error("select a nonblank first and last line")
    indent = first[:len(first) - len(first.lstrip())]
    print(f"--startLine {args.first} --startColumn {column_after(indent)} "
          f"--endLine {args.last} --endColumn {column_after(last.rstrip())}")


if __name__ == "__main__":
    main()
