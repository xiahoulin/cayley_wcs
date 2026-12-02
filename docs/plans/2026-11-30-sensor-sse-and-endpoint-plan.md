# 传感器链路改造：SSE 推送 + 现场档案 + 端点维护

- 日期：2026-11-30
- 范围：`cayley_project/cayley_wcs`（主）+ `cayley_project/cayley_wms`（订阅端）
- 依据：四张现场截图（WMS 新增 WCS 服务器 / WCS 共享网关应用 / DR164 对接参数 / 寄存器表）+ 2026-11-30 真实设备实测
- 状态：P1–P4 已实施并验证（2026-11-30），P5 真机验证已做，P6（WMS 订阅）与前端表单待做

> 实施记录（2026-11-30）
> - 迁移编号由 V36 改为 **V37**：同期另一处改动已占用 `V36__h5u_stacker_simulator_contract`。
> - 已落地：撤销拉取接口；SSE `POST /open/sensor/stream`；现场档案 Unit 1/2/3 三块；单块失败继续、同轮 2 次失败才中止；`wcs_device_endpoint` + `/endpoint/*`；`DeviceEndpoints` 端点表优先、配置兜底；红外下限放宽到 -50 ℃。
> - 已补：采集档案页新增网关地址/端口/超时与「测试连通」，保存时先写端点再写网关；WMS 侧新增 `CayleyWcsSensorStream` 订阅（解析单测 `CayleyWcsSensorStreamTest` 通过）。
> - 未做/顺延：传感器协议点位快照重发布（运行时按 `SensorProfile` 读，地址只影响协议详情展示）；WMS 侧落库/查询接口/页面；Docker 重建部署。
> - 验证：`SensorProfileTest`/`SensorProfileFieldMapTest`/`SharedGatewayPointsTest`/`SensorBusIntegrationTest`/`SensorStreamIntegrationTest`/`DeviceEndpointsTest`/`ArchitectureConventionsTest`/`ReconcileAuthTest`/`ApplicationTokenIntegrationTest` 全绿；真机 192.168.1.86 读到 12 项（噪声 61.70 dB、红外 14.00/14.00 ℃、芯片温度 8.00 ℃、振动静止为 0）。

## 0. 一句话方案

WCS 继续独占 DR164 的 TCP 连接，按现场表 3 个读块采数；传感器结果不再提供拉取接口，改为 WCS 每 2 秒通过 `/open/sensor/stream`（SSE）推给已授权的应用；端点的 IP/端口从"部署配置"改为"应用界面维护 + 数据库存储"，租户跟着应用走不单独维护；WMS 的 `cayley` 适配器订阅该流并落库展示。

## 1. 已实测的事实（方案前提）

| 项 | 结论 | 证据 |
|---|---|---|
| DR164 网络 | `192.168.1.86:8899` 可达，ping 3 ms | TcpClient + Test-Connection |
| 协议 | 标准 Modbus TCP（MBAP）FC03；RTU-over-TCP 无响应 | `tmp/dr164_probe.py` |
| Unit 2 噪声 | `0x0263` → 61.1 dB(A)，响应 53–57 ms，稳定 | 单会话实测 |
| Unit 3 红外 | `0x008A/0x008A` → 13.8 ℃ / 13.8 ℃，响应 53 ms | 单会话实测 |
| Unit 1 振动 | 4/5 次 8–12 s 超时，成功一次 `0x003A×13` 返回 r6=`0x0768` → 18.96 ℃，其余为 0 | 多次重试实测 |
| 连接行为 | 每次新建连接会出现"上一请求被丢"的假死；静默 30 s 后单连接连续三板正常 | `tmp/dr164_session.py` |
| 现有代码 Unit | 振动 80、噪声 1、红外 2，与现场 1/2/3 不符 | `SensorProfile.plan()` |
| 现有代码读块 | 4 块（0x3A×3、0x40×7、噪声、红外×1），与现场 1 块 13 寄存器不符 | 同上 |
| 端点配置 | 只在 `cayleywcs.endpoints.<ref>.*` 配置文件/环境变量，运行容器一条都没有 | `DeviceEndpoints.java:7`、容器 env |

**结论：接不上真机有两个独立原因——档案参数错、端点地址没配。两者都要改。**

## 2. 目标架构

```
传感器 ──RS485──► DR164(192.168.1.86:8899) ◄──Modbus TCP 独占── WCS SensorPollingService
                                                                  │ 每轮(≈2s) 3 个读块
                                                                  ├─ 内存轮视图
                                                                  ├─ wcs_telemetry_latest / _cycle
                                                                  └─ SensorStreamBroadcaster
                                                                          │ SSE /open/sensor/stream
                                                                          ▼
                                                          WMS CayleyWcsSensorStream
                                                            ├─ wcs_sensor_latest（WMS 库）
                                                            ├─ wcs_sensor_reading（WMS 库）
                                                            └─ WCS 服务器页「传感器」弹框
```

管理端 `/telemetry/**` 保持现状（JWT）。

## 3. 变更总览

| 批次 | 仓库 | 内容 | 可独立验收 |
|---|---|---|---|
| P1 | WCS | 撤销 `/open/sensor/latest`、`/open/sensor/history` | ✔ 接口 404、原有测试不回归 |
| P2 | WCS | 传感器档案改现场参数（Unit 1/2/3、3 读块、图 3 换算） | ✔ 单测样例 + 真机一轮 |
| P3 | WCS | 端点维护（表 + 应用表单 + DB 优先） | ✔ 页面改 IP 立即生效 |
| P4 | WCS | SSE 推送 | ✔ 客户端 2 s 收到一轮 |
| P5 | WCS | 真机联调、13 项转换值展示、文档/README | ✔ 现场截图 |
| P6 | WMS | `cayley` 适配器订阅 SSE + 落库 + 页面 | ✔ 页面看到 12 项 |

依赖：P2/P3 先于 P4（流里要带新指标和新端点），P4 先于 P6。

---

## 4. P1 — 撤销拉取接口

| 步骤 | 文件 | 动作 |
|---|---|---|
| 1.1 | `backend/.../openapi/OpenSensorController.java` | 删除 |
| 1.2 | `backend/.../telemetry/OpenSensorService.java`、`telemetry/impl/OpenSensorServiceImpl.java` | 删除 |
| 1.3 | `backend/src/test/.../openapi/OpenSensorApiTest.java` | 删除 |
| 1.4 | `telemetry/TelemetryService.java`、`impl/TelemetryServiceImpl.java` | 回退显式租户重载（SSE 不走它，读的是轮视图） |
| 1.5 | `openapi/OpenAccessGuard.java`、`binding/BindingService(+Impl)` | **保留** `isGranted/grantedIds/assertCanReadAny/grantedAppIds`，P4 复用 |
| 1.6 | `README.md`、`docs/shared-sensor-gateway.md`、`docs/open-api-guide.md` | 删除拉取接口条目，改为 SSE |

验收：`/open/sensor/latest` 返回 404；`mvn -DskipTests compile` 通过；`ReconcileAuthTest` 5 项通过。

---

## 5. P2 — 传感器档案改现场参数

### 5.1 模型改造

`SensorProfile` 现在用 `Block(name, unit, offset, count, List<String> metrics)` + 按指标名前缀决定除数的隐式规则。现场表有"忽略寄存器"和"有符号"列，隐式规则表达不了，改为显式槽位：

```java
public record Slot(String metric, double divisor, boolean signed, boolean business) { }
public record Block(String name, int unit, int offset, int count, List<Slot> slots) {
    public List<String> metrics() { /* business && metric != null */ }
}
```

新三块（`plan(int infraredOffset)`）：

| 块 | Unit | 起始 | 数量 | 槽位 |
|---|---|---|---|---|
| `vibration` | 1 | 0x003A | 13 | r0–r2 speed ÷100；r3–r5 忽略；r6 chip ÷100 **signed**；r7–r9 displacement ÷1；r10–r12 frequency ÷10 |
| `noise` | 2 | 0x0000 | 1 | r0 ÷10 dB |
| `infrared` | 3 | 0x0000 | 2 | r0 ambient ÷10 **signed**（诊断）；r1 target ÷10 **signed**（业务），`infraredOffset` 选择业务槽（0=r0 / 1=r1，本现场取 1） |

### 5.2 指标与点位兼容（关键约束）

- **12 个业务指标名一律不变**：`vibration_speed_x/y/z`、`vibration_chip_temperature`、`vibration_displacement_x/y/z`、`vibration_frequency_x/y/z`、`noise`、`infrared_temperature`。
  → `wcs_telemetry_cycle.measurements`、`wcs_telemetry_latest.metric`、看板选择、历史全部继续可读。
- 红外 r0 环境温度**不进点位合同**，落 `cycle.diagnostics.infrared_ambient`，SSE 帧里作为 `ambient` 附带字段。
- `SensorPointCatalog.UNITS` → `{vibration_sensor:1, noise_sensor:2, infrared_sensor:3}`；`address()` 同步。
- `SensorApplicationServiceImpl.activeUnits()` 里硬编码的 `Set.of(80,1,2)` → `Set.of(1,2,3)`（不改会导致所有指标判 STALE）。
- `SensorPollingService.poll()` 第 182 行健康汇总的 `List.of(80,1,2)` → 由 `SensorProfile` 的块定义推导，不再写死。

### 5.3 发布版本迁移（V36，Java 迁移）

现有已发布协议快照里的点位地址仍是 `80:0x003A` 等旧值。迁移动作：

1. 对每个 `wcs_sensor_application` 关联的传感器协议（kind ∈ 三个传感器），用 `SensorPointCatalog.points()` 重新生成点位；
2. 插入新 `wcs_protocol_revision`（revision+1），更新 `wcs_protocol.published_revision_id`；
3. 旧 revision 保留不删（历史任务/绑定可追溯）。

不做这一步的后果：协议详情页显示旧地址，程序节点按地址对照时误导，但不影响采集（采集走 `SensorProfile` 不解析地址）。

### 5.4 抗超时（现场振动不稳定）

现状（`SensorPollingService.poll` 第 158–166 行）：任意块失败 → `discardConnection()` → **本轮剩余块全部标 UNKNOWN 并跳过** → `cursor` 前移，下一轮从另一块开始 → 失败块进入退避（3 次后每 10 s 探测）。

对现场的后果：振动（Unit 1）几乎每轮超时，噪声/红外只能每 3 轮被读到一次（约 6 s），正好卡在 STALE 阈值（6 s）上，表现为"三路都时好时坏"。必须调整：

1. **单块失败不再中止整轮**：失败块标 `TIMEOUT`，继续读下一块（`discardConnection()` 后下一次 read 会重建连接）。
2. **同一轮累计 2 次失败才中止剩余块**：保留"总线真挂时不要连打 3 次"的原设计意图。
3. 块级退避与 `cursor` 轮转保留；每块独立截止默认 1000 ms（可配 100–10000）。

验收：
- 新单测 `SensorProfileFieldMapTest`：喂现场样例寄存器，断言 `0x0214→53.2 dB`、`0x00BA→18.6 ℃`、`0x0768→18.96 ℃`、r3–r5 不产出指标。
- `SensorProfileTest`、`SharedGatewayPointsTest`、`SharedGatewayMigrationTest`、`TelemetryBufferTest` 改造后全绿。

---

## 6. P3 — 端点维护

### 6.1 表（V36 同一迁移）

```sql
create table "wcs_device_endpoint" (
  "id" bigserial primary key,
  "tenant_id" bigint not null,
  "ref" varchar(48) not null,
  "host" varchar(128) not null,
  "port" integer not null check ("port" between 1 and 65535),
  "timeout_ms" integer not null default 1000 check ("timeout_ms" between 100 and 10000),
  "creator" varchar(128), "create_time" timestamp default current_timestamp,
  "last_update_time" timestamp default current_timestamp,
  "is_valid" boolean not null default true,
  unique ("tenant_id","ref")
);
```

**字段结论**：只有 `host / port / timeout_ms`；`ref` 由系统生成（默认 `<设备类型>-<自增>`）但展示可改；**不建 tenant 输入、不建 enabled 列**——归属取应用行的 `tenant_id`，启停由应用/采集控制。

### 6.2 后端

| 文件 | 动作 |
|---|---|
| `adapter/readonly/DeviceEndpoints.java` | 改为"DB 优先 → 配置文件兜底"；`findForTenant` 不再读 `<ref>.tenant-id`，租户由调用方（网关行）传入；加 5 s 缓存 + 保存时失效 |
| 新增 `device/endpoint/`（Entity/Mapper/Service/Impl/Controller） | `POST /endpoint/list|save|delete|test`；`save` 校验 host 非空、port 范围、ref 格式 `[a-z][a-z0-9-]{0,47}`、同租户唯一；`test` 做 TCP 连通用例（只连不发） |
| `telemetry/impl/TelemetryServiceImpl.configure()` | 端点引用仍在 `wcs_sensor_gateway.endpoint_ref`；保存前用新 `DeviceEndpoints.findForTenant` 校验 |

### 6.3 前端

`frontend/src/views/ApplicationView.vue` 的「连接地址」区（当前只读文字）改为：

```
连接地址
  [192.168.1.86] : [8899]   超时 [1000] ms   [测试连通]
  引用名 dr164-1（自动生成，可改）
```

新增 `frontend/src/api/endpoint.ts`；保存后立即刷新采集配置（不用重启容器）。

### 6.4 运行优先级

```
端点表（本租户） → cayleywcs.endpoints.<ref>.* 配置 → 报 4223「端点尚未配置」
```

验收：
- 页面把 `192.168.1.86:8899` 填上 → 保存 → 连接监控启动共享网关 → 2 s 后出数。
- 单测：DB 命中/回落/跨租户 404/非法端口 4223；配置项 `<ref>.tenant-id` 删除后无回归。

---

## 7. P4 — SSE 推送

### 7.1 契约

```
POST /open/sensor/stream          Content-Type: application/json   Accept: text/event-stream
{ app_id, app_key, access_token, request_id, data: { gatewayId?: <number> } }

event: ready   {"serverTimeMillis":…,"intervalMs":2000,
                "gateways":[{"gatewayId":3,"applicationCode":"DR164_GATEWAY_1"}]}
event: cycle   {"gatewayId":3,"cycleId":"…","startedAt":…,"finishedAt":…,
                "connectionState":"ONLINE","quality":"GOOD",
                "measurements":{"vibration_speed_x":{"value":0.6,"unit":"mm/s","quality":"GOOD","raw":60,"receivedAt":…}, …},
                "ambient":13.8}
event: expired {"serverTimeMillis":…,"reason":"token_expired"}   → 客户端重新取票后重连
: heartbeat                                                       ← 每 15 s
```

- `app_id/app_key/access_token` 仍是应用令牌（`POST /system/token` 颁发，7200 s）。
- `data` 可只订阅某一网关；缺省订阅该应用可见的全部网关。
- 断线不补发：每帧是全量快照，丢帧由下一帧覆盖（已确认可接受）。

### 7.2 实现要点

| 文件 | 动作 |
|---|---|
| `openapi/ApplicationTokenFilter.shouldNotFilter` | 追加 `/open/sensor/stream`（否则响应被 `ContentCachingResponseWrapper` 缓冲，永远不 flush） |
| `config/SecurityConfig` | 无需改（`/open/**` 已 permitAll） |
| 新增 `telemetry/stream/SensorStreamController` | 手动 `ApplicationTokenService.validate(...)`；`SseEmitter`（timeout 0）；连接时算可见网关（`bindingService.grantedIds` + 自身），无可见返回空 ready 并保持连接 |
| 新增 `telemetry/stream/SensorStreamBroadcaster` | 订阅登记表；每订阅者 `ArrayBlockingQueue<Frame>(8)`，满则丢最旧；单线程 100 ms 排空 + 15 s 心跳；客户端断开（IOException）立即移除 |
| `telemetry/polling/SensorPollingService.poll()` | 每轮组装完成后 `broadcaster.publish(gatewayId, cycleView)`（`publish` 不阻塞、不抛异常） |
| `application.yml` | `cayleywcs.telemetry.stream.interval-ms=2000`、`heartbeat-ms=15000`、`queue=8` |
| `application.yml` | `server.tomcat` 连接超时按需放开 |

授权：复用 P1.5 保留的"应用级绑定"判定（只读遥测无点位合同），租户隔离。SSE 连接建立时校验一次；网关可见集合在连接建立时固化（改授权需重连）。

### 7.3 限制（写进文档）

- 单实例部署：SSE 只推本实例采集的网关；多实例需 Redis 扇出，本期不做。
- 不落 SSE 专用缓存，数据源与管理端看板同源。

验收：
- 集成测试 `SensorStreamIntegrationTest`：建立 SSE 连接 → 注入一轮 cycle → 收到 1 条 `cycle` 帧且指标数 12；越权应用收不到。
- 真实环境：`curl -N` 每 2 s 一条 `event: cycle`。

---

## 8. P5 — 真机联调与展示

1. 用端点维护填 `192.168.1.86:8899`，红外目标寄存器偏移=1、量程 -20~100。
2. 启动共享网关采集，观察 2 s 一轮。
3. 页面/SSE 帧输出 12 项，验收值（实测基准）：

| 指标 | 实测值 |
|---|---|
| `noise` | 61.1 dB(A)（另有 57.0/58.0） |
| `infrared_temperature` | 13.8 ℃ |
| `ambient`（诊断） | 13.8 ℃ |
| `vibration_chip_temperature` | 18.96 ℃ |
| `vibration_speed_*` / `displacement_*` / `frequency_*` | 0（静止） |
| 振动块 | 若超时，`quality=TIMEOUT`，噪声/红外仍 GOOD |

4. 出报告：截图 + 一轮原始寄存器 + 转换表。

---

## 9. P6 — WMS 订阅

> 前置：加载 `cayleywms-coding` 技能；WMS 是独立 git 仓，改动在其仓内提交，最新迁移为 V157（新脚本用 V158+）。

| 步骤 | 文件 | 动作 |
|---|---|---|
| 9.1 | `backend/.../wcs/adapter/cayley/CayleyWcsAdapter.java` | 抽出 `String accessToken(WcsServerEntity)`（复用现有 token 缓存） |
| 9.2 | 新增 `backend/.../wcs/adapter/cayley/CayleyWcsSensorStream.java` | 开启 `adapter_type=cayley` 且 `enabled=true` 的服务器时订阅；`HttpClient` + `BodyHandlers.ofInputStream()` 解析 SSE；断线指数退避 1→30 s；令牌过期自动重取 |
| 9.3 | 新增迁移 `V158__wcs_sensor_reading.sql` | `wcs_sensor_latest(server_id, gateway_id, cycle_id, finished_at, quality, payload jsonb)` + `wcs_sensor_reading(server_id, gateway_id, cycle_id, finished_at, payload jsonb, unique(server_id,gateway_id,cycle_id))` |
| 9.4 | 新增 `WcsSensorService(+Impl)`/Controller | 查询最新值与最近 N 轮（供页面） |
| 9.5 | `frontend/src/view/wcs/wcsConfig/wcsConfig.vue` | 行内加「传感器」按钮 → 弹框：网关、连接状态、12 项数值+单位+质量、最后接收时间 |
| 9.6 | WMS 文档 | 按其 README 规则同步 |

验收：WMS 页面打开弹框 2 s 内出数；断开 WCS 后 10 s 内显示「数据中断」。

---

## 10. 测试矩阵

| 层 | 用例 | 目标 |
|---|---|---|
| WCS 单测 | `SensorProfileFieldMapTest`（新）、`SensorProfileTest`、`SharedGatewayPointsTest`、`SharedGatewayMigrationTest`、`TelemetryBufferTest` | 现场寄存器映射与 12 指标不变 |
| WCS 单测 | `DeviceEndpointTest`（新） | DB/配置优先级、租户、校验 |
| WCS 集成 | `SensorStreamIntegrationTest`（新，PG 隔离库） | 连接、帧、越权、断开清理 |
| WCS 回归 | `ReconcileAuthTest`、`ArchitectureConventionsTest`、`AgvTelemetryIntegrationTest`（真机模式） | 无回归 |
| WMS | `CayleyWcsSensorStreamTest`（新，本地 SSE 桩） | 解析、重连、过期 |
| 手工 | `scripts/sensor_live_check.py`（由 `tmp/dr164_read.py` 转正） | 真机一周实测 |

测试环境注意：本仓 H2 + `test-flyway` 因 V32 使用 PG 语法不可用，集成测试一律用 Docker `cayleywcs-postgres`（5433）上的隔离库 `cayleywcs_test`。

---

## 11. 风险与回滚

| 风险 | 处置 | 回滚 |
|---|---|---|
| 指标名/历史断裂 | 12 键不变，V36 只改地址快照 | 迁移 forward-only；旧 revision 保留 |
| 端点改 DB 后旧部署无记录 | DB 查不到回落配置文件 | 删表不影响配置 |
| SSE 长连接占资源 | 有界队列 + 断连清理 + 连接数上限 | 关闭端点，前端回退轮询管理接口 |
| 振动传感器硬件问题 | 质量 TIMEOUT，不阻断其他块 | 无需回滚 |
| WMS 独立仓改动 | 单独提交、单独回滚 | 停订阅即恢复旧行为 |
| 现场 IP 变更 | 界面改，立即生效 | — |

---

## 12. 自我审核

| # | 检查项 | 结论 |
|---|---|---|
| 1 | 12 个业务指标名与历史结构是否保持不变 | 通过：键名、`wcs_telemetry_*` 表结构不动，仅地址快照变更 |
| 2 | Unit/读块改动是否覆盖全部硬编码点 | 通过：`SensorProfile`、`SensorPointCatalog.UNITS`、`activeUnits` 的 `Set.of(80,1,2)`、`SensorPollingService` 健康汇总的 `List.of(80,1,2)`、`SharedGatewayProvisioner`、V36 重发布，共 6 处，已列全 |
| 3 | 红外 r0 是否有归属且不破坏合同 | 通过：只落 diagnostics + SSE `ambient`，不进点位合同 |
| 4 | 振动超时是否会饿死其他块 | 通过：本轮改为"单块失败继续（累计 2 次才中止）" + 每块独立截止 + 块级退避；P5 现场复验 |
| 5 | SSE 是否会被现有过滤器缓冲 | 通过：显式排除 `ApplicationTokenFilter`，令牌在控制器内校验 |
| 6 | SSE 鉴权口径是否与拉取一致 | 通过：复用应用级绑定 `isGranted`，租户隔离；连接时固化可见集合 |
| 7 | 端点 tenant 是否重复维护 | 通过：不建 tenant/enabled 字段，归属取应用行，删除 `<ref>.tenant-id` 配置 |
| 8 | 端点改动是否破坏既有部署 | 通过：DB 优先、配置兜底，顺序可回退 |
| 9 | 迁移是否 forward-only 且可重跑 | 通过：V36 Java 迁移，幂等（按 ref/协议判断已存在则跳过） |
| 10 | 两仓改动边界 | 通过：WCS 只做采集/推送/端点；WMS 只做订阅/存储/展示 |
| 11 | 验收是否可复现 | 通过：给出实测基准值、隔离库命令、截图要求 |
| 12 | 是否残留拉取接口引用 | 通过：P1 列明删除文件与文档位置 |

**审核结论：通过。** 三项前置条件（实施时不得违反）：

1. `SensorProfile` 重构必须保持 12 个业务指标名与 `wcs_telemetry_*` 结构不变，否则历史断档；
2. `activeUnits` 的 `Set.of(80,1,2)` 与新 Unit 必须同一批改动，否则质量全 STALE；
3. SSE 路径必须从 `ApplicationTokenFilter` 排除并在控制器内显式验令牌，否则流不 flush 或绕过鉴权。

## 13. 交付顺序与工作量

| 批次 | 内容 | 预估 |
|---|---|---|
| P1 | 撤拉取 | 0.5 h |
| P2 | 档案 + V36 + 单测 | 3–4 h |
| P3 | 端点表 + 接口 + 表单 | 3 h |
| P4 | SSE + 测试 | 3–4 h |
| P5 | 真机联调 + 报告 | 1–2 h |
| P6 | WMS 订阅 + 页面 | 3–4 h |
| 收尾 | README/文档/全量回归/部署 | 2 h |

合计约 2 个工作日，P1–P5 可当天交付，P6 次日。
