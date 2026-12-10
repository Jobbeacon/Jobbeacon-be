# search-eval judge

Pools top-20 of every run in `target/search-eval/runs/*.json` (produced by the Java runner: `{"config", "index", "doc_count", "generated_at", "results": {"<query_id>": [job_id, ...]}, "latency_ms"}`; a flat `{"<query_id>": [...]}` file is also accepted)
per intent key (`label_key` | `pair_id` | `id` from `src/test/resources/search-eval/queries.json`), fetches docs from ES (`_mget`)
and drafts 0/1/2 labels with Gemini into `src/test/resources/search-eval/qrels.json`.

```bash
python3 -I scripts/search-eval/judge.py --dry-run          # counts only, no LLM
GEMINI_API_KEY=... python3 -I scripts/search-eval/judge.py # label missing (intent_key, job_id) pairs only
python3 -I scripts/search-eval/judge.py --review > review.md   # or --review csv
```

Env: `GEMINI_API_KEY` (comma-separated for several keys, one per project; rotates on 429), `SEARCH_EVAL_JUDGE_MODEL` (default `gemini-3.5-flash-lite`), `SEARCH_EVAL_BATCH` (jobs per request, same intent key, default 10), `ELASTICSEARCH_URL` (default `http://localhost:9200`), `SEARCH_EVAL_GEMINI_URL` (API base, for a local stub).

Quota: one request grades a batch of jobs (free tier ~500 req/day → ~5000 labels/day at batch 10). Jobs missing from the answer, or with an unknown `job_id`/grade outside 0..2, stay unlabelled and are retried next run. Daily-quota 429 (`PerDay`) drops that key; when no key is left the script saves and exits (code 1) — just re-run later. Per-minute 429 rotates to the next key, otherwise sleeps the `retryDelay` from the error (or backs off). Progress `labelled N/total` is printed after each batch.

Human review: edit `qrels.json` directly, set `grade` and change `"source"` to `"human"`. Human labels are never overwritten.

Do not edit `qrels.json` while `judge.py` is running: it rewrites the whole file after every batch and your edits would be lost.
