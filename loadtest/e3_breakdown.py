"""E3 缓存击穿：flush 瞬间 DB 回源尖峰的量化。

做法：
1. 预热热点 key 的本地缓存
2. 启动 k6（400 VU 持续读）
3. 每 50ms 采样一次 /admin/stats 的 dbLoad，同时在指定时刻 flush L1
4. 用相邻采样的 dbLoad 差值 ÷ 时间差，还原 DB QPS 时间序列，取峰值

用法：
  python loadtest/e3_breakdown.py <base> <flush_at_sec> <duration_sec>
  python loadtest/e3_breakdown.py http://localhost:8090 12 24
"""

import json
import os
import subprocess
import sys
import time
import urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8090"
FLUSH_AT = float(sys.argv[2]) if len(sys.argv) > 2 else 12.0
DURATION = float(sys.argv[3]) if len(sys.argv) > 3 else 24.0
K6 = r"C:\Program Files\k6\k6.exe"
HERE = os.path.dirname(os.path.abspath(__file__))


def call(url, method="GET"):
    req = urllib.request.Request(url, method=method)
    with urllib.request.urlopen(req, timeout=5) as resp:
        return resp.read()


def db_load():
    return json.loads(call(BASE + "/admin/stats"))["dbLoad"]


# 预热：让热点 key 全部进 L1
for i in range(1, 51):
    call(f"{BASE}/api/articles/{i}")
time.sleep(0.5)
print("预热完成，起始 dbLoad =", db_load())

env = dict(os.environ, WRITE_PCT="0", HOT_ONLY="1")
k6 = subprocess.Popen([K6, "run", "--quiet", os.path.join(HERE, "read.js")],
                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)

samples = []
t_start = time.perf_counter()
flushed = False
try:
    while time.perf_counter() - t_start < DURATION:
        t = time.perf_counter() - t_start
        samples.append((t, db_load()))
        if not flushed and t >= FLUSH_AT:
            call(BASE + "/admin/cache/clear", "POST")
            flushed = True
            print(f"t={t:.2f}s 已 flush L1")
        time.sleep(0.05)
finally:
    k6.terminate()

# 还原 DB QPS 时间序列
rates = []
for i in range(1, len(samples)):
    dt = samples[i][0] - samples[i - 1][0]
    dd = samples[i][1] - samples[i - 1][1]
    if dt > 0:
        rates.append((samples[i][0], dd / dt))

near = [r for r in rates if FLUSH_AT - 0.5 <= r[0] <= FLUSH_AT + 3]
peak = max(near, key=lambda x: x[1]) if near else max(rates, key=lambda x: x[1])
before = [r for r in rates if FLUSH_AT - 4 <= r[0] < FLUSH_AT - 0.3]
after = [r for r in rates if FLUSH_AT + 0.3 <= r[0] < FLUSH_AT + 3]
avg = lambda xs: round(sum(v for _, v in xs) / len(xs), 1) if xs else 0.0

print(json.dumps({
    "flush_at_s": FLUSH_AT,
    "db_qps_before_avg": avg(before),
    "db_qps_peak": round(peak[1], 1),
    "peak_at_s": round(peak[0], 2),
    "db_qps_after_avg": avg(after),
    "amplification": round(peak[1] / avg(before), 1) if avg(before) else None,
}, ensure_ascii=False, indent=2))
