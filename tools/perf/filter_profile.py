"""Filter actual ART text rules to first-party descriptors without synthesizing rules."""
import argparse
import pathlib
import re

OWNER = "Lcom/shomer/messages/"
RULE = re.compile(r"^(?:[HSP]{1,3})?(L[^;\s*]+;)(?:->[^\s*]+)?$")

def filter_profile(lines):
    rules = set()
    for line in lines:
        line = line.strip()
        # ART may output inline-cache targets after '+'. Strip the recorded
        # cache data, not the observed method, to avoid including unrelated classes.
        line = line.split("+", 1)[0]
        match = RULE.fullmatch(line)
        if not match or not match.group(1).startswith(OWNER):
            continue
        if "->" in line and not re.match(r"^[HSP]{1,3}L", line):
            # Real ART method rules have one or more H/S/P flags.
            continue
        rules.add(line)
    return sorted(rules)

def main():
    p = argparse.ArgumentParser()
    p.add_argument("input", type=pathlib.Path)
    p.add_argument("output", type=pathlib.Path)
    a = p.parse_args()
    out = filter_profile(a.input.read_text().splitlines())
    methods = sum("->" in x for x in out)
    classes = len(out)-methods
    assert methods >= 20 and classes >= 1, f"Unexpectedly sparse observed profile: {methods} methods, {classes} classes"
    for owner in ("App;", "ui/MainActivity;", "ui/ThreadActivity;", "ui/SearchActivity;"):
        assert any(OWNER+owner in x for x in out), f"Journey coverage missing {owner}"
    a.output.write_text("\n".join(out)+"\n")
    print(f"Observed first-party profile: {methods} explicit methods and {classes} explicit classes")
if __name__ == "__main__":
    main()
