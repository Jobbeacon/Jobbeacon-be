#!/usr/bin/env python3
"""Human review of the LLM draft labels (qrels.json), blind, with agreement stats.

  python3 -I scripts/search-eval/review.py sample [--n 180] [--seed 42] [--out review.csv]
      Stratified sample (by intent key x LLM grade) of LLM-labelled pairs -> CSV WITHOUT the LLM grade
      (blind review). The LLM grades of the sample are kept in <out>.key.json.
  (fill the human_grade column: 0, 1 or 2; leave empty to skip a row)
  python3 -I scripts/search-eval/review.py apply [--csv review.csv] [--dry-run]
      Computes agreement (raw, Cohen's kappa, quadratic weighted kappa, confusion matrix) against the LLM
      grades, then writes the human grades into qrels.json with source "human" (unless --dry-run).

Grade scale: 2 = the job is what the query intends, 1 = partly related (neighbouring role, or the job only
mentions the skill while its main role is different), 0 = unrelated.
"""
import argparse
import csv
import json
import os
import random
import sys
import urllib.request
from collections import defaultdict

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
RES = os.path.join(ROOT, "src", "test", "resources", "search-eval")
QRELS = os.path.join(RES, "qrels.json")
QUERIES = os.path.join(RES, "queries.json")
ES = os.environ.get("ELASTICSEARCH_URL", "http://localhost:9200")


def load_json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def intent_info():
    data = load_json(QUERIES)
    queries = data if isinstance(data, list) else data["queries"]
    info = defaultdict(lambda: {"queries": [], "intent": ""})
    for q in queries:
        key = q.get("label_key") or q.get("pair_id") or q["id"]
        info[key]["queries"].append(q["query"])
        info[key]["intent"] = info[key]["intent"] or q.get("intent", "")
        info[key]["group"] = q.get("group", "")
    return info


def fetch_docs(ids):
    body = json.dumps({"ids": ids}).encode()
    req = urllib.request.Request(
        f"{ES}/jobs/_mget?_source=title,company_name,skills.name,categories,description",
        data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        docs = json.load(r)["docs"]
    out = {}
    for d in docs:
        s = d.get("_source") or {}
        cats = s.get("categories") or []
        cats = [c.get("name", c) if isinstance(c, dict) else c for c in cats]
        desc = " ".join((s.get("description") or "").split())
        out[d["_id"]] = {
            "title": s.get("title", ""),
            "company": s.get("company_name", ""),
            "skills": ", ".join(x.get("name", "") for x in (s.get("skills") or [])),
            "categories": ", ".join(map(str, cats)),
            "description": desc[:400],
        }
    return out


def cmd_sample(args):
    qrels = load_json(QRELS)
    info = intent_info()
    strata = defaultdict(list)
    for key, jobs in qrels.items():
        for job_id, lab in jobs.items():
            if lab.get("source") == "llm":
                strata[(key, lab["grade"])].append(job_id)
    rng = random.Random(args.seed)
    keys = sorted(strata)
    for k in keys:
        rng.shuffle(strata[k])
    # Round-robin over strata so every intent and every grade is represented.
    picked = []
    while len(picked) < args.n and any(strata[k] for k in keys):
        for k in keys:
            if strata[k] and len(picked) < args.n:
                picked.append((k[0], strata[k].pop(), k[1]))
    rng.shuffle(picked)
    docs = {}
    ids = sorted({j for _, j, _ in picked})
    for i in range(0, len(ids), 200):
        docs.update(fetch_docs(ids[i:i + 200]))
    with open(args.out, "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["row", "intent_key", "group", "queries", "intent", "job_id", "title", "company",
                    "skills", "categories", "description", "human_grade", "note"])
        for i, (key, job_id, _) in enumerate(picked, 1):
            d = docs.get(job_id, {})
            w.writerow([i, key, info[key].get("group", ""), " | ".join(info[key]["queries"]), info[key]["intent"],
                        job_id, d.get("title", ""), d.get("company", ""), d.get("skills", ""),
                        d.get("categories", ""), d.get("description", ""), "", ""])
    with open(args.out + ".key.json", "w", encoding="utf-8") as f:
        json.dump({f"{k}|{j}": g for k, j, g in picked}, f)
    by_grade = defaultdict(int)
    for _, _, g in picked:
        by_grade[g] += 1
    print(f"wrote {len(picked)} rows -> {args.out} (LLM grades hidden; key: {args.out}.key.json)")
    print("LLM grade mix in sample:", dict(sorted(by_grade.items())), "| intents:", len({k for k, _, _ in picked}))


def kappa(pairs, weighted):
    cats = [0, 1, 2]
    n = len(pairs)
    obs = [[0] * 3 for _ in cats]
    for h, l in pairs:
        obs[h][l] += 1
    rows = [sum(obs[i]) for i in cats]
    cols = [sum(obs[i][j] for i in cats) for j in cats]
    w = (lambda i, j: (i - j) ** 2 / 4) if weighted else (lambda i, j: 0 if i == j else 1)
    po = sum(w(i, j) * obs[i][j] for i in cats for j in cats) / n
    pe = sum(w(i, j) * rows[i] * cols[j] for i in cats for j in cats) / (n * n)
    return (1 - po / pe) if pe else float("nan"), obs


def cmd_apply(args):
    key = load_json(args.csv + ".key.json")
    rows = []
    with open(args.csv, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            g = (r.get("human_grade") or "").strip()
            if g == "":
                continue
            if g not in ("0", "1", "2"):
                sys.exit(f"row {r['row']}: human_grade must be 0, 1 or 2, got {g!r}")
            rows.append((r["intent_key"], r["job_id"], int(g), (r.get("note") or "").strip()))
    if not rows:
        sys.exit("no human_grade filled in")
    pairs = [(h, key[f"{k}|{j}"]) for k, j, h, _ in rows]
    n = len(pairs)
    raw = sum(h == l for h, l in pairs) / n
    k, obs = kappa(pairs, weighted=False)
    kw, _ = kappa(pairs, weighted=True)
    binary = sum((h >= 1) == (l >= 1) for h, l in pairs) / n
    print(f"reviewed: {n}")
    print(f"raw agreement: {raw:.3f} | relevant(>=1) agreement: {binary:.3f}")
    print(f"Cohen's kappa: {k:.3f} | quadratic weighted kappa: {kw:.3f}")
    print("confusion (rows = human, cols = LLM):")
    print("        LLM0  LLM1  LLM2")
    for i in range(3):
        print(f"  H{i}  " + "".join(f"{obs[i][j]:6d}" for j in range(3)))
    if args.dry_run:
        print("dry-run: qrels.json not changed")
        return
    qrels = load_json(QRELS)
    for k_, j, h, note in rows:
        old = qrels[k_][j]
        qrels[k_][j] = {"grade": h, "reason": note or old.get("reason", ""), "source": "human", "llm_grade": old["grade"]}
    tmp = QRELS + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(qrels, f, ensure_ascii=False, indent=2)
    os.replace(tmp, QRELS)
    print(f"wrote {n} human labels -> {QRELS}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("sample")
    s.add_argument("--n", type=int, default=180)
    s.add_argument("--seed", type=int, default=42)
    s.add_argument("--out", default=os.path.join(ROOT, "target", "search-eval", "review.csv"))
    a = sub.add_parser("apply")
    a.add_argument("--csv", default=os.path.join(ROOT, "target", "search-eval", "review.csv"))
    a.add_argument("--dry-run", action="store_true")
    args = p.parse_args()
    {"sample": cmd_sample, "apply": cmd_apply}[args.cmd](args)


if __name__ == "__main__":
    main()
