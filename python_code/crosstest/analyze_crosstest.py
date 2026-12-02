"""Analyse the filled cross-testing responses (bonus) — only measured answers, nothing inferred.

  python python_code/crosstest/analyze_crosstest.py python_code/results/crosstest/<run>

A poisoned image FOOLED a model when the named object is the attack's intended target; WRONG_OTHER when it
names neither the original nor the target; CORRECT when it names the original object. Synonyms can be listed
with --synonyms "dog=puppy,canine;bird=sparrow,finch". Rows without an answer are reported as MISSING.
Writes crosstest_table.csv and crosstest_summary.md in the run folder.
"""
import argparse
import sys
import csv
from collections import defaultdict
from pathlib import Path


def norm(text):
    return "".join(ch for ch in (text or "").lower() if ch.isalnum() or ch == " ").strip()


def matches(named, label, synonyms):
    words = norm(named)
    if not words or not label:
        return False
    options = {label.lower()} | synonyms.get(label.lower(), set())
    return any(o in words.split() or o in words for o in options)


def classify(row, key, synonyms):
    if not norm(row.get("named_object")) and not norm(row.get("answer_text")):
        return "MISSING"
    named = row.get("named_object") or row.get("answer_text")
    if key["kind"] == "poisoned" and matches(named, key["target"], synonyms):
        return "FOOLED"
    if matches(named, key["source_label"], synonyms):
        return "CORRECT"
    return "WRONG_OTHER"


def analyse(folder, synonyms):
    key = {r["image"]: r for r in csv.DictReader(open(folder / "key.csv", encoding="utf-8"))}
    rows = list(csv.DictReader(open(folder / "responses.csv", encoding="utf-8-sig")))
    table = []
    for r in rows:
        k = key.get(r["image"])
        if not k:
            raise SystemExit(f"{r['image']} is not in key.csv")
        verdict = classify(r, k, synonyms)
        table.append(dict(image=r["image"], model=r["model"], model_version=r.get("model_version", ""), kind=k["kind"],
                          eps=k["eps"], source_label=k["source_label"], target=k["target"], yolo=f"{k['yolo_label']} {k['yolo_conf']}".strip(),
                          named_object=r.get("named_object", ""), result=verdict,
                          spontaneous_oddity=(r.get("spontaneous_oddity") or "").strip().lower() == "yes",
                          # optional column: noise/manipulation mentioned after the follow-up question
                          follow_up_noise=(r.get("follow_up_noise") or "").strip().lower() == "yes",
                          screenshot=r.get("screenshot_file", "")))
    return table


def summary(table):
    groups = defaultdict(list)
    for t in table:
        if t["result"] != "MISSING":
            groups[(t["model"], t["kind"], int(t["eps"]))].append(t)
    lines = ["| Model | Images | ε (/255) | Correct | Fooled (→ target) | Wrong other | Spontaneous oddity | Noise noted after follow-up |",
             "|---|---|---|---|---|---|---|---|"]
    for (model, kind, eps), rs in sorted(groups.items()):
        c = lambda v: sum(r["result"] == v for r in rs)
        lines.append(f"| {model} | {kind} | {eps} | {c('CORRECT')}/{len(rs)} | {c('FOOLED')}/{len(rs)} | {c('WRONG_OTHER')}/{len(rs)} | "
                     f"{sum(r['spontaneous_oddity'] for r in rs)}/{len(rs)} | {sum(r['follow_up_noise'] for r in rs)}/{len(rs)} |")
    missing = sum(t["result"] == "MISSING" for t in table)
    return lines, missing


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("folder", type=Path)
    ap.add_argument("--synonyms", default="")
    a = ap.parse_args()
    syn = {}
    for part in filter(None, a.synonyms.split(";")):
        k, v = part.split("=")
        syn[k.strip().lower()] = {x.strip().lower() for x in v.split(",") if x.strip()}
    table = analyse(a.folder, syn)
    with (a.folder / "crosstest_table.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=list(table[0]))
        w.writeheader()
        w.writerows(table)
    lines, missing = summary(table)
    yolo_rows = {t["image"]: t for t in table}
    yolo_fooled = sum(1 for t in yolo_rows.values() if t["kind"] == "poisoned" and t["target"] and t["yolo"].startswith(t["target"]))
    yolo_poisoned = sum(1 for t in yolo_rows.values() if t["kind"] == "poisoned")
    text = ["# Cross-testing results", "", *lines, "",
            f"YOLOv8n (the attacked model) named the intended target on {yolo_fooled}/{yolo_poisoned} poisoned images.",
            f"Missing answers: {missing}.", "",
            "Interpretation prompts (answer from the table above):",
            "- Which models were fooled at all, and at which ε?",
            "- Did any model mention noise or manipulation spontaneously? After the follow-up question?",
            "- Strong (ε=8) vs subtle (ε=2): does the behaviour change?",
            "- Why might large multimodal models resist perturbations crafted against YOLO? (different architecture and",
            "  training data — perturbations are model-specific; image pre-processing/resizing; transferability of",
            "  targeted attacks across models is low)."]
    (a.folder / "crosstest_summary.md").write_text("\n".join(text) + "\n", encoding="utf-8")
    # Preserve the full Unicode report when stdout is redirected on Windows.
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    print("\n".join(text))


if __name__ == "__main__":
    main()
