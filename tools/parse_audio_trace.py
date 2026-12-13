#!/usr/bin/env python3
"""解析 OpenHC 的 audio.trace，输出摘要和可选 CSV。用法：
    python3 parse_audio_trace.py audio.trace
    python3 parse_audio_trace.py audio.trace --csv records.csv
格式见项目 docs/audio-trace.md。全部小端。
"""
import argparse
import csv
import struct
from collections import Counter, defaultdict

HEADER = struct.Struct("<8sHHHHQQ")
RECORD = struct.Struct("<QIIHHHBBBB6x")
MAGIC = b"OHAUDIO1"
ACTIONS = {0: "enqueue", 1: "drop_unplayable", 2: "drop_duplicate", 3: "drop_overflow", 4: "drop_stale", 5: "session_end"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("trace")
    ap.add_argument("--csv")
    args = ap.parse_args()
    data = open(args.trace, "rb").read()
    if len(data) < HEADER.size:
        raise SystemExit("文件太短，不是 audio.trace")
    magic, version, header_size, record_size, _flags, start_wall, start_elapsed = HEADER.unpack_from(data)
    if magic != MAGIC:
        raise SystemExit("魔数不对：%r" % magic)
    if header_size != HEADER.size or record_size != RECORD.size:
        raise SystemExit("不支持的版本/记录长度：header=%d record=%d" % (header_size, record_size))
    n = (len(data) - header_size) // record_size
    rows = []
    for i in range(n):
        off = header_size + i * record_size
        t_us, wire_len, payload_len, seq, q_before, q_after, route, flags, action, _ = RECORD.unpack_from(data, off)
        rows.append({
            "t_us": t_us, "wire_len": wire_len, "payload_len": payload_len, "seq": seq,
            "queue_before_ms": q_before, "queue_after_ms": q_after, "route": route,
            "flags": flags, "action": action,
        })
    print("trace: %s" % args.trace)
    print("version=%d start_wall_ms=%d start_elapsed_us=%d records=%d" % (version, start_wall, start_elapsed, n))
    if not rows:
        return
    actions = Counter(r["action"] for r in rows)
    routes = Counter(r["route"] for r in rows)
    print("actions: " + ", ".join("%s=%d" % (ACTIONS.get(k, k), v) for k, v in sorted(actions.items())))
    print("routes: " + ", ".join("%d=%d" % (k, v) for k, v in sorted(routes.items())))
    # 到达间隔：按所有记录，排除 action=2 的重复控制连接？保留全部，另给去重后的。
    for label, subset in (("all", rows), ("enqueued", [r for r in rows if r["action"] == 0])):
        ts = [r["t_us"] for r in subset]
        gaps = [b - a for a, b in zip(ts, ts[1:])]
        if not gaps:
            continue
        gaps_sorted = sorted(gaps)
        def pct(p):
            return gaps_sorted[min(len(gaps_sorted) - 1, int(len(gaps_sorted) * p))]
        print("%s frames=%d gap_ms p50=%.1f p95=%.1f p99=%.1f max=%.1f >200ms=%d >500ms=%d >1000ms=%d" % (
            label, len(subset), pct(.5) / 1000, pct(.95) / 1000, pct(.99) / 1000,
            gaps_sorted[-1] / 1000, sum(g >= 200_000 for g in gaps), sum(g >= 500_000 for g in gaps),
            sum(g >= 1_000_000 for g in gaps)))
    q = [r["queue_after_ms"] for r in rows if r["action"] == 0]
    if q:
        qs = sorted(q)
        print("queue_after_ms p50=%d p95=%d max=%d" % (qs[len(qs) // 2], qs[int(len(qs) * .95)], qs[-1]))
    # 序号跳变
    by_route = defaultdict(list)
    for r in rows:
        by_route[r["route"]].append(r["seq"])
    for route, seqs in sorted(by_route.items()):
        jumps = 0
        for a, b in zip(seqs, seqs[1:]):
            d = (b - a) & 0xFFFF
            if d not in (0, 1):
                jumps += 1
        print("route %d seq_jumps=%d" % (route, jumps))
    if args.csv:
        with open(args.csv, "w", newline="", encoding="utf-8") as f:
            wr = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
            wr.writeheader()
            wr.writerows(rows)
        print("csv: %s" % args.csv)


if __name__ == "__main__":
    main()
