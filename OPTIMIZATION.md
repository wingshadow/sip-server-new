# 项目优化方案（基线 v2.2.0）

> 梳理日期：2026-11-20　｜　基线：`752845d`（tag `v2.2.0`，工作区待提交：`application.yml` mode=zlm）
> 方法：全仓代码/配置/依赖/测试实证扫描，每项优化均附**文件:行号**证据，不做无实证的泛泛建议。

---

## 0. 执行摘要

### 0.1 现状画像

| 维度 | 事实 | 评价 |
|---|---|---|
| 规模 | 65 个 Java 类 / 约 1.54 万行；文档 5 份（README 144KB、TECH 245KB、协议手册 133KB、OPERATIONS 16KB、CASCADE-DESIGN 28KB） | 代码轻量、文档超配——文档质量是项目最大资产 |
| 功能 | local/zlm 双媒体模式（点播/回放/下载/语音对讲/广播/PTZ/告警/OpenAPI/WebRTC） | 功能面完整 |
| 日志 | 零 `printStackTrace`、零 `System.out`、统一 SLF4J | 优于多数同规模项目 |
| 测试 | 4 类 19 用例（SDP/G711/MANSRTSP/磁盘清理），无集成测试、无 CI | **主要短板** |
| 依赖 | 7 个直接依赖，无 DB/Redis；`hutool-all` 全仓 0 引用 | 干净，有少量冗余 |
| 安全 | 4 处凭据明文、2 处硬编码 IP、无 profile | **投产阻断项** |
| 可观测 | 6 个 gauge、无 Prometheus 端点、无 traceId/MDC | 基础具备，排障效率待提升 |

### 0.2 优化项统计

| 批次 | 定位 | 项数 | 估算工时 |
|---|---|---|---|
| **批次 0** | 清理（提交遗留改动、gitignore） | 2 | 0.5 天 |
| **批次 1（P0）** | 投产阻断：安全/资源/日志 | 6 | 3~4 天 |
| **批次 2（P1）** | 稳定性 + 级联前置：方法拆分/协议收敛/测试/CI | 8 | 1.5~2 周 |
| **批次 3（P2）** | 可观测与规模化：Prometheus/MDC/profile | 4 | 3~5 天 |
| **不做** | 有明确理由的负收益项 | 4 | — |

### 0.3 与现有主线的关系

本方案**不改变**既有两条主线，而是为其降低风险：

```
批次 1 (P0) → 投产主线（OPERATIONS §7 密钥治理/服务化部署直接引用本方案 §2.1/§2.4）
批次 2 (P1) → 其中 4 项是级联 M1-M4 的前置（见 §5 映射表）
批次 3 (P2) → 试点期按需
```

---

## 1. 现状梳理

### 1.1 包结构（65 类）

| 包 | 类数 | 职责 | 备注 |
|---|---|---|---|
| `handler` | 12 | SIP 方法级处理器 + `SipResponder`/`SipUtil` | 分发清晰 |
| `service/media` | 3 | 会话生命周期 / RTP 收流 / 端口池 | `MediaService` 1476 行（最大） |
| `service/zlm` | 2 | ZLM API 客户端 + 媒体面会话 | `ZlmMediaService` 1407 行 |
| `service/voice` | 2 | 对讲/广播 + RTP/TCP 端点 | `VoiceService` 1156 行 |
| `sip` | 4 | SDP/SIP 报文构建、Digest | `SipRequestBuilder` 977 行 |
| `api` | 11 | 开放接口（Key 鉴权/DTO/异常映射） | 分层正确 |
| `config` | 9 | 配置绑定 + 过滤器 | org 良好 |
| `controller` | 3 | 管理页 REST | `DeviceController` 621 行 |
| `model` | 7 | POJO | — |
| `service`（根） | 5 | 设备注册表/目录/鉴权/磁盘清理/告警 | — |
| `monitor`/`netty`/`parser`/`websocket` | 各 1 | 指标/UDP 服务/录像解析/语音 WS | — |

**TOP5 大类**：`MediaService`(1476) > `ZlmMediaService`(1407) > `VoiceService`(1156) > `SipRequestBuilder`(977) > `DeviceController`(621)。

### 1.2 关键机制现状（影响优化决策）

| 机制 | 现状 | 证据 |
|---|---|---|
| 线程模型 | 每会话 1 收流线程 + 每 sink 1 写线程（daemon），`ArrayBlockingQueue(512)` 满丢最旧 | `RtpReceiver.java:137-140, 539-569` |
| 无界池 | **2 处 `Executors.newCachedThreadPool`（无上限）** | `MediaService.java:172`、`ZlmMediaService.java:188` |
| 状态存储 | 全内存，重启即丢（设备表/会话/语音/告警订阅） | `DeviceRegistry.java:25`、`MediaService.sessionsByKey`、`VoiceService.java:95-104` |
| ffmpeg 参数 | 码率/gop/profile 写死在代码里，仅 preset/crf 可配 | `MediaService.java:1083-1142` |
| 协议拼装 | SDP 7 处手写、MANSCDP XML 6 处手拼 | `SipRequestBuilder.java:162,181,276,304,658,704,847`；`CatalogService.java:22-48` 等 |

---

## 2. 问题清单与优化方案

> 优先级：**P0** = 投产阻断；**P1** = 稳定性/级联前置；**P2** = 演进增强

### 2.1 配置与安全

| # | 优先级 | 问题（实证） | 方案 | 改动量 |
|---|---|---|---|---|
| S1 | **P0** | 4 处凭据明文：设备注册密码 `12345678`（`application.yml:24`）、ZLM secret（`:97`）、OpenAPI key（`:126`）、页面登录密码（`:169`） | 全部改环境变量占位符：`${SIP_PASSWORD:12345678}` 形式（保留缺省便于开发），生产由 systemd `Environment=` 注入 | yml 改 4 行 + OPERATIONS §2 补注入示例 |
| S2 | **P0** | 2 处硬编码 IP：`sip.server.ip: 192.168.8.104`（`:12`）、`zlm.media-ip: 192.168.8.104`（`:99`） | 同上占位符化（`${SIP_IP:...}`/`${MEDIA_IP:...}`），并在启动日志打印生效值 | yml 改 2 行 |
| S3 | P1 | 单文件配置、无 profile：dev 与 prod 无法区分（prod 应关闭 `health.show-details`、收紧日志） | 新增 `application-prod.yml`（3~5 项覆盖），启动加 `--spring.profiles.active=prod` | 新增 1 文件 + 部署脚本 1 行 |
| S4 | P2 | Actuator 无保护且 `show-details: always`（`:136-139`） | prod profile 下改 `never` + 绑定 127.0.0.1 或独立管理端口（`:141-142` 已有注释示例） | profile 内 2 行 |

### 2.2 可靠性与资源

| # | 优先级 | 问题（实证） | 方案 | 改动量 |
|---|---|---|---|---|
| R1 | **P0** | 2 处无界线程池：ffmpeg 日志 drain（`MediaService.java:172`）、ZLM 下载（`ZlmMediaService.java:188`）——极端情况下线程数无上限 | 改有界：固定池（如 16）+ `CallerRunsPolicy`，或 `Semaphore` 限流；任务本质是 IO drain，固定池足够 | 2 处各 3 行 |
| R2 | **P0** | `RtpReceiver.run()` 循环退出（`RtpReceiver.java:169-176`）不关自身 socket，依赖 `stop()` 路径；异常直退时泄漏 | 循环退出 `finally` 内兜底 `socket.close()`（幂等），`stop()` 保持 | 3 行 |
| R3 | **P0** | `FlvController.java:343` 取 `resp.getOutputStream()` 未关闭；`MediaService.java:1271` 有被注释的 `p.waitFor()` 死代码 | 前者加 try-with-resources（或 finally flush）；后者删除 | 5 行 |
| R4 | P1 | 10 处静默吞异常（`OpenApiController:323/327/331`、`MediaService:1363/1424`、`RtpReceiver:130`、`ZlmMediaService:974/1253`、`VoiceService:621/991`、`VoiceWebSocketHandler:162`）；另有多处 `catch(Exception)` 只打 message 不打栈（`MediaService:1038`、`VoiceService:446/456/585`） | 逐处补 `log.debug/warn`（带业务主键 callId/deviceId）；仅对"预期内"异常保留静默并加注释说明 | 10~15 处各 1 行 |
| R5 | P1 | `start.ps1` 强杀旧进程无优雅停机、无健康检查等待（`:1-27`） | 加 `actuator/health` 轮询等待就绪（最多 30s）+ 打印结果 | 脚本 ~15 行 |

### 2.3 代码质量与可维护性

| # | 优先级 | 问题（实证） | 方案 | 改动量 |
|---|---|---|---|---|
| C1 | P1 | 4 个超长方法：`MediaService.doStartLive`（`:224-353`，129 行）、`MediaService.sendDownloadControl`（`:690-809`，119 行）、`ZlmMediaService.startInternal`（`:461-589`，129 行）、`ZlmMediaService.handleResponse`（`:1098-1202`，104 行） | 按"SDP 协商 / 端口申请 / ffmpeg 启动 / sink 挂载 / 应答回填"切段抽私有方法；**不改逻辑只改结构**，每步配 1 行注释 | 4 个方法，约 -0/+80 行净变化 |
| C2 | P1 | SDP 手写 7 处（`SipRequestBuilder:162/181/276/304/658/704/847`），`v=0` 与 `f=v/2/5/25/1/2/1` 重复散落 | 类内抽 `SdpBuilder`（局部类或独立 `sip/SdpDraft`）：统一 `v=/o=/s=/c=/t=/m=/y=`，各业务方法只填差异项（点播 vs 回放 vs 语音 vs 广播） | 收敛后 ~-120 行 |
| C3 | P1 | MANSCDP XML 手拼 6 处（`CatalogService:22-48`、`DeviceQueryHandler` 3 处、`DeviceControlHandler`、`AlarmSubscribeHandler:421`、`RecordQueryHandler`；另 `SipRequestBuilder:332/365/798` 拼 body） | 新增 `sip/ManScDpBuilder`：`catalog()/deviceInfo()/recordInfo()/control()/alarmSub()` 5 个静态方法，XML 转义统一处理（现有多处漏转义风险） | 新增 ~150 行，替换 6 处 |
| C4 | P1 | **级联前置**：目录应答元数据写死 `HIKVISION`/`340200`/`test`（`CatalogService.java:34-44`） | 抽 `CascadeProperties`（或 `PlatformProperties`）配置 Manufacturer/CivilCode/Address/Model，缺省保持现值 | ~20 行 + yml 4 项 |
| C5 | P1 | ffmpeg 参数写死：码率档位/gop/`-profile:v high` 硬编码（`MediaService.java:1083-1142`），ZLM 下载复制同一套（`ZlmMediaService.java:751-793`） | `MediaProperties` 增 `video-bitrate/gop/profile` 3 个可配项，两处统一从配置取；ZLM 那份改为调用共享私有方法 | ~40 行 + yml 3 项 |
| C6 | P2 | `VoiceService` 内 2 处绕过 `SipRequestBuilder` 直接拼 `SIP/2.0` 字面量 | 改走 builder（补齐缺失的重载） | ~10 行 |

### 2.4 可观测性

| # | 优先级 | 问题（实证） | 方案 | 改动量 |
|---|---|---|---|---|
| O1 | P1 | **日志三套并存**：`logback.xml`（`sip-service.log`）+ `application.yml:144` `logging.file.name: ./logs/sip.log` + `start.ps1:22` 重定向 `server.out.log` ——单实例 3 组文件、轮转重复 | 收敛为 logback 单一权威：删 yml 的 `logging.file.name`；`start.ps1` 仍重定向（兜底 JVM 级输出）但注释说明不再作为业务日志 | 删 1 行 + 注释 |
| O2 | P2 | 无 Prometheus 端点（无 registry），6 个 gauge 只能在 `/actuator/metrics` 手查；无 Counter/Timer | 加 `micrometer-registry-prometheus` 依赖 + 暴露 `prometheus`；补 4 个 Counter/Timer：点播成功/失败、级联转发 failures、ffmpeg 启动耗时、SIP 收包数 | 依赖 1 + 代码 ~50 行 |
| O3 | P2 | 无 traceId/MDC（全仓 0 命中），跨线程链路（收包→队列→写线程）无关联键 | `callId` 天然是关联键：`RtpReceiver`/`MediaService` 关键线程 `MDC.put("callId", ...)`，logback pattern 加 `%X{callId}` | pattern 1 行 + 3 处 MDC |
| O4 | P2 | 前端静态资源无指纹（882KB 播放器 JS 缓存策略靠浏览器启发式，仅 `playback.html:9` 有 `?v=`） | 6 个页面统一 `?v=<版本>`（从同常量注入） | 6 处 |

### 2.5 工程化

| # | 优先级 | 问题（实证） | 方案 | 改动量 |
|---|---|---|---|---|
| E1 | P1 | **测试薄**：19 用例全为纯单测，`handler/`、`controller/`、三大 Service（63KB/54KB/49KB）零覆盖；无 `@SpringBootTest` | ① 冒烟集成测试 1 个：`@SpringBootTest` + context 加载 + `/actuator/health` 200 + OpenAPI 无 Key 401；② handler 层 Mockito 补 3 个关键用例（REGISTER 401 挑战、Catalog 查询应答、INVITE→SDP 解析） | 新增 2~3 个测试类，~300 行 |
| E2 | P1 | 无 CI、无 mvnw（新机器需自装 Maven/JDK17） | 引入 mvnw（`mvn -N wrapper:wrapper`）+ `.github/workflows/ci.yml`（push/PR 跑 `mvn -B verify`，JDK17 矩阵） | 新增 3 文件 |
| E3 | P1 | 未使用依赖 `hutool-all`（全仓 0 引用）、`netty-all` 全量但仅用 buffer/channel/bootstrap/transport | 删 hutool；`netty-all` 换 `netty-handler`+`netty-codec`+`netty-transport`（3 个模块，按实际 import 收紧） | pom 改 5 行，需回归 UDP 收包 |
| E4 | P1 | `.gitignore` 未覆盖 `downloads/`、`hls/`（`application.yml:70,153` 默认写这两个目录），媒体产物随时误提交 | 补 2 行 | 2 行 |

### 2.6 清理（批次 0）

| # | 问题 | 动作 |
|---|---|---|
| L1 | 工作区有未提交改动：`application.yml` mode `local→zlm` | 确认后提交（作为独立 commit，避免与优化批次混淆） |
| L2 | tag 风格分裂：`v1.0.0`/`v2.1.0` 与 `V2.2.0`（大写 V 且与 v2.1.0 同一提交） | 统一小写 `v`；后续打 tag 前 `git tag -d V2.2.0` 重打（或保留并在文档说明） |

---

## 3. 分期路线图

```
批次 0（0.5 天）  L1 L2 E4                     ← 清场
批次 1（3-4 天）  S1 S2 R1 R2 R3 O1            ← 投产阻断解除，OPERATIONS §7 密钥治理直接引用
   验收：明文扫描 0 命中；连续 72h 跑 8 路点播，线程数有界；日志仅 logback 两组文件
批次 2（1.5-2 周）C1 C2 C3 C4 C5 R4 R5 E1 E2 E3 ← 稳定性 + 级联前置
   验收：mvn verify 全绿（含新集成测试）；CI 首跑通过；级联 M1 开工无阻塞
批次 3（3-5 天）  S3 S4 O2 O3 O4 C6            ← 试点期按需
```

**关键路径**：批次 1 完成后即可进入投产主线（服务化部署 → 回归验证 → 试点）；批次 2 中 C1/C2/C3/C4 是级联 M1-M4 的直接前置，可与级联立项决策并行。

---

## 4. 与级联（M1-M4）的映射

| 级联里程碑 | 依赖的优化项 | 原因 |
|---|---|---|
| M1 注册保活 | S1（密码配置化） | 上级密码绝不能明文进 git |
| M2 目录映射 | C4（平台元数据可配）、C3（XML 收敛） | 上级看到的本平台目录信息必须可配，Catalog 应答复用 builder |
| M3 点播中转 | C1（doStartLive 拆分）、C2（SDP 收敛）、R1（线程池有界） | 级联插桩点落在 doStartLive 内；`CascadeSdpBuilder` 需复用 SDP 底座；每级联点多 1 转发线程 |
| M4 观测 | O2（Prometheus）、O3（MDC） | 级联转发 sent/failures 需指标暴露，排障需 callId 串联 |

---

## 5. 明确不做（及理由）

| 项 | 理由 |
|---|---|
| 引入 DB/Redis 持久化会话 | 单机 <100 路场景内存是正解：重启恢复价值低于复杂度；集群化（容量触顶）时再立项——与既有结论一致 |
| 前端引入构建链（npm/vite） | 882KB 播放器已本地内置、可离线运行，改造成本 > 收益 |
| `SipRequestBuilder` 全面重写 | 仅做内部收敛（C2），不改变调用面——重写风险大于收益 |
| 语音对讲 ZLM 媒体面改造 | 现有 local 链路稳定；ZLM 语音面属二期需求（既有结论） |

---

## 6. 验收标准

| 项 | 标准 |
|---|---|
| 安全（S1/S2） | `grep -rn "12345678\|DXk5je\|9f2c7a51\|Raonecloud@2026\|192.168.8.104" src/main/resources` 在 prod profile 下 0 命中 |
| 资源（R1-R3） | 8 路并发点播 72h：线程数稳定（≤ 会话数×2 + 常量）；`lsof`/`netstat` 无残留 socket |
| 日志（O1） | `logs/` 下仅 `sip-service.log*`、`sip-service-error.log*`、`server.out.log`（JVM 兜底） |
| 质量（C1-C5） | 最长方法 <80 行；SDP 拼装仅 `SdpDraft` 一处写 `v=0`；XML 仅 `ManScDpBuilder` 写 `<Response>` |
| 工程（E1/E2） | `mvn -B verify` 全绿且用例数 ≥25（含集成测试）；CI 在 PR 时自动跑 |
| 回归 | 既有 4 类单测全绿；P0 四场景（点播/回放/下载/语音）真机冒烟通过 |

---

## 附录 A：证据索引（扫描结论）

| 结论 | 证据 |
|---|---|
| 零 printStackTrace / System.out | 全仓 grep 0 命中 |
| hutool 未使用 | `grep -r hutool src/` 0 命中 |
| 无 DB/Redis | `pom.xml:28-64` 无 JDBC/Redis；`application.yml:138` 注释佐证 |
| 无 CI/Dockerfile/mvnw | 全仓 glob 0 命中 |
| 无 traceId | `grep -r "MDC\|traceId" src/main/java` 0 命中 |
| 测试 19 用例 | 4 类：SdpParserTest(6)/G711aTest(7)/SipRequestBuilderMansrtspTest(3)/DiskRetentionServiceTest(3) |
| 静态资源离线可用 | 6 个 html 的 script/link 全为站内路径，无 CDN |
