#!/usr/bin/env python3
"""Pool search-eval runs and draft relevance labels with Gemini.

Usage (from repo root):
  python3 -I scripts/search-eval/judge.py --dry-run     # build pool, print counts, no LLM call
  GEMINI_API_KEY=... python3 -I scripts/search-eval/judge.py
  python3 -I scripts/search-eval/judge.py --review > review.md

Label key of a query = label_key | pair_id | id. Queries sharing a key share pool and labels.
Labels with source "human" are never overwritten.
"""
import argparse
import glob
import json
import os
import sys
import time
import urllib.error
import urllib.request

DEFAULT_QUERIES = "src/test/resources/search-eval/queries.json"
DEFAULT_QRELS = "src/test/resources/search-eval/qrels.json"
DEFAULT_RUNS = "target/search-eval/runs"
DESC_CHARS = 800

PROMPT = """Bạn là người chấm độ liên quan cho hệ thống tìm việc làm.
Ý định tìm kiếm: {intent}
Các câu truy vấn có ý định này: {queries}

Các tin tuyển dụng cần chấm (mỗi tin chấm độc lập):
{jobs}

Chấm điểm từng tin:
2 = đúng ý định (vị trí này chính là thứ người tìm muốn)
1 = liên quan một phần (có dính tới ý định nhưng không phải vị trí chính)
0 = không liên quan
Nếu vai trò chính của tin là một vị trí khác và chỉ nhắc tới kỹ năng/từ khoá trong truy vấn thì tối đa 1 điểm.
Trả về mảng JSON, mỗi tin một phần tử, giữ nguyên job_id:
[{{"job_id": "<id>", "grade": 0|1|2, "reason": "<= 1 câu tiếng Việt"}}]"""

JOB_BLOCK = """### job_id: {job_id}
- Tiêu đề: {title}
- Công ty: {company}
- Kỹ năng: {skills}
- Ngành: {categories}
- Mô tả (cắt ngắn): {description}"""

GEMINI_BASE = os.environ.get("SEARCH_EVAL_GEMINI_URL", "https://generativelanguage.googleapis.com/v1beta")


class DailyQuotaExhausted(Exception):
    pass


class KeyPool:
    """Comma-separated keys; rotate on 429, drop keys whose daily quota is gone."""

    def __init__(self, raw):
        self.keys = [k.strip() for k in raw.split(",") if k.strip()]
        self.i = 0

    def current(self):
        return self.keys[self.i % len(self.keys)]

    def rotate(self):
        self.i = (self.i + 1) % len(self.keys)

    def drop_current(self):
        del self.keys[self.i % len(self.keys)]
        if self.keys:
            self.i %= len(self.keys)


def _is_daily_quota(body):
    low = body.lower()
    return "per day" in low or "perday" in low


def _retry_delay(body):
    try:
        for det in json.loads(body).get("error", {}).get("details", []):
            rd = det.get("retryDelay")
            if rd:
                return float(str(rd).rstrip("s"))
    except (ValueError, AttributeError):
        pass
    return None


def gemini_batch(pool, model, prompt, job_ids):
    """Returns {job_id: (grade, reason)} for valid items; missing/invalid items are left out."""
    body = {
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": {
            "temperature": 0,
            "responseMimeType": "application/json",
            "responseSchema": {
                "type": "ARRAY",
                "items": {
                    "type": "OBJECT",
                    "properties": {"job_id": {"type": "STRING"}, "grade": {"type": "INTEGER"},
                                   "reason": {"type": "STRING"}},
                    "required": ["job_id", "grade", "reason"],
                },
            },
        },
    }
    data_bytes = json.dumps(body).encode()
    url = f"{GEMINI_BASE}/models/{model}:generateContent"
    attempt = 0
    while True:
        req = urllib.request.Request(url, data=data_bytes, headers={
            "Content-Type": "application/json", "x-goog-api-key": pool.current()})
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                data = json.load(r)
            break
        except urllib.error.HTTPError as e:
            err = e.read().decode("utf-8", "replace")
            if e.code == 429:
                if _is_daily_quota(err):
                    pool.drop_current()
                    if not pool.keys:
                        raise DailyQuotaExhausted(err[:300])
                    print(f"  key daily quota exhausted, {len(pool.keys)} key(s) left", file=sys.stderr, flush=True)
                    continue
                if len(pool.keys) > 1 and attempt % len(pool.keys) != len(pool.keys) - 1:
                    pool.rotate()
                    attempt += 1
                    continue
            if e.code in (429, 500, 503) and attempt < 8:
                delay = (_retry_delay(err) if e.code == 429 else None) or min(2 ** min(attempt, 4) * 5, 60)
                print(f"  HTTP {e.code}, sleep {delay:.0f}s", file=sys.stderr, flush=True)
                time.sleep(delay)
                pool.rotate()
                attempt += 1
                continue
            raise
    text = data["candidates"][0]["content"]["parts"][0]["text"]
    items = json.loads(text)
    if isinstance(items, dict):
        items = items.get("items") or items.get("results") or []
    wanted = set(job_ids)
    out = {}
    for it in items if isinstance(items, list) else []:
        try:
            jid = str(it["job_id"]).strip()
            grade = int(it["grade"])
        except (KeyError, TypeError, ValueError):
            continue
        if jid in wanted and grade in (0, 1, 2) and jid not in out:
            out[jid] = (grade, str(it.get("reason", "")))
    return out


def label_key(q):
    return q.get("label_key") or q.get("pair_id") or q["id"]


def load_json(path, default):
    if not os.path.exists(path):
        return default
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def build_pool(queries, runs_dir, depth):
    by_key = {}
    for q in queries:
        by_key.setdefault(label_key(q), []).append(q)
    pool = {k: [] for k in by_key}
    files = sorted(glob.glob(os.path.join(runs_dir, "*.json")))
    for path in files:
        run = load_json(path, {})
        results = run["results"] if isinstance(run.get("results"), dict) else run
        for qid, job_ids in results.items():
            if not isinstance(job_ids, list):
                continue
            q = next((x for x in queries if x["id"] == qid), None)
            if q is None:
                continue
            seen = pool[label_key(q)]
            for jid in job_ids[:depth]:
                if jid not in seen:
                    seen.append(jid)
    return by_key, pool, files


def es_mget(es_url, ids):
    docs = {}
    for i in range(0, len(ids), 200):
        body = json.dumps({"ids": ids[i:i + 200]}).encode()
        req = urllib.request.Request(
            es_url.rstrip("/") + "/_mget?_source=title,company_name,skills.name,categories.name,description",
            data=body, headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=30) as r:
            for d in json.load(r)["docs"]:
                if d.get("found"):
                    docs[d["_id"]] = d["_source"]
    return docs


def save(path, qrels):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(qrels, f, ensure_ascii=False, indent=2, sort_keys=True)
    os.replace(tmp, path)


def review(qrels, by_key, es_url, fmt):
    ids = sorted({j for v in qrels.values() for j in v})
    docs = es_mget(es_url, ids) if ids else {}
    if fmt == "csv":
        import csv
        w = csv.writer(sys.stdout)
        w.writerow(["intent_key", "job_id", "title", "company", "grade", "source", "reason"])
    for key in sorted(qrels):
        if fmt == "md":
            qs = by_key.get(key, [])
            print(f"\n## {key}\n{qs[0]['intent'] if qs else ''}\nQueries: {', '.join(q['query'] for q in qs)}\n")
            print("| job_id | title | company | grade | source | reason |\n|---|---|---|---|---|---|")
        for jid, lab in sorted(qrels[key].items(), key=lambda x: -x[1]["grade"]):
            d = docs.get(jid, {})
            row = [key, jid, d.get("title", ""), d.get("company_name", ""), lab["grade"], lab["source"], lab.get("reason", "")]
            if fmt == "csv":
                w.writerow(row)
            else:
                print("| " + " | ".join(str(c).replace("|", "/") for c in row[1:]) + " |")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--queries", default=DEFAULT_QUERIES)
    ap.add_argument("--qrels", default=DEFAULT_QRELS)
    ap.add_argument("--runs", default=DEFAULT_RUNS)
    ap.add_argument("--depth", type=int, default=20)
    ap.add_argument("--es", default=os.environ.get("ELASTICSEARCH_URL", "http://localhost:9200").rstrip("/") + "/jobs")
    ap.add_argument("--dry-run", action="store_true", help="build pool and print counts only")
    ap.add_argument("--review", choices=["md", "csv"], nargs="?", const="md")
    args = ap.parse_args()

    queries = load_json(args.queries, [])
    qrels = load_json(args.qrels, {})
    by_key, pool, files = build_pool(queries, args.runs, args.depth)

    if args.review:
        review(qrels, by_key, args.es, args.review)
        return

    todo = {k: [j for j in v if j not in qrels.get(k, {})] for k, v in pool.items()}
    total = sum(len(v) for v in pool.values())
    pending = sum(len(v) for v in todo.values())
    print(f"runs={len(files)} {[os.path.basename(f) for f in files]}", file=sys.stderr)
    print(f"queries={len(queries)} intent_keys={len(pool)} pooled_pairs={total} already_labeled={total - pending} to_judge={pending}",
          file=sys.stderr)
    for k in sorted(pool):
        print(f"  {k}: pool={len(pool[k])} todo={len(todo[k])}", file=sys.stderr)
    if args.dry_run or pending == 0:
        return

    raw_keys = os.environ.get("GEMINI_API_KEY", "")
    pool_keys = KeyPool(raw_keys)
    if not pool_keys.keys:
        sys.exit("GEMINI_API_KEY is not set")
    model = os.environ.get("SEARCH_EVAL_JUDGE_MODEL", "gemini-3.5-flash-lite")
    batch_size = max(1, int(os.environ.get("SEARCH_EVAL_BATCH", "10")))
    docs = es_mget(args.es, sorted({j for v in todo.values() for j in v}))
    done = 0
    labelled = total - pending
    try:
        for key in sorted(todo):
            qs = by_key[key]
            jids = []
            for jid in todo[key]:
                if jid in docs:
                    jids.append(jid)
                else:
                    print(f"  skip {jid}: not found in ES", file=sys.stderr)
            for i in range(0, len(jids), batch_size):
                batch = jids[i:i + batch_size]
                blocks = []
                for jid in batch:
                    d = docs[jid]
                    blocks.append(JOB_BLOCK.format(
                        job_id=jid,
                        title=d.get("title", ""),
                        company=d.get("company_name", ""),
                        skills=", ".join(s.get("name", "") for s in d.get("skills") or []),
                        categories=", ".join(c.get("name", "") for c in d.get("categories") or []),
                        description=(d.get("description") or "")[:DESC_CHARS],
                    ))
                prompt = PROMPT.format(intent=qs[0]["intent"], queries=", ".join(q["query"] for q in qs),
                                       jobs="\n\n".join(blocks))
                try:
                    got = gemini_batch(pool_keys, model, prompt, batch)
                except DailyQuotaExhausted:
                    raise
                except Exception as e:  # keep going; unlabeled pairs are retried next run
                    print(f"  fail {key} batch of {len(batch)}: {type(e).__name__}", file=sys.stderr, flush=True)
                    continue
                for jid, (grade, reason) in got.items():
                    cur = qrels.setdefault(key, {}).get(jid)
                    if cur is None:
                        qrels[key][jid] = {"grade": grade, "reason": reason, "source": "llm"}
                        done += 1
                        labelled += 1
                save(args.qrels, qrels)
                miss = len(batch) - len(got)
                print(f"  {key}: +{len(got)}/{len(batch)}" + (f" ({miss} missing)" if miss else "")
                      + f" | labelled {labelled}/{total}", file=sys.stderr, flush=True)
    except DailyQuotaExhausted as e:
        save(args.qrels, qrels)
        sys.exit(f"Gemini daily quota exhausted for all keys; saved {labelled}/{total} labels to {args.qrels}. "
                 f"Re-run tomorrow (or add keys) to continue. Detail: {e}")
    save(args.qrels, qrels)
    print(f"judged {done}/{pending} -> {args.qrels} (labelled {labelled}/{total})", file=sys.stderr, flush=True)

if __name__ == "__main__":
    main()
