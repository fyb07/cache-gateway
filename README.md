# cache-gateway

知识库读服务的三级缓存网关：L1 本地（Caffeine）→ L2 Redis → DB，带失效广播、并发回源合并、降级与故障注入。

> 一句话版（简历用）：**为读多写少的知识库读服务设计 L1 Caffeine + L2 Redis 三级缓存，在 MySQL 后端上把 QPS 从 45,774 提升到 70,945（+55%），P95 降低 34%，DB 回源减少 99.8%；并用故障注入量化了跨实例失效延迟 0.83ms 与 Redis 全挂时的降级无 5xx。**

> 仓库地址：https://github.com/fyb07/cache-gateway

---

## 1. 它解决什么问题

真实场景：一人公司的知识库，5000+ 条目，读请求占 95% 以上，热点集中在最近编辑的几十条。

单靠 Redis 有三个绕不过去的问题：

| 问题 | 现象 | 本项目怎么做 |
|---|---|---|
| 每次读都要一次网络往返 | P99 被 Redis RT 锁死（同机房 0.3–1ms，跨可用区更高） | 加 L1 本地缓存，把绝大多数读压到进程内 |
| 多实例的 L1 互相不可见 | A 实例改了数据，B 实例还返回旧值 | Redis Pub/Sub 广播失效，把窗口压到一次往返 |
| 缓存击穿 / 穿透 | 热点 key 过期瞬间，几十个请求同时回源 | 并发回源合并（single-flight）+ 空值缓存 |

## 2. 架构

```
        ┌─────────────┐
 client │  GET /api   │
        └──────┬──────┘
               ▼
      ┌──────────────────┐   hit   ┌──────────────┐
      │  L1 Caffeine     │────────▶│  返回        │
      │  TTL 10s / 20k   │         └──────────────┘
      └────────┬─────────┘
               │ miss
               ▼
      ┌──────────────────┐   hit   ┌──────────────┐
      │  L2 Redis        │────────▶│ 回填 L1 → 返回│
      │  TTL 300s        │         └──────────────┘
      └────────┬─────────┘
               │ miss
               ▼
      ┌──────────────────┐
      │ single-flight    │  同 key 只放行 1 个线程
      └────────┬─────────┘
               ▼
      ┌──────────────────┐
      │  DB (H2/MySQL)   │──▶ 回填 L2 + L1
      └──────────────────┘

 写路径： update DB → delete L2 → publish 失效 → 各实例 evict L1
```

## 3. 四个设计决策与代价

| 决策 | 为什么 | 代价（面试要主动说） |
|---|---|---|
| 先更库，后删缓存 | 反过来「先删缓存再更库」，并发读会把旧值回填进缓存，脏数据留到 TTL 到期 | 删除失败时仍会脏，靠 TTL 兜底 |
| 删缓存，不更新缓存 | 更新缓存在并发写下会互相覆盖；写多读少时纯浪费 | 下一次读必然回源一次 |
| L1 TTL 10s ≪ L2 TTL 300s | 广播可能丢（Pub/Sub 至多一次），TTL 是最后一道兜底 | 最坏情况下有 10s 的陈旧读 |
| single-flight 带 200ms 超时 | 无限等待会让一个慢查询拖死整批请求 | 超时后仍会有少量并发回源 |

## 4. 指标（MySQL 8.4，400 VU，纯读，可写简历）

| 指标 | 无缓存 | L1+L2 | 变化 |
|---|---|---|---|
| QPS | 45,774 | 70,945 | **+55.0%** |
| 平均延迟 | 4.64ms | 3.39ms | **−27.0%** |
| P50 | 3.81ms | 2.81ms | −26.2% |
| P95 | 11.97ms | 7.88ms | **−34.2%** |
| DB 回源 | 3,204,259 次 | 5,000 次 | **−99.84%** |
| L1 命中率 | — | 99.3% | — |
| 错误率 | 0.00% | 0.00% | — |

前提：Hikari 连接池压到 **16**。生产里 DB 连接永远稀缺，缓存的价值就是把这 16 个连接的压力卸掉；池子开到 200 时 DB 永不排队，测不出收益。

**对照实验（重要）**：同一套代码跑 H2 内存库时，QPS 只从 70,274 涨到 72,408（+3%），因为内存库压不垮。换成 MySQL 后同样改动带来 +55%。**结论：缓存的价值取决于后端有多慢，先确认瓶颈再优化。** 两组数据都在 `docs/实验记录.md`。

注意事项：70,945 QPS 已顶到压测机自身 CPU（k6 与被测服务同机），真实上限更高；L2 命中率仅 0.6%，因为 5000 条全被 L1 装下了。

测量方式：k6 400 VU / 70s；`/admin/stats` 跑前跑后差值 ÷ 时长。

## 5. 五个必做实验（这是差异化，不是加分项）

| 编号 | 实验 | 怎么做 | 要拿到的结论 |
|---|---|---|---|
| E1 | baseline | 关掉 L1/L2，纯 DB 压测 | QPS 上限、P99，作为分母 |
| E2 | 逐级加缓存 | 先只开 L2，再开 L1 | 每一级各贡献多少，命中率曲线 |
| E3 | 缓存击穿 | 压测中调 `POST /admin/cache/clear`（同时清 L1+L2），脚本 `loadtest/e3_breakdown.py` | 已测：flush 后 DB 峰值 433.9（开 single-flight）vs 597.2（关），只差 1.38 倍——因为本机 DB 太快，击穿窗口 1ms 内就被填满 |
| E4 | Redis 整体挂掉 | `POST /admin/l2/switch?down=true` | 是否降级成功（无 5xx）、P99 涨多少 |
| E5 | 失效传播延迟 | 起 8090/8091 双实例，脚本 `loadtest/e5_consistency.py` | **已测**：有广播 0.83ms（服务端），关闭广播退化到 10,007ms |

E5 的做法：起两个实例（8081/8082），脚本循环 `PUT 8081` → 立刻 `GET 8082` → 比对 `updatedAt`，跑 1000 次统计窗口分布。

## 6. 怎么跑

前置：JDK 17+、Maven、Redis（6379）、MySQL 8（3307，库 `kb`，账号 `kb` / `kb123456`）。

> 本机 8080 被 `ApplicationWebServer.exe` 占用，默认端口 **8090**（见 `application.yml`）。

启动 MySQL（本机独立实例，不装服务）：

```bash
"C:/Program Files/MySQL/MySQL Server 8.4/bin/mysqld.exe" \
  --basedir="C:/Program Files/MySQL/MySQL Server 8.4" \
  --datadir="C:/Users/Lenovo/.workbuddy/data/mysql" \
  --port=3307 --console --skip-mysqlx
```

建库（首次）：

```sql
create database kb default charset utf8mb4;
create user 'kb'@'%' identified by 'kb123456';
grant all on kb.* to 'kb'@'%';
```

启动服务（**必须带 mysql profile**，否则跑的是 H2，压测数字无效）：

```bash
mvn -DskipTests package
java -jar target/cache-gateway-1.0.0.jar --spring.profiles.active=mysql
```

第二个实例（做 E5 用）：

```bash
java -jar target/cache-gateway-1.0.0.jar --spring.profiles.active=mysql --server.port=8091
```

E5 对照组（模拟广播丢失，窗口应退化为 L1 TTL 10s）：

```bash
java -jar target/cache-gateway-1.0.0.jar --spring.profiles.active=mysql --server.port=8091 --cache.broadcast.enabled=false
python loadtest/e5_consistency.py http://localhost:8090 http://localhost:8091 300 3
```

冒烟：

```bash
curl localhost:8090/api/articles/1
curl -X PUT localhost:8090/api/articles/1 -H "Content-Type: application/json" -d "{\"title\":\"改过的标题\",\"content\":\"新内容\"}"
curl localhost:8090/admin/stats
```

压测（需装 k6：`winget install k6`）：

```bash
k6 run loadtest/read.js
```

## 7. 已知边界（面试问「到多少会崩」时的答案）

- L1 是堆内缓存，20k 条 × 平均 2KB ≈ 40MB，实例多了要按内存反推 `maximumSize`，不能拍脑袋。
- 广播走单 channel，实例数超过 50 时扇出成本明显，应改成按 key 分片的 channel 或换 Redis Streams。
- 空值缓存 TTL 60s 意味着「新建数据后 60s 内查不到」，对写后立读场景要用写穿透改写。
- 没有做缓存预热，冷启动后第一波请求会全部回源，需要预热脚本或启动时批量加载热点。
- H2 的 DB 耗时不可信，压测数字要换 MySQL 重测才有说服力。

## 8. 后续可做（只在有时间时做，不要提前做）

1. 缓存预热：启动时加载 top-N 热点。
2. 热点探测：滑动窗口统计，自动提升到 L1 且不随 TTL 过期。
3. 一致性兜底：订阅 binlog 而不是靠应用层广播。
4. 灰度：按 key 哈希分桶，先对小流量开启新缓存策略。

## 9. 目录

```
src/main/java/com/musk/cache/
├── cache/
│   ├── ArticleCacheService.java   三级读路径 + 写路径 + 指标
│   ├── SingleFlight.java          并发回源合并
│   ├── InvalidationBus.java       Pub/Sub 失效广播
│   └── RedisGate.java             故障注入开关
├── repo/ArticleRepository.java    JDBC 访问
├── web/                           读接口 + 运维接口
├── config/RedisConfig.java        订阅容器
└── bootstrap/DataSeeder.java      造 5000 条数据
docs/面试追问清单.md                12 个必被问到的问题
loadtest/read.js                   k6 压测脚本
```

## 10. 简历怎么写（数字已实测，可直接用）

> **知识库读服务缓存网关**（个人项目，Java 17 / Spring Boot / Caffeine / Redis / MySQL）
> - 针对读多写少场景设计 L1 本地 + L2 Redis 三级缓存，压测 QPS 从 45,774 提升到 70,945（+55%），P95 从 11.97ms 降到 7.88ms（−34%），DB 回源下降 99.8%。
> - 用 Redis Pub/Sub 广播失效解决多实例本地缓存不一致：实测传播延迟 0.83ms，关闭广播后不一致窗口精确退化为 L1 TTL 的 10,007ms，以大 TTL 差作为广播丢失的兜底。
> - 实现 single-flight 合并并发回源，并做故障注入验证：Redis 整体不可用时自动降级直连 DB，400 并发压测无 5xx。

三行足够。**不要写技术栈清单，不要写"熟悉"，写你测出来的数字。**

补充弹药（被追问时用）：
- 同一套代码在 H2 内存库上只提升 3%，换 MySQL 后提升 55% —— 先定位瓶颈再优化，比优化手法本身更值钱。
- 连接池故意压到 16，因为真实环境里 DB 连接是稀缺资源，缓存的价值是把连接压力卸掉。
- 一致性窗口的两个口径要分清：服务端埋点 0.83ms，脚本端到端 31ms（客户端每次重建连接的开销）。
