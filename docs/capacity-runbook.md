# 双机容量压测运行手册（技术版）

> 第一次操作请看逐步版：**`docs/capacity-steps.md`**（含双击脚本、防火墙、排查表）。本文是原理与判读说明。

**目的**：拿到一条**可信的服务端容量曲线**，并区分瓶颈到底在**发压端、网络还是服务端**。
单机压测给不出这个结论，因为 10 并发就触及压测机自身上限（3 ms RTT → 理论上限约 3300 req/s）。

**前提**：两台机器在同一局域网；第一台跑服务，第二台只做发压端。

---

## 准备

### 第一台（服务端，A）

```bash
cd <仓库>
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --build

# 起一个专门被压的实例，端口对局域网开放（仅压测期间）
docker run -d --name smartlink-cap --network <compose网络> -p 18083:8080 \
  -e SPRING_PROFILES_ACTIVE=docker \
  -e APP_RATELIMIT_REDIRECT_CAPACITY=100000000 \
  <镜像名>

# 造一个热短码，并确认它在 24 小时窗口内
bash scripts/seed.sh
```

记录第一台的局域网地址（Windows：`ipconfig` 看 WLAN 的 IPv4；本机当前是 `10.17.152.23`）。

### 第二台（发压端，B）

只需要两样东西：

- **JDK 21**
- 两个文件：`benchmarks/LoadRunner.java`、`scripts/bench-remote.sh`

不需要装依赖、不需要构建、不需要 Maven。

---

## 执行

### B 端：发压

```bash
bash bench-remote.sh 10.17.152.23 <短码> 20 50 100 200
```

脚本会依次产出：

| 阶段 | 作用 | 产出 |
| --- | --- | --- |
| 1. 发压端硬件 | 记录这台机器的配置 | `client-environment.txt` |
| 2. 网络 RTT | 10 次 ping | 终端输出 |
| 3. **发压端上限** | 打 `/actuator/health`（几乎零开销） | `generator-ceiling.jtl` |
| 4. 容量曲线 | 逐档打跳转路径 | `hot-warm-remote-{20,50,100,200}t.jtl` |

第 3 步是关键：如果它打不满，说明**瓶颈在发压端**，第 4 步的曲线就不能当服务端容量看。

### A 端：同时采集服务端

```bash
bash scripts/capacity-server-collector.sh 240
```

产出 `server-environment.txt`、`docker-stats.txt`、`prometheus-snapshots.txt`（含缓存命中、数据库查询次数、事件生产消费计数）。

### 收尾

```bash
docker rm -f smartlink-cap      # 立刻关掉对局域网开放的实例
```

把 B 端的 `bench-remote-*` 目录和 A 端的采集目录一起归档到 `benchmarks/remote/`。

---

## 判读方式

| 观察 | 结论 |
| --- | --- |
| 发压端上限 < 跳转路径吞吐 | 瓶颈在**发压端**，容量数字不可用；换更快的发压机或加进程 |
| 发压端上限 ≫ 跳转路径吞吐，但 RTT 随并发线性上升 | 瓶颈在**服务端**，吞吐曲线就是容量曲线 |
| RTT 在低并发就很高（>5 ms） | 瓶颈在**网络**，先看交换机/无线网/防火墙 |
| 吞吐持平而 `db_lookups` 继续上涨 | 服务端在**反复回源**，是缓存或布隆的问题，不是容量问题 |
| `docker stats` 里 app 的 CPU 打满 | 服务端 CPU 饱和（通常是序列化或 TLS） |

报告时必须写清楚：机器配置、发压端上限、网络 RTT、采样时长、每档的完成请求数/QPS/P50/P95/P99/错误率，
以及服务端同时段采集到的容器 CPU 与数据库查询次数。**不要把单机或共享 runner 上的数字写成系统容量。**

---

## 已知限制

- JMeter 二进制在本机不可达，实际工具是 `benchmarks/LoadRunner.java`（`.jtl` 列头与 JMeter CSV 一致，可导入 JMeter 出报告）。
- 纯 Python 版 `benchmarks/loadgen.py` 不适合这个用途：实测 20 线程 1,487 req/s，100 线程掉到 511 req/s（GIL 限制）。
- 局域网是无线时，RTT 抖动会影响 P95/P99 的解读，报告里要说明。
