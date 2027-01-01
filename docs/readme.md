# Collab — 安装与配置

本文面向在本机部署 Collab Node、构建 Android 应用并完成配对的使用者。配置字段的完整契约仍以 [node-api.md](node-api.md) 为准。

## 组件概览

Collab 由三部分组成：Android 应用（Director 聊天、手机本地记忆、定时任务）、Go 编写的 `collab-node`（运行原生与 omp 子智能体 Worker、管理项目与技能、提供 MCP/Web 工具）以及可选的 `collab-relay`（内容不可见的公网中继，用于手机不在节点局域网时）。Android 与 Node 通过端到端密封的 WebSocket 通道通信。

```mermaid
flowchart LR
    App["Android App"]
    Relay["collab-relay<br/>(可选，内容不可见)"]
    Node["collab-node"]
    Native["原生 Workers"]
    Omp["omp Workers"]
    API["模型服务 API"]
    OmpBin["omp 可执行文件"]
    MCP["MCP 服务器"]
    Web["Web 搜索 / 抓取"]

    App <-->|"局域网 ws"| Node
    App <-->|"relay ws"| Relay
    Node -->|"出站控制连接"| Relay
    Node --> Native
    Node --> Omp
    Native --> API
    Omp --> OmpBin
    Node --> MCP
    Node --> Web
```

## 环境要求

- **Go**：`node/go.mod` 要求 `go 1.26.0` 或更新版本。
- **Android 构建**：JDK 17（`sourceCompatibility`/`targetCompatibility` 17，`jvmTarget` 17）与 Android SDK；`app/build.gradle.kts` 指定 `compileSdk = 35`、`minSdk = 26`、`targetSdk = 35`，`ndk { abiFilters += "arm64-v8a" }`，只打包 `arm64-v8a` ABI。
- **模拟器测试脚本** `scripts/emulator-test.sh`：使用 AVD `craft`、序列号 `emulator-5554`，以 `collab-emulator.service` 这个 user transient unit 启动无头模拟器（`-no-window -gpu host`），最多等待 300 秒开机；默认运行 `:app:connectedDebugAndroidTest`，退出时恢复 `font_scale`/`night_mode`/locale、拉取设备上的 `screenshots/` 到 `app/build/emulator/screenshots/` 并停止模拟器。脚本内置的环境变量默认值：
  - `JAVA_HOME` → `~/.local/share/craft-toolchain/jdk`
  - `ANDROID_HOME` → `~/.local/share/craft-toolchain/android-sdk`
  - `ANDROID_AVD_HOME` → `~/.config/.android/avd`

## 构建

```bash
make build          # 生成 bin/collab-node 与 bin/collab-relay
make test           # gofmt 检查、go vet、go test ./...
make smoke          # 假 provider 的 CLI/QR/smoke/重启测试
make emulator-test  # 无头模拟器上运行 Android instrumentation 测试
cd node && go test ./... && go vet ./...
```

Android Release APK：

```bash
./gradlew :app:assembleRelease
```

Gradle wrapper `gradlew` 在仓库根目录（不是 `app/`）。本机的 JDK/Android SDK 来自 `~/.local/share/craft-toolchain`（模拟器脚本已将 `JAVA_HOME`/`ANDROID_HOME` 指向那里），这只是一个示例，不是硬性要求；其他机器可通过环境变量自行指定。

## Node 配置（config.json）

- 配置文件位于 `<dataDir>/config.json`。`dataDir` 默认是 `$XDG_DATA_HOME/collab`，未设置时为 `~/.local/share/collab`；可用 `-dataDir DIR` 覆盖，且每次调用 `serve`/`qr` 都要传同样的值。
- 操作流程：**先启动一次 `serve` → 停止 Node → 离线编辑 `config.json` → 重新启动**。配置修改需要重启才能生效。
- Node 从不改写 `config.json`；只有全新 dataDir 的首次启动才会生成安全默认值（`nodeId`、主机名、`listen: 0.0.0.0:7443` 等）。如果已有 `devices.json` 或任务 JSONL 却缺少 `config.json`，启动会失败。

完整示例（字段与允许值以 [node-api.md 的「Files and config」](node-api.md#files-and-config) 为准；`providerKeys` 以明文保存在权限 `0600` 的 `config.json` 中，目录权限 `0700`）：

```json
{
  "version": 1,
  "nodeId": "stable-uuid",
  "nodeName": "studio-linux",
  "listen": "0.0.0.0:7443",
  "projects": [{"id": "default", "root": "/home/alice/Collab"}],
  "providerKeys": {"opencode-go": "fake-key-a", "kimi-code": "fake-key-b"},
  "omp": {"path": "omp", "model": "", "thinking": ""},
  "agents": {
    "builtin": {
      "small": {"model": "deepseek-v4.1-flash", "effort": "low"},
      "good": {"model": "deepseek-v4.1-flash", "effort": "high", "mcp": ["docs"]},
      "slow": {"model": "k3.1-pro", "effort": "max"}
    },
    "omp": {
      "small": {"model": "", "thinking": "low"},
      "good": {"model": "", "thinking": "high"},
      "slow": {"model": "", "thinking": "max"}
    }
  },
  "mcp": {
    "servers": [
      {
        "id": "docs",
        "type": "stdio",
        "command": "npx",
        "args": ["-y", "docs-mcp"],
        "env": {"DOCS_TOKEN": "${DOCS_TOKEN}"}
      },
      {
        "id": "remote",
        "type": "http",
        "url": "https://mcp.example/sse",
        "headers": {"Authorization": "Bearer ${MCP_TOKEN}"}
      }
    ]
  },
  "web": {
    "search": {"provider": "brave", "apiKey": "${BRAVE_API_KEY}", "endpoint": ""},
    "fetch": {"enabled": true}
  },
  "relay": {"url": "ws://relay.example:7444", "secret": "<32 bytes b64>"}
}
```

可选的 5 个块（字段、校验与限制详见 [node-api.md 的「Files and config」](node-api.md#files-and-config)）：

- `omp`：指定 omp 可执行文件路径（缺省 `omp`）以及全局默认模型与思考强度（`off`/`minimal`/`low`/`medium`/`high`/`xhigh`/`max`/`persistent`/`auto` 或空）。
- `agents`：按 `small`/`good`/`slow` 覆盖内置与 omp 档位的模型和思考强度；`builtin.<tier>.mcp` 可列出该档允许使用的 MCP 服务器 id（`omp.*.mcp` 会被拒绝）。
- `mcp`：定义 0–16 个 `stdio` 或 `http` 类型的 MCP 服务器，`${VAR}` 占位符在连接时从 Node 进程环境解析。
- `web`：启用原生 `web_search`（`brave`/`tavily`/`searxng`）与 `web_fetch`。
- `relay`：启用节点主动出站的中继控制连接，`url` 与 `secret` 均必填；缺省时节点仅局域网可达。

默认档位（可在 `agents` 中覆盖）：

| 档位 | builtin 默认模型 | 默认思考强度 | omp 角色 |
| --- | --- | --- | --- |
| small | deepseek-v4.1-flash | low | smol |
| good | deepseek-v4.1-flash | high | task |
| slow | k3.1-pro | max | slow |

档位建议（与 App 中 Director 的委派提示一致）：`good` 是几乎所有任务的默认（实现、调试、重构、多文件改动、测试与文档，以及常规阅读与探索）；`small` 只用于简单单步的机械或查询类子任务；`slow` 只用于架构、设计、方案或 diff 评审以及真正复杂的分析——不要用于常规阅读或实现。

## 运行与配对

1. 启动 Node：`./bin/collab-node serve`（使用了 `-dataDir` 时传相同参数）。
2. 生成配对码：`./bin/collab-node qr`。它会打印一个一次性 v2 二维码及其 LAN/relay 端点，配对码有效期为 5 分钟（只以哈希形式写入 `pairing.json`）；Node 运行或停止时都可以执行；重新执行 `qr` 会使旧码失效。
3. 在 Android 应用的「能力」页面扫描二维码完成配对（同一局域网直连，或经由已配置的 relay）；多个节点匹配同一任务时 App 会让你选择节点。

仓库内没有 systemd 单元文件。当前部署约定是把 `bin/collab-node` 放到 `~/.local/share/collab/bin/collab-node`，作为用户级单元 `collab-node.service` 运行；更新后用 `systemctl --user restart collab-node.service` 重启并检查 `/healthz`。

可选中继（手机不在节点局域网时）：

```bash
./bin/collab-relay -listen ADDR -secret-file PATH
```

`-listen` 默认 `0.0.0.0:7444`；`-secret-file` 必填，需为仅当前用户可读的普通文件，内容为恰好 32 字节密钥的标准 base64。中继内容不可见、不落盘、不解析密封帧；公网只需开放这一个入站 TCP 端口（默认 7444），节点只主动出站连接。

健康检查：`curl http://127.0.0.1:7443/healthz` 返回 `{"status":"ok","version":"..."}`（端口随 `listen` 配置变化）。LAN 监听器只提供 `/healthz` 与密封 WebSocket（`GET /n/<nodeId>`），明文 `/v1/*` 及其它路径按设计返回 404。

## Android 配置

- **模型服务登录**：「设置 → 大模型」。内置两个 Director 服务商：Kimi Code（`kimi-code`）与 OpenCode Go（`opencode-go`）。API 密钥仅加密保存在手机本地，页面显示「已登录/未登录」，可测试连接；App 不会向 Node 发送密钥，也拿不到 Node 的密钥。
- **Director 设置**：「设置 → 智能体 → 聊天」。可配置当前模型（目录中含 Kimi K3.1 Pro、Kimi K3.2 Flash、DeepSeek V4.1 Flash；默认 Kimi Code / Kimi K3.1 Pro）、思考强度（`low`/`high`/`max`）和上下文阈值（10–95，默认 50；达到阈值百分比时压缩较早上下文）。内置系统提示词只读。子智能体执行器（内置或 omp）在「设置 → 智能体 → 子智能体」中选择：点开某个执行器卡片进入其 `small`/`good`/`slow` 列表，点「使用此智能体」即为全部三档统一采用该执行器；各档的模型/强度以节点 `config.json` 为准，App 侧只读。
- **定时任务智能体**：「设置 → 智能体」页共有三张卡片：聊天（Director）、子智能体、定时任务智能体。定时任务智能体页面可配置模型与思考强度（默认 OpenCode Go / DeepSeek V4.1 Flash，强度 `low`；所选服务商未保存密钥时回退到另一已配置服务商的 flash 模型，强度 `low`），并只读查看通用定时任务与记忆整理两套系统提示词及实际工具定义。通用定时任务在独立的有界只读工具循环中运行（项目只读、子智能体列表、记忆只读、Web 搜索/抓取），不会进入 Director 的聊天时间线、上下文存储或触发队列。记忆抽取在上下文压缩后也使用同一 `MaintenanceModelResolver` 路由（不再使用 Director 主模型）。
- **记忆**：「设置 → 记忆」。记忆为手机本地数据，存放于 SQLCipher 加密的 Room 数据库，使用 FTS 索引搜索，分为全局与按项目两种作用域；界面可查看与删除条目。一次成功的 Director 上下文压缩后会在后台自动抽取记忆（使用定时任务智能体模型路由；记忆整理——包括内置定时整理与手动 `memory consolidate`——与压缩后的记忆抽取共用同一把 `MemoryConsolidationAgent.gate` 互斥锁串行执行，通用只读定时任务不占用该锁）；记忆整理由独立智能体完成：通过单个按作用域限定的 `memory` 工具（`list`/`search`/`merge`/`write`/`forget`）逐次原子写入数据库，不做整表替换，报告计数来自实际执行的工具结果。聊天里的 `memory` 工具 `action="consolidate"` 委托给同一整理智能体；另有内置每日定时任务「整理记忆」（id `builtin-memory-consolidate`，本地时间 03:30，默认开启，卡片说明固定为中文、不可编辑提示词、不可删除，仅可切换启用或修改时间）。
- **定时任务**：「任务」页的「定时」分段。通用定时任务通过聊天里的 `schedule` 工具（`add`/`list`/`get`/`update`/`cancel`）创建、更新或取消（间隔 ≥15 分钟或每日 HH:MM）；到期任务由独立定时任务智能体串行执行至完成，并记录 `lastStatus` 与 `lastReport`（启动时把上次中断的 `running` 行标记为 `error` 状态并附中断报告，不存在单独的 `interrupted` 状态）。后台使用带 `NetworkType.CONNECTED` 约束的 `collab-bg-completion-v2` 周期任务（8 分钟超时，并取消旧的 `collab-bg-completion`）。内置的「整理记忆」会带内置标记，仅允许修改启用状态与时间，不能取消。
- **Release 签名**：签名配置在仓库外的 `~/.local/share/collab/signing.properties`（也可用环境变量 `COLLAB_SIGNING_PROPERTIES` 指定其他路径），包含 `storeFile`、`storePassword`、`keyAlias`、`keyPassword` 四个键；`storeFile` 为相对路径时相对于该 properties 文件所在目录解析。不要提交或打印真实密码。
- **安装 Release APK**：先 `./gradlew :app:assembleRelease`，再执行 `adb install -r app/build/outputs/apk/release/app-release.apk`。
- **数据库与升级**：Room 版本 9（`MIGRATION_8_9` 为 `timeline_messages` 添加 `replyMetrics`），数据库 `collab.db` 使用 SQLCipher 加密。每次表结构版本升级都提供显式 SQL `Migration`（如 `MIGRATION_8_9`），不使用破坏性回退；缺少迁移路径时 Room 会拒绝打开数据库，而不是清空或重建本地数据。

## 安全说明

传输使用端到端 AES-256-GCM 密封 WebSocket 通道（不使用 TLS），经私有局域网或运营者自建的内容不可见中继；明文 `/v1` HTTP 已移除。保持局域网监听私有；如需暴露中继，只发布一个入站 TCP 端口（默认 7444），节点只主动出站连接。Provider 密钥、`channel.json`、`relay.secret`、任务 JSONL、设备令牌哈希、`omp-sessions/` 与备份均属敏感数据；密钥会从错误/日志中脱敏，且不会进入 bash 和 omp 子进程环境，Android 永远不会收到 Node 密钥。文件工具使用 Go `os.Root` 做路径约束；**bash 不做沙箱**，以 Node 运行用户身份执行；omp Workers 继承桌面 omp 的审批配置（默认 `yolo`，以桌面用户身份无沙箱执行；`--no-ui` 会拒绝无人作答的审批）。

## 文档索引

- [node-api.md](node-api.md) — 精确的配置/CLI/路由/DTO/恢复契约。
- [channel-relay.md](channel-relay.md) — 密封通道与中继协议、QR v2、限制、关闭码。
- [omp-executor.md](omp-executor.md) — omp Worker 启动、RPC 事件映射、恢复、安全。
- [architecture.md](architecture.md) — 组件、职责归属、Android 边界、安全限制。
- [node-agent-loop.md](node-agent-loop.md) — Node Worker 生命周期、技能/MCP、todo/重试、上下文/压缩、JSONL 恢复、已知限制。
- [node-agent-tools.md](node-agent-tools.md) — 原生工具、provider 重试/失败分类、web 配置、压缩预算、统计/价格、视觉目录。
- [director-agent-context.md](director-agent-context.md) — Android Director 提示词、上下文存储、压缩、恢复、已知限制。
- [AGENTS.md](../AGENTS.md) — 贡献者规则与命令。
