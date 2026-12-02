"""E5 一致性窗口测量。

做法：向实例 A 写入，立刻轮询实例 B，记录「B 读到新值」的耗时。
- 正常模式：B 订阅失效广播，窗口应接近 0（小于一次 HTTP 往返）
- 对照模式：B 关闭订阅（--cache.broadcast.enabled=false），窗口退化为 L1 的 TTL

用法：
  python loadtest/e5_consistency.py <A> <B> <样本数> <最长等待秒>
  python loadtest/e5_consistency.py http://localhost:8090 http://localhost:8091 300 3
"""

import json
import sys
import time
import urllib.request

A = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8090"
B = sys.argv[2] if len(sys.argv) > 2 else "http://localhost:8091"
N = int(sys.argv[3]) if len(sys.argv) > 3 else 300
MAX_WAIT = float(sys.argv[4]) if len(sys.argv) > 4 else 3.0
ID = 1


def call(url, method="GET", body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=10) as resp:
        return resp.status, resp.read()


def stats(base):
    _, body = call(base + "/admin/stats")
    return json.loads(body)


call(f"{B}/api/articles/{ID}")  # 预热 B 的本地缓存

windows = []
misses = 0
first_hit = 0

for i in range(N):
    title = f"e5-{int(time.time() * 1000)}-{i}"
    t0 = time.perf_counter()
    call(f"{A}/api/articles/{ID}", "PUT", {"title": title, "content": "e5"})

    win = None
    tries = 0
    deadline = t0 + MAX_WAIT
    while time.perf_counter() < deadline:
        _, body = call(f"{B}/api/articles/{ID}")
        tries += 1
        if json.loads(body)["title"] == title:
            win = (time.perf_counter() - t0) * 1000
            break

    if win is None:
        misses += 1
    else:
        windows.append(win)
        if tries == 1:
            first_hit += 1


def pct(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    i = min(len(s) - 1, int(len(s) * p))
    return round(s[i], 2)


out = {
    "samples": N,
    "read_fresh": len(windows),
    "timeout": misses,
    "first_poll_hit_ratio": round(first_hit / N, 4),
    "window_ms": {
        "p50": pct(windows, 0.5),
        "p95": pct(windows, 0.95),
        "p99": pct(windows, 0.99),
        "max": round(max(windows), 2) if windows else 0.0,
    },
    "server_side_propagation": {
        "samples": stats(B).get("invalidationSamples"),
        "mean_ms": stats(B).get("invalidationLatencyMs"),
        "max_ms": stats(B).get("invalidationLatencyMaxMs"),
    },
}
print(json.dumps(out, ensure_ascii=False, indent=2))
