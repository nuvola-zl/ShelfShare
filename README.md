# 📚 Shelf — 校园教材共享循环平台

> 基于微服务架构的校园教材捐赠、申领、借阅与归还一体化系统。
> 让闲置教材流动起来，降低学生购书成本，实现资源循环利用。

---

## 一、项目简介

**Shelf** 是一个面向高校学生的教材共享平台，核心解决以下痛点：

- **教材闲置浪费**：毕业生教材丢弃或低价出售，价值未充分释放
- **购书成本高**：新生每学期购买教材花费数百至上千元
- **信息不对称**：学生不知道哪些教材可以借、去哪里借

平台通过 **"捐赠 → 入库 → 按课程检索 → 申领借阅 → 到期归还"** 的闭环，让教材在校园内高效循环。

---

## 二、技术架构

### 2.1 整体架构图

```
┌─────────────────────────────────────────────────────────────┐
│                        客户端 (Web/App)                      │
└──────────────────────────┬──────────────────────────────────┘
                           │
┌──────────────────────────▼──────────────────────────────────┐
│              Gateway (shelf-gateway:8080)                   │
│  ├─ 统一鉴权 (Sa-Token)                                    │
│  ├─ 限流防护 (Sentinel)                                    │
│  ├─ 用户上下文透传 (X-User-Id / X-User-Role)               │
│  └─ 路由转发 (/api/auth→user, /api/borrow→borrow...)      │
└──────────────────────────┬──────────────────────────────────┘
                           │
        ┌──────────────────┼──────────────────┐
        │                  │                  │
┌───────▼──────┐  ┌────────▼────────┐  ┌───── ▼──────┐
│  shelf-user  │  │  shelf-donate   │  │ shelf-borrow│
│   (8101)     │  │    (8102)       │  │   (8103)    │
└──────────────┘  └─────────────────┘  └─────────────┘
        │                  │                  │
        │                  │                  │
        └──────────────────┼──────────────────┘
                           │
        ┌──────────────────┼──────────────────┐
        │                  │                  │
┌───────▼──────┐  ┌────────▼────────┐  ┌─────▼──────┐
│   MySQL      │  │     Redis       │  │  RabbitMQ   │
│  (业务数据)   │  │  (缓存/锁/排行)  │  │  (异步解耦)  │
└──────────────┘  └─────────────────┘  └─────────────┘
```

### 2.2 技术栈

| 层级 | 技术选型 |
|---|---|
| **网关层** | Spring Cloud Gateway + Sa-Token (Reactive) |
| **服务框架** | Spring Boot 3.x + Spring Cloud OpenFeign |
| **ORM** | MyBatis-Plus |
| **认证鉴权** | Sa-Token（Token 模式：UUID，有效期 24h） |
| **服务注册** | Nacos Discovery |
| **限流熔断** | Alibaba Sentinel |
| **消息队列** | RabbitMQ（手动 ACK + 死信队列） |
| **缓存** | Redis（库存计数、热门排行、分布式锁） |
| **分布式锁** | Redisson |
| **对象存储** | 阿里云 OSS |
| **数据库** | MySQL 8.0（InnoDB + utf8mb4） |
| **工具库** | Hutool、Lombok、Fastjson2 |

---

## 三、项目结构

```
shelf/
├── shelf-gateway/          # 网关层：统一入口、鉴权、路由、上下文透传
├── shelf-user/             # 用户中心：注册/登录、用户管理、借阅额度、幂等操作
├── shelf-donate/           # 捐赠中心：捐赠提交、异步入库、库存管理、课程目录
├── shelf-borrow/           # 借阅中心：申领、领取、归还、定时任务、死信处理
├── shelf-admin/            # 管理后台：数据看板、逾期/死信管理、库存校准、热门统计
├── shelf-common/           # 公共包：统一响应、错误码、异常处理、上下文、OSS
└── shelf-api/              # API 契约包：Feign 接口、DTO、FallbackFactory
```

---

## 四、核心业务流程

### 4.1 捐赠入库流程（异步解耦）

```
前端提交捐赠
    │
    ▼
保存 PENDING 记录 ──→ 发送 MQ (donate.inbound.queue)
    │                      │
    │                      ▼
    │              异步消费：生成实体书编码（分布式锁）
    │                      │
    │              ├─ 创建 book_instance（AVAILABLE）
    │              ├─ 创建/更新 book_sku（乐观锁）
    │              ├─ 回填 donate_record（ACCEPTED）
    │              └─ Redis 预热库存
    │
    ▼
返回"提交成功，等待审核入库"
```

### 4.2 申领流程（双路径架构）

```
用户提交申领
    │
    ▼
准入校验（冻结？上限5本？重复ISBN？）
    │
    ▼
判断是否为热门教材（Redis 是否存在 stock:{isbn}）
    │
    ├─ 是（热门）────────────────────────────┐
    │   同步占额度 → Redis 预扣库存           │
    │   → 写 Redis pending（TTL=1天）        │
    │   → 发 MQ（borrow.apply.queue）         │
    │   → 返回 PROCESSING                    │
    │                                         │
    │   MQ 消费：扣 DB 库存 → 生成借阅记录    │
    │   → 删 pending → 热门排行 +1           │
    │                                         │
    └─ 否（非热门）───────────────────────────┘
        同步扣 DB 库存（FIFO 分配实体书）
        → 同步占额度
        → 直接生成 borrow_record（PENDING_PICKUP）
        → 返回完整记录
```

### 4.3 归还流程

```
管理员扫码归还 / 用户自助归还
    │
    ▼
校验状态（BORROWED / OVERDUE）
    │
    ▼
调 donate 恢复 DB 库存（returnStock）
    │
    ▼
本地实体书改 AVAILABLE
    │
    ▼
Redis 库存回滚（如存在）
    │
    ▼
释放用户额度（decreaseBorrowCount）
    │
    ▼
更新 borrow_record → RETURNED
```

---

## 五、核心设计亮点

### 5.1 全链路幂等设计

| 场景 | 幂等机制 |
|---|---|
| **前端重复提交** | `request_id` + 数据库唯一索引（`uk_request_id`） |
| **MQ 消费重复** | 消费前检查记录状态，已处理则直接 ACK |
| **Feign 重试导致重复扣减** | `idempotent_record` 表（`uk_request_biz`） |
| **定时任务重复执行** | Redis 分布式锁（`setIfAbsent` + TTL） |

### 5.2 熔断降级与故障安全

- **Sentinel 熔断**：`borrow` 调用 `donate` 扣库存时，异常比例 ≥ 50% 自动熔断 30 秒，防止 donate 服务雪崩
- **Fail-Safe 降级**：`UserFeignApiFallbackFactory` 在 user 服务不可用时，返回 `frozen=true` + `currentBorrowCount=999`，宁可拒绝所有申领也不允许数据混乱

### 5.3 死信兜底机制

```
MQ 消费失败
    │
    ▼
basicNack(requeue=false) → 进入死信队列
    │
    ▼
死信消费者持久化到 dead_letter_record
    │
    ▼
管理员后台查看 → 标记解决 / 一键重试
```

- 死信重试：自动重新走"占额度 → 扣库存 → 分配实体书 → 生成记录"完整流程
- 补偿告警：`borrow:pending:*` 超过 2 小时未处理自动告警，提醒管理员关注

### 5.4 库存一致性保障

| 机制 | 说明 |
|---|---|
| **乐观锁** | `book_sku` 表 `version` 字段，更新时 `WHERE version = oldVersion` |
| **FIFO 分配** | `SELECT ... ORDER BY create_time ASC LIMIT 1 FOR UPDATE`，保证先捐先借 |
| **分布式锁** | Redisson 按月加锁生成实体书编码，保证唯一且重启不丢号 |
| **库存校准** | 管理员可手动校准：统计实际 AVAILABLE 实体书数 → 修正 SKU → 同步 Redis |
| **状态机校验** | 释放/归还前检查实体书状态，防止重复操作 |

### 5.5 热门教材双路径优化

| 维度 | 热门路径 | 非热门路径 |
|---|---|---|
| **触发条件** | Redis 存在 `stock:{isbn}` | Redis 无该 ISBN |
| **库存扣减** | Redis 预扣（O(1)） | DB 乐观锁扣减 |
| **响应方式** | 异步 MQ，返回 PROCESSING | 同步事务，返回完整记录 |
| **适用场景** | 高频申领，削峰填谷 | 低频申领，简单可靠 |

### 5.6 空间换时间：日聚合表

- **`hot_book_daily`**：每天只保留"每个 ISBN 当天的申领次数"
- 数据量：50 种/天 × 730 天 ≈ **3.6 万条**（MySQL 小表，毫秒级查询）
- 实时榜：Redis `ZSet` 聚合近 7 天数据
- 历史回溯：直接查预聚合表，避免扫描百万级 `borrow_record` 明细

### 5.7 统一错误码体系（A-BB-CCC）

```
A00000  成功
A00001  参数校验失败
A01001  用户名/学号已存在      (用户域 01)
A02003  库存不足              (库存域 02)
A03001  借阅数量已达上限       (借阅域 03)
B00001  系统内部错误
C06001  OSS 上传失败
```

---

## 六、数据库设计要点

### 6.1 核心表结构

| 表名 | 职责 | 关键设计 |
|---|---|---|
| `sys_user` | 用户基础信息 | 逻辑删除、学院-专业-年级联合索引 |
| `user_borrow_quota` | 借阅额度 | 以 `user_id` 为主键，1:1 关联用户 |
| `course_book` | 预置课程-教材目录 | 年级 → 专业 → 课程 → 教材 四级级联 |
| `book_sku` | ISBN 逻辑库存 | `uk_isbn`、乐观锁 `version`、版次字段 |
| `book_instance` | 实体书 | `uk_instance_code`、FIFO 索引、状态机 |
| `donate_record` | 捐赠记录 | `uk_request_id` 幂等、状态流转 |
| `borrow_record` | 借阅记录 | `uk_record_no` + `uk_request_id`、覆盖索引优化统计 |
| `dead_letter_record` | 死信记录 | `idx_type_status` 管理端筛选、JSON 上下文快照 |
| `idempotent_record` | 幂等操作日志 | `uk_request_biz` 防 Feign 重试重复扣减 |
| `hot_book_daily` | 日聚合统计 | 空间换时间，支持近7天实时榜 + 历史回溯 |

### 6.2 索引优化策略

- **覆盖索引**：`borrow_record` 的 `(create_time, isbn)` 索引，支持日期范围查询 + 分组统计不回表
- **定时任务专用索引**：`(status, pickup_deadline)` 超时释放扫描、`(status, due_date)` 逾期扫描
- **业务查询索引**：`(user_id, status)` 我的借阅、`(instance_id, status)` 归还时查记录

---

## 七、快速开始

### 7.1 环境依赖

- JDK 17+
- MySQL 8.0+
- Redis 6.0+
- RabbitMQ 3.10+
- Nacos 2.2+

### 7.2 数据库初始化

```bash
mysql -u root -p < init.sql
```

### 7.3 配置文件

各模块 `application.yml` 中需配置以下环境变量：

| 变量 | 说明 | 示例 |
|---|---|---|
| `DB_URL` | MySQL 连接地址 | `jdbc:mysql://localhost:3306/shelf` |
| `DB_USERNAME` | 数据库用户名 | `root` |
| `DB_PASSWORD` | 数据库密码 | `your_password` |
| `REDIS_HOST` | Redis 地址 | `localhost` |
| `NACOS_ADDR` | Nacos 地址 | `localhost:8848` |
| `RABBIT_HOST` | RabbitMQ 地址 | `localhost` |
| `RABBIT_USER` | RabbitMQ 用户名 | `shareshelf` |
| `RABBIT_PASSWORD` | RabbitMQ 密码 | `your_password` |
| `OSS_ENDPOINT` | 阿里云 OSS 端点 | `oss-cn-hangzhou.aliyuncs.com` |
| `OSS_ACCESS_KEY_ID` | OSS AccessKey | `your_key` |
| `OSS_ACCESS_KEY_SECRET` | OSS Secret | `your_secret` |
| `OSS_BUCKET_NAME` | OSS Bucket | `shelf-images` |

### 7.4 启动顺序

```bash
# 1. 基础设施
nacos-server
redis-server
rabbitmq-server

# 2. 网关
java -jar shelf-gateway/target/shelf-gateway.jar

# 3. 业务服务（无严格顺序，建议按依赖关系）
java -jar shelf-user/target/shelf-user.jar      # 8101
java -jar shelf-donate/target/shelf-donate.jar  # 8102
java -jar shelf-borrow/target/shelf-borrow.jar  # 8103
java -jar shelf-admin/target/shelf-admin.jar    # 8104
```

---

## 八、模块职责速查

| 模块 | 核心职责 | 对外暴露 |
|---|---|---|
| **gateway** | 统一入口、Sa-Token 鉴权、Sentinel 限流、用户上下文透传 | `8080` |
| **user** | 注册/登录、用户资料、借阅额度（增/减/逾期）、冻结/解冻 | `8101` |
| **donate** | 捐赠提交、异步入库、库存扣减/释放/归还、课程目录、图片上传 | `8102` |
| **borrow** | 申领（双路径）、领取确认、归还、超时释放/逾期扫描/到期提醒 | `8103` |
| **admin** | 数据看板、逾期/死信管理、用户管控、库存校准、扫码领还、热门统计 | `8104` |
| **common** | 统一响应、错误码、全局异常、用户上下文、OSS 模板、MQ 配置 | 被依赖 |
| **api** | Feign 接口定义、DTO、FallbackFactory | 被依赖 |

---

## 九、待办与演进方向

- [ ] 前端 Web 端实现（Vue3 / React）
- [ ] 微信小程序端（扫码领还、消息提醒）
- [ ] 引入 Seata 分布式事务，替代当前补偿式事务
- [ ] 热门教材自动预热策略（基于近7天排行自动加载到 Redis）
- [ ] 引入 Elasticsearch 实现教材全文检索
- [ ] 捐赠审核流程优化（AI 图像识别自动验书）

---

## 十、性能压测

使用 JMeter 5.6.3 对核心热点功能「热门教材申领」（Redis 预扣库存 + MQ 异步削峰双路径）进行了压测，前后两轮。**目录导航见 [压力测试/README.md](压力测试/README.md)**，修复前后数字对比见 [压测报告-竞态修复后对比.md](压力测试/压测报告-竞态修复后对比.md)，首轮详情见 [压测报告-申领接口.md](压力测试/压测报告-申领接口.md)。

**测试模型**：500 线程阶梯加压（10→50→100→500，Ramp-up 300s），持续 15 分钟

| 指标 | 搜索接口（基线） | 申领接口（热门路径） |
|---|---|---|
| 总请求 | 48.5 万 / 3 分钟 | **194.8 万 / 15 分钟** |
| 吞吐量 | 2693 QPS | ~2164 QPS（含限流快速拒绝） |
| 平均响应 | 17 ms | 192 ms |
| 错误率 | 0.00% | 2.18%（全部为预期业务拒绝） |
| APDEX | 1.000 | 0.974 |

**压测验证结论**：

- ✅ Sentinel 限流精准生效（QPS=50 拐点），洪峰被快速拒绝，服务无雪崩
- ✅ Redis 预扣 + 乐观锁下**零超卖**，Redis 与 MySQL 库存完全一致
- ✅ RabbitMQ 全程零积压，消费速率与生产速率持平（削峰填谷）
- ✅ 500 用户额度全部正确打满（人均 5 本），quota 与实际记录零不一致
- 🐛 压测发现 1 例同秒并发幂等竞态（0.08%）→ **已修复并复测归零**：加生成列 + 唯一索引 `uk_active_user_isbn` + 消费端 `DuplicateKeyException` 兜底，复测 440.3 万请求下同类重复 **0 组**（详见 [修复闭环](压力测试/幂等竞态修复闭环.md)）

**修复后复测（2026-12-01）**：440.3 万请求 / 15 分钟，吞吐 4892 QPS、平均 85ms、P99 155ms、错误率 0.97%；零超卖、零新增死信、竞态归零。数字较首轮更好主要因环境更干净，**非修复本身带来的性能提升**（修复仅加一索引 + 一次异常捕获）。

![压测总览](压力测试/images/02-dashboard.png)
*申领接口压测总览：APDEX 0.974，194.8 万请求，失败均为业务拒绝*

![吞吐量曲线](压力测试/images/02-Throughput.png)
*阶梯加压吞吐曲线：爬坡期冲高至 3400 QPS，500 并发稳定期 ~2100 QPS*

![响应时间曲线](压力测试/images/02-OverTime.png)
*响应时间随并发爬升变化：500 并发稳定期平均 ~235ms，无雪崩式恶化*

---

## 十一、单元测试

核心业务逻辑已补单元测试，纯 Mockito 实现，**不依赖 MySQL / Redis / RabbitMQ / Nacos**，可离线直接跑：

| 测试类 | 覆盖内容 | 用例数 |
|---|---|---|
| `shelf-borrow/.../BorrowServiceImplTest` | 登录校验、分布式锁、requestId 幂等、冻结/额度/重复 ISBN 拦截、热门 Redis 预扣 + MQ、非热门同步扣库、库存/额度补偿回滚、领取与归还状态机、业务异常错误码保留 | 15 |
| `shelf-borrow/.../BorrowApplyConsumerTest` | MQ 正常落库、requestId 幂等、**唯一索引兜底并发重复申领**、落库异常的死信补偿 | 4 |
| `shelf-donate/.../DonateStockServiceImplTest` | 乐观锁扣减、FIFO 实体书分配、库存不足/版本冲突、释放与归还幂等 | 10 |

共 **29 个用例**，全部通过（0 失败 / 0 错误）。

运行方式：

```bash
mvn -pl shelf-borrow,shelf-donate -am test \
  -Dtest=BorrowServiceImplTest,DonateStockServiceImplTest,BorrowApplyConsumerTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

> 说明：`-Dsurefire.failIfNoSpecifiedTests=false` 是为了让被 `-am` 带出来的公共模块（本身没有这两个测试类）不报错。
> 已修复：非热门路径 catch 现在保留业务异常的原始错误码（如额度满 `A03001`），只有未知异常才包装成 `B00001`。

### 集成测试（SpringBootTest）

另有 3 个重量级集成测试，会启动完整 Spring 容器，**依赖真实环境**（本地 MySQL `shelf` + 虚拟机 Redis/RabbitMQ/Nacos）：

| 测试类 | 覆盖 | 依赖 |
|---|---|---|
| `shelf-borrow/.../SentinelFlowLimitTest` | 借阅记录接口限流 | MySQL + Redis(Sa-Token 会话) |
| `shelf-borrow/.../DonateCircuitBreakerTest` | 捐赠接口熔断降级 | MySQL |
| `shelf-user/.../LoginFlowLimitTest` | 登录接口限流 | MySQL |

**必须带 `local` profile 运行**（否则用 `application.yaml` 里的占位密码 `your_password`，会报 `Access denied for user 'root'@'localhost'`）：

```bash
mvn -pl shelf-borrow,shelf-user -am test \
  -Dtest=DonateCircuitBreakerTest,SentinelFlowLimitTest,LoginFlowLimitTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dspring.profiles.active=local
```

`application-local.yaml` 里配的是本机 MySQL(`root/123456`) 与虚拟机 `192.168.153.129` 上的中间件；运行环境不同就改这个文件，或用 `-DDB_PASSWORD=xxx -DREDIS_HOST=xxx` 等环境变量覆盖。3 个用例已全部通过。

---

## License

MIT License

> 本项目为校园开源项目，欢迎 Fork 和 PR。
