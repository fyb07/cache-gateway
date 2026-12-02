import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate } from 'k6/metrics';

// 80% 流量打在前 50 条（模拟热点），20% 均匀撒在 5000 条上
const BASE = __ENV.BASE || 'http://localhost:8090';
const HOT = 50;
const TOTAL = 5000;
// 写比例可调：0 = 纯读，0.01 = 1%。衡量缓存收益要用纯读，衡量失效成本要用 1%。
const WRITE_PCT = Number(__ENV.WRITE_PCT || '0.01');
// E3 用：只打热点 key，让 400 VU 全部撞在同一批 key 上
const HOT_ONLY = __ENV.HOT_ONLY === '1';

// 自己算失败率，不依赖 http_req_failed 的版本语义
const appFailed = new Rate('app_failed');

export const options = {
  stages: [
    { duration: '15s', target: 400 },
    { duration: '45s', target: 400 },
    { duration: '10s', target: 0 },
  ],
  thresholds: {
    app_failed: ['rate<0.001'],
    http_req_duration: ['p(99)<500'],
  },
};

export default function () {
  const roll = Math.random();

  if (roll >= WRITE_PCT) {
    const id = (HOT_ONLY || Math.random() < 0.8)
      ? 1 + Math.floor(Math.random() * HOT)
      : 1 + Math.floor(Math.random() * TOTAL);
    const res = http.get(`${BASE}/api/articles/${id}`);
    const ok = res.status === 200 || res.status === 404;
    appFailed.add(!ok);
    check(res, { 'read ok': () => ok });
  } else {
    const id = 1 + Math.floor(Math.random() * HOT);
    const body = JSON.stringify({
      title: `压测标题-${Date.now()}`,
      content: `压测内容-${__VU}-${__ITER}`,
    });
    const res = http.put(`${BASE}/api/articles/${id}`, body, {
      headers: { 'Content-Type': 'application/json' },
    });
    const ok = res.status === 204;
    appFailed.add(!ok);
    check(res, { 'write ok': () => ok });
  }

  // 不加 sleep：200 VU 时请求被 sleep 限流，测不出服务端瓶颈
}
