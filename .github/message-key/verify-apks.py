#!/usr/bin/env python3
"""Validate exact frozen cross-app APKs from the current manual Actions run."""
import hashlib
import json
import os
from pathlib import Path
import re
import sys

ROLES = {"messages": ("Shomer-TCL/flip-messages", "GITHUB_SHA"),
         "phone": ("Shomer-TCL/DumberKit-Phone", "PHONE_REF"),
         "contacts": ("Shomer-TCL/DumberKit-Contacts", "CONTACTS_REF")}
MAX_APK = 100 * 1024 * 1024


def verified(root, output, environ=os.environ):
    run_id = int(environ.get("APK_RUN_ID") or environ["GITHUB_RUN_ID"])
    current_attempt = int(environ.get("APK_RUN_ATTEMPT") or environ["GITHUB_RUN_ATTEMPT"])
    selections = {}
    candidates = {}
    for path in root.iterdir():
        m = re.fullmatch(r"message-key-build-(messages|phone|contacts)-([1-9][0-9]*)-([1-9][0-9]*)", path.name)
        if not m or not path.is_dir() or int(m[2]) != run_id or int(m[3]) > current_attempt:
            raise ValueError("Unexpected same-run artifact directory")
        candidates.setdefault(m[1], []).append((int(m[3]), path))
    for role, (repo, env) in ROLES.items():
        commit = (environ.get("APK_RECIPE_SHA") or environ[env]) if role == "messages" else environ[env]
        if not re.fullmatch(r"[0-9a-f]{40}", commit) or not candidates.get(role):
            raise ValueError(f"{role}: missing frozen ref or build")
        # On a failed-job rerun, previous successful build artifacts are still valid.
        # On a full rerun use the new attempts; require latest artifact to match the
        # exact frozen ref, never silently fall back past a corrupt current artifact.
        attempt, path = max(candidates[role])
        if {p.name for p in path.iterdir()} != {"input.apk", "proof.json"}:
            raise ValueError(f"{role}: wrong artifact contents")
        apk = path / "input.apk"
        proof_file = path / "proof.json"
        if apk.is_symlink() or proof_file.is_symlink() or not 0 < apk.stat().st_size <= MAX_APK or not 0 < proof_file.stat().st_size <= 4096:
            raise ValueError(f"{role}: invalid fixture files")
        data = apk.read_bytes()
        proof = json.loads(proof_file.read_text())
        expected = {"role": role, "repo": repo, "commit": commit, "run_id": run_id, "attempt": attempt,
                    "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        if proof != expected:
            raise ValueError(f"{role}: fixture provenance/checksum mismatch")
        selections[role] = (data, proof)
    output.mkdir(exist_ok=False)
    for role, (data, _) in selections.items():
        (output / f"{role}.apk").write_bytes(data)
    proof = {role: item[1] for role, item in selections.items()}
    (output / "proof.json").write_text(json.dumps(proof, indent=2, sort_keys=True) + "\n")
    print(json.dumps(proof, sort_keys=True))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("usage: verify-apks.py same-run-artifacts output-directory")
    verified(Path(sys.argv[1]), Path(sys.argv[2]))
