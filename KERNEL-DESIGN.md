# 产品内核设计与实施（GB28181 实时引擎）

> 定位：在 v2.2.0 参考实现之上，抽出**可复用、可扩展的 GB28181 实时协议内核**。
> **系统规模：小型系统** —— 单机单进程、单 jar、几十~几百路设备、在线流并发 <50、扩展方 1~3 个（同 jar）、单租户、私有化现场。
> 基线：65 类 / 约 1.54 万行 / 单模块 Spring Boot 3.3.5。
> 关联：`OPTIMIZATION.md`（维护与安全）、`CASCADE-DESIGN.md`（级联，内核首个消费者）。

---

## 1. 立项决策

### 1.1 定位

**目标客户（三条画像）**：

1. **小型平台**：几十~几百路设备、在线流并发 <50、单机部署、无专职运维
2. **预算受限**：开源自建（WVP+ZLM）免费可用，但没人愿意长期维护；**付费意愿在"交付与省心"，不在 license**
3. **集成商 / 局方内部 IT**：要把国标设备接进已有系统，不愿为一次集成引入两个外部组件（ZLM + 配置调优）

**差异化（对标 WVP+ZLM）**：

| 维度 | WVP + ZLM | 本产品 |
|---|---|---|
| 部署 | JDK + ZLM + 改 `config.ini` + 手工对齐 4 个端口 | **单安装包**（内嵌 jre/zlm/ffmpeg，配置自动生成，进程托管） |
| 首次可用 | 半天 ~ 1 天 | **10 分钟**（向导 + 自检） |
| 运维 | 两套日志、两套概念 | 一个健康页、一套日志 |
| 能力 | 上限 | **持平**（复用 ZLM），不追求超越 |

**价值主张一句话**：不追求比 WVP 强，追求"**装一次就跑**"。因此交付体验权重 > 协议能力权重 > 扩展性权重；**不做授权/加密/试用期机制**。

| 形态 | 定义 | 状态 |
|---|---|---|
| **参考实例**（现在） | 单进程、功能完整、供学习与验证 | ✅ v2.2.0 即此形态，保留为**回归基线** |
| **产品内核**（目标） | 边界清晰、扩展不改内核、引擎可替换 | ❌ 待建（本方案） |
| **产品**（更远） | 内核 + 扩展 + 交付运维 | ❌ 不在本方案（见 `OPTIMIZATION.md`） |

内核的价值只两件事：**换引擎不动信令、加功能不动内核**。

**小型系统三条纪律**（本方案所有取舍的尺子）：

1. **只解决"改动扩散"**——包边界 + 1 个 SPI 足够，不做 Maven 多模块 / 微服务 / 插件热加载
2. **工程化按需**——不设第三方 API 兼容承诺、不做发布矩阵、不冻结事件契约
3. **抽象先有第二个实现**——只有 `MediaEngine` 满足（local/zlm 已并存），其余等真需要再抽

### 1.2 内核范围

| 层 | 内容 | 归属 |
|---|---|---|
| 信令面 | SIP 传输(UDP)、事务/对话、REGISTER+Digest、Keepalive、MESSAGE 路由、SDP 协商 | **内核** |
| 设备拓扑 | 设备/通道注册表、在线状态、目录缓存 | **内核** |
| 实时媒体 | 实时点播、语音对讲/广播 RTP、端口池、SSRC 分配、一路多分发 | **内核** |
| 编解码 | G.711 A-law | **内核** |
| 拉流会话机制 | INVITE/ACK/BYE + SDP 协商 + MANSRTSP(INFO) + 会话类型（LIVE/PLAYBACK/DOWNLOAD） | **内核**（AD-1） |
| 回放/下载业务 | 录像列表/时间轴、控制参数编排、下载任务与 MP4 落盘 | 扩展 |
| PTZ/告警/录像查询 | 内核路由消息，业务语义在扩展 | 扩展 |
| OpenAPI/Web/前端 | HTTP、WS、静态页 | 扩展 |
| 国标级联 | B2BUA 中转 | 扩展 |
| 存储 | 录像索引、告警落库 | 扩展（内存态，不设 SPI） |

### 1.3 关键决策

| ID | 决策 | 理由 / 代价 |
|---|---|---|
| **AD-1** | 回放/下载**按"机制/业务"切开**：INVITE/SDP/MANSRTSP/会话类型入内核，业务在扩展 | 对齐 WVP 实证：`InviteStreamType{PLAY,PLAYBACK,DOWNLOAD,…}` 同一枚举、同一 `SIPCommander` + `InviteRequestProcessor`；业务侧才分 play/playback。机制拆不开，业务必须拆 |
| **AD-2** | **zlm = 产品默认引擎，且随包托管自启**（`ZlmProcessManager`）；local 仅作离线/CI/无二进制现场的应急，不投入增强 | 三条硬理由：① **能力上限**——PS 解复用/封装/转码/GOP 缓存自研追不上；② **并发成本**——local 每路点播 = 1 个 ffmpeg 进程 + HLS 切片，20~50 路即 CPU/进程数失控，zlm 纯内存转发；③ **交付**——`startSendRtp` 已覆盖级联 SSRC 改写/语音下行/一路多推 |
| **AD-3** | **永久单 Maven 模块**，只做包级隔离 + 3 条 ArchUnit 规则 | 无独立发布需求；拆 pom 的构建/IDE 成本 > 收益 |
| **AD-4** | **单体分层 + 内部 API**，不做嵌入式 SDK，不微服务化 | 内核与 app 同生共死，无第三方引用场景 |
| **AD-5** | 状态为内核内部 `SessionRegistry`（普通类，**非 SPI**），内存态 | 单进程内存态足够；真需持久化时再抽（先有需求再抽象） |
| **AD-6** | 事件用 **Spring `ApplicationEventPublisher`**，首批 4 个事件，不自建总线 | 扩展方 1~3 个且同进程，Spring 事件已足够解耦 |
| **AD-7** | 语音：**RTP 收发入内核**，WS 桥接留 `ext/web` | `VoiceService`(1156 行) 混三类职责，必须切 |
| **AD-8** | **两种交付包**：`standard`（内嵌 ZLM，托管自启，默认）/ `lite`（无 ZLM，local 引擎） | 单安装包是核心差异点；lite 仅保底，必须随包标注边界：HLS 6~15s 延迟、每路 1 个 ffmpeg 进程、>20 路不保证 |

---

## 2. 现状盘点（内核视角）

### 2.1 可沉淀资产

| 现有 | 内核价值 | 证据 |
|---|---|---|
| `handler/` 12 个（按 SIP 方法拆分） | 分发形状已正确，仅需依赖倒置 | `RegisterHandler` / `MediaSignalHandler` / `DeviceQueryHandler` … |
| `RtpReceiver` + `SinkWriter` + `RtpPortPool` | **最核心资产**：收流定位、一路多分发、有界队列满丢最旧 | `RtpReceiver.java:162/185/278/535-613`、`RtpPortPool.java:59` |
| `SdpParser` | 解析已收敛（媒体级 `c=`、`y=`、`a=setup`） | `SdpParser.java:22-144` |
| `DeviceRegistry` | 设备拓扑雏形 | `DeviceRegistry.java:25` |
| `CatalogService` | 目录/原子查询应答 | `CatalogService.java:22-48` |

### 2.2 内核化债务

| 债务 | 现状 | 内核要求 |
|---|---|---|
| **双媒体实现未抽象** | `MediaService`(1476) 与 `ZlmMediaService`(1407) 并行，ffmpeg 参数/会话生命周期/下载流程同构复制（`MediaService:1083-1142` vs `ZlmMediaService:751-793`） | 抽 `MediaEngine`，二者降为实现 |
| **协议拼装内联** | SDP 手写 7 处（`SipRequestBuilder:162/181/276/304/658/704/847`）；XML 手拼 6 处（`CatalogService:22-48`、`DeviceQueryHandler`、`DeviceControlHandler`、`AlarmSubscribeHandler:421`、`RecordQueryHandler`）+ body 3 处（`SipRequestBuilder:332/365/798`） | 收敛到 `protocol/sdp`、`protocol/manscdp` |
| **状态散落 5 处** | `DeviceRegistry`、`MediaService.sessionsByKey`、`VoiceService`(95-104 四个 map)、`ZlmMediaService`、告警订阅表 | 统一 `SessionRegistry` |
| **handler 直连具体服务** | INVITE 处理器直接操作 `MediaService` | 依赖倒置到 `MediaEngine` |
| **语音职责混杂** | `VoiceService`(1156)：SIP 信令 + RTP/TCP 端点 + WS 桥接 | 按 AD-7 切三份 |
| **超长方法** | `doStartLive`(129) / `startInternal`(129) / `sendDownloadControl`(119) / `handleResponse`(104) | 内核公共路径 <80 行 |

> **另有一条产品化缺口（非内核债）**：全仓 13 个文件均为 ZLM **客户端**调用，无启动/健康检查/配置生成——客户须自行部署 ZLM 并手工对齐端口，与 WVP 同病。K5 解决（AD-8）。

### 2.3 已有优势（不要破坏）

- `SinkWriter` 独立写线程 + 512 有界队列：慢下游**绝不阻塞收包线程**——内核正确的背压模型
- 语音 TCP 协商规范（`a=setup:passive`、`a=connection:new`，已解析 `a=setup`）
- 全 SLF4J、零 `printStackTrace` / `System.out`

---

## 3. 目标架构

### 3.1 依赖方向

```
        ext/*   record alarm cascade web
          │   只能依赖 core（不依赖 engine 实现）
          ▼
        engine/*   local | zlm（实现 MediaEngine）
          │
          ▼
        core   protocol · signal · media · events    ← 禁止依赖 engine/ext/app
          ▲
          │ Spring DI 装配
        app    配置、启动、指标
```

**硬规则**：`core` 不得出现 `@RestController`、不引用 `static/`、不依赖 `spring-boot-starter-web`。

### 3.2 包结构（单模块内落位，ext 只 4 个包）

```
com.example.sip
├── core/
│   ├── protocol/   sdp/（SdpDraft SdpParser） manscdp/（ManScDpBuilder）
│   │               sip/（报文 头解析 Digest） codec/（G711a）
│   ├── signal/     transport/(UdpSipServer) dialog/ registry/(DeviceRegistry)
│   │               route/(handler 12) catalog/
│   ├── media/      MediaEngine MediaSession SessionRegistry RtpReceiver
│   │               SinkWriter RtpPortPool voice/(RTP 端点)
│   └── events/     DeviceOnline DeviceOffline SessionStarted SessionEnded
├── engine/local/   LocalMediaEngine（现 MediaService 演化）
├── engine/zlm/     ZlmMediaEngine（现 ZlmMediaService 演化）+ ZlmApiClient
├── ext/
│   ├── record/     回放业务 + 下载业务 + MANSRTSP 参数编排
│   ├── alarm/      订阅管理与 Webhook 推送
│   ├── cascade/    级联（CASCADE-DESIGN，后续）
│   └── web/        controller 3 + api 11 + voiceui + static/
└── app/            Application Config*（9 类） Metrics
```

### 3.3 唯一 SPI：`MediaEngine`（外加两个轻量机制）

```java
// core/media/MediaEngine.java —— 内核唯一 SPI
public interface MediaEngine {
    String name(); boolean available();

    /** 入向会话：LIVE/PLAYBACK/DOWNLOAD 共用同一 INVITE 状态机（AD-1） */
    MediaSession start(SessionSpec spec) throws MediaException;

    /** 出向：级联转发 / 语音广播下行。ZLM: startSendRtp；local: SinkWriter + Forwarder */
    void startForward(ForwardSpec spec) throws MediaException;
    void stopForward(String callId, String dstKey);

    /** 语音对讲/广播 RTP 端点（UDP 或 TCP 被动） */
    VoiceEndpoint openVoice(VoiceSpec spec) throws MediaException;

    void stop(String callId);
    Collection<MediaSession> sessions();
}

public enum SessionType { LIVE, PLAYBACK, DOWNLOAD }

public record SessionSpec(SessionType type, String deviceId, String channelId,
                          String localIp, int wantPort, int ssrc, String upstreamSdp) {}

public record ForwardSpec(String callId, String dstIp, int dstPort, int ssrc,
                          boolean udp, int pt, boolean ps, boolean audioOnly, int srcPort) {}
```

**两个轻量机制**（刻意不做成接口）：

| 机制 | 形态 | 理由 |
|---|---|---|
| 状态 | `SessionRegistry` 普通类（`ConcurrentHashMap`） | 单进程内存态；需要持久化时再抽接口 |
| 事件 | Spring `ApplicationEventPublisher` + 4 个 record 事件 | 扩展方少且同进程，无需自建总线 |

**`ForwardSpec` 为何长这样**：字段刻意对齐 ZLM `startSendRtp`（`ssrc / use_ps / pt / only_audio / src_port / is_udp`）——**按能力最强者建模**，否则接 ZLM 必然削足适履；local 实现负责翻译成自研转发器。

**引擎粒度**：K2 采用"整段引擎"（`start` 内部保留各自发 INVITE），改动最小、行为等价；不预先细拆，避免 1400 行类一次性重写。

**AD-1 落地含义**：回放/下载的**参数编排**（起止时间、倍速、文件路径）由 `ext/record` 构造 `SessionSpec` 后传入，引擎只做协商、收流、MANSRTSP 发送——所以内核只需一个枚举 + 一个 `sendManSrtsp` 方法，不需要 `PlaybackEngine`。

### 3.4 依赖规则（ArchUnit 3 条）

1. `core..` 不得依赖 `ext..`、`engine..`、`app..`
2. `core..` 不得依赖 `org.springframework.web..`、`javax.servlet..`
3. `ext..` 不得依赖 `engine..`（只能经 `MediaEngine` 接口）

> 不做"ext 之间互不依赖"与"core.api 子包隔离"——扩展方少且同 jar，靠 review 即可。

---

## 4. 迁移映射（包级，65 类 → 目标归属）

| 现有包 | 类数 | 目标归属 | 动作 | 阶段 |
|---|---|---|---|---|
| `handler/` | 12 | `core/signal/route` | 保留拆分；**注入 `MediaEngine`** 而非具体服务 | K1 |
| `netty/`、`model/`、`monitor/` | 9 | `core/signal`、`core/model`、`app` | 平移 | K1 |
| `config/` | 9 | `app/config` | 平移；`MediaProperties` 拆内核/扩展参数 | K1 |
| `service/`（`DeviceRegistry`/`CatalogService`） | 2 | `core/signal` | 平移 | K1 |
| `sip/`（`SipRequestBuilder` 977） | 4 | `core/protocol` | `SdpParser` 平移；`SipRequestBuilder` 拆 `SdpDraft` + 消息体构造 | K3 |
| `parser/`（`RecordInfoParser`） | 1 | `core/protocol` | 平移 | K3 |
| `service/media/`（`MediaService` 1476 + `RtpReceiver` + `RtpPortPool`） | 3 | `core/media` + `engine/local` | `RtpReceiver`/`SinkWriter`/`RtpPortPool` **留 core**；`MediaService` → `LocalMediaEngine` | K2 |
| `service/zlm/` | 2 | `engine/zlm` | 改名 `ZlmMediaEngine`；与 local 抽公共工具 | K2 |
| `service/voice/`（`VoiceService` 1156） | 2 | `core/media/voice` + `ext/web` | RTP/TCP 端点入 core；WS 桥接出 ext | K2 |
| `service/`（`DiskRetentionService`/`AlarmWebhookPush`/`AuthService`） | 3 | `ext/record`、`ext/alarm`、`ext/web` | 移出内核 | K4 |
| `api/` + `controller/` | 14 | `ext/web` | 平移（Key 鉴权、DTO、异常映射保留） | K4 |

**移动原则**：K1 只做 `git mv` + 包声明 + 依赖倒置，**不改一行业务逻辑**——行为零变化、可随时回滚。

---

## 5. 实施路径（K1-K5，约 4 周；K5 建议最先做）

### K1 骨架与依赖倒置（3-4 天）

- `MediaEngine` 接口 + `MediaEngineAdapter`（先包住 `MediaService`，不归一）
- handler 注入接口；包级移动（§3.2 落位）；ArchUnit 3 条
- **验收**：`mvn verify` 全绿、`git diff` 无业务逻辑变更、19 用例通过

### K2 媒体引擎归一（5-6 天）

- local/zlm 各实现 `MediaEngine`（含 `startForward`）；同构逻辑抽到 `core/media/util`（ffmpeg 参数 `MediaService:1083-1142` 与 `ZlmMediaService:751-793` 合一）
- `SessionRegistry` 统一 5 处状态；`doStartLive`/`startInternal` 拆到 <80 行
- **验收**：**zlm 全量回归 + local 冒烟**（启动/点播/停流），不做 2×N 矩阵

### K3 协议层收敛（2-3 天）

- `SdpDraft`（7 处 SDP → 1 个 builder）、`ManScDpBuilder`（6 处 XML + 3 处 body → 5 个静态方法，统一转义）
- **验收**：`append("v=0")` 仅 1 处、`<Response>` 仅 1 处、两 builder 各有单测

### K4 扩展归位（3-4 天，不新写功能）

- `ext/record` / `ext/alarm` / `ext/web` 归位；`AlarmWebhookPush` 改为订阅 `AlarmReceived` 事件
- **验收**：归位后 `git diff --stat` 显示 `core/` 零改动

### K5 交付形态（3-4 天，`app/` 层，不依赖 K1-K4）

- `ZlmProcessManager`：启动自检 → 拉起 → 健康轮询（`/index/api/getServerConfig`）→ 崩溃重启（退避）→ 优雅退出
- `config.ini` 自动生成：http/rtsp/rtp 端口按可用性探测，secret 随机生成，hook 指向本服务——**客户不碰任何 ZLM 配置**
- `/api/health`：SIP 端口、ZLM 进程、ffmpeg 可执行、磁盘余量、设备在线数、活动流数
- 打包：`jar + jre + zlm + ffmpeg + 启动脚本`（Windows service / systemd）；`lite` 包只含 `jar + jre`
- **验收**：一台**无 JDK、无 ZLM** 的干净机器，解压后 10 分钟内跑通点播与回放

```
K5 ──► 试点（不依赖内核化，可最先做）
K1 ──► K2 ──► K3
       └──► K4（只依赖 K1）
前置：E1 集成测试骨架（K2 验收必需）；OPTIMIZATION 批次 1（P0）建议先做但不阻塞
```

---

## 6. 质量保障（小型系统版）

| 手段 | 内容 |
|---|---|
| 回归基线 | v2.2.0 封存为基线；每阶段末跑 4 场景真机冒烟（点播/回放/对讲/目录） |
| 引擎验收 | zlm 全量回归 + local 冒烟；**不追求双跑矩阵** |
| 依赖约束 | ArchUnit 3 条规则 |
| 协议单测 | `SdpDraft` / `ManScDpBuilder` 各 2~3 用例 |
| 交付自检 | 干净机器（无 JDK/ZLM）解压即跑；`standard` 与 `lite` 两包各跑一次冒烟 |

## 7. 内核完成判据（5 条）

1. `core` 编译期不依赖 `ext` / `engine` / 宿主 web（ArchUnit 验证）
2. 新增功能以 `ext/` 落地时，`core/` 零改动
3. `mode` 切换（local↔zlm）信令层零代码改动，仅配置
4. 内核公共路径最长方法 <80 行
5. `standard` 包在干净机器上 10 分钟内跑通"装 → 加设备 → 看点播"（交付判据，与内核判据并列）

## 8. 风险与对策

| 风险 | 对策 |
|---|---|
| 引擎归一引入回归（两套 1400 行合并） | 先补 E1 集成测试；K2 期间功能冻结；zlm 全量回归兜底；每步可独立回滚 |
| 语音拆分影响面最大（1156 行混三类职责） | **最后动语音**：K2 只抽 RTP 端点，WS 留 K4；期间走真机回归 |
| 继续投入 local 引擎（对称性陷阱） | AD-2 明确：local 只保最小可用，**新增媒体能力一律走 zlm 引擎** |
| 与级联 M3 抢同一批文件 | 级联插桩点在 `RtpReceiver`（`core/media`，K2 只平移），**M3 可与 K2 并行** |
| 内核化期间新增需求 | K1-K3 期间新功能一律以 `ext/` 形式并行走，不进 core |
| 内嵌 ZLM / ffmpeg 的许可与升级 | ZLM 为 MIT，可随包分发；ffmpeg 选 **LGPL 构建、动态链接**并附许可与源码声明；ZLM 版本固定并登记在发版说明，不跟随上游滚动 |

## 9. 与现有文档 / 主线衔接

| 文档/主线 | 关系 |
|---|---|
| `OPTIMIZATION.md` 批次 1（P0 安全/资源） | 建议先做（3-4 天），不阻塞内核化 |
| `OPTIMIZATION.md` C1/C2/C3 | 被 K2 / K3 **吸收**，不再单独立项 |
| `OPTIMIZATION.md` E1（集成测试） | K2 验收前提，必须先于 K2 |
| `CASCADE-DESIGN.md` M1-M4 | 级联是内核首个消费者：M1 用 signal、M2 用 protocol、M3 用 media。**zlm 模式下级联转发直接用 `startSendRtp`（含 SSRC 改写），仅 local 模式需要自研 `CascadeRtpForwarder`** |
| 投产主线 | 内核化不阻塞试点；试点可先在 v2.2.0 上进行 |

## 10. 待决策项

| 待定 | 默认建议 |
|---|---|
| 内核是否开放给第三方 | 小型系统不考虑；若将来开放，再补 API 兼容承诺与 `core.api` 隔离 |




