# vlx-profiler 用户操作手册

[English](user-manual.md) | 简体中文

- Created: 2026-12-27 18:15

- Updated: 2026-12-31 15:52

- 适用版本：`vlx-profiler` 1.0.0

---

## 目录

1. [架构概览](#1-架构概览)
2. [安装与源码构建](#2-安装与源码构建)
3. [启动分析服务与浏览器界面](#3-启动分析服务与浏览器界面)
4. [JVM 启动期挂载（`-agentpath` 与 `-javaagent`）](#4-jvm-启动期挂载-agentpath-与--javaagent)
5. [动态附加到运行中的 JVM（本机、SSH、Docker、Podman、Kubernetes）](#5-动态附加到运行中的-jvm本机sshdockerpodmankubernetes)
6. [实时会话与 MBean 浏览器](#6-实时会话与-mbean-浏览器)
7. [CPU 分析：采样、插桩、Call Tracer 与复杂度分析](#7-cpu-分析采样插桩call-tracer-与复杂度分析)
8. [内存与堆分析（Heap Walker、标记堆、Inspections 与外部格式导入）](#8-内存与堆分析heap-walker标记堆inspections-与外部格式导入)
9. [线程、虚拟线程、锁、GC 与异常](#9-线程虚拟线程锁gc-与异常)
10. [中间件探针、自定义探针与请求追踪](#10-中间件探针自定义探针与请求追踪)
11. [自动化触发器](#11-自动化触发器)
12. [CLI 命令参考、自动诊断、快照对比与脚本化导出](#12-cli-命令参考自动诊断快照对比与脚本化导出)
13. [CI 性能回归门禁（Maven 与 Gradle）](#13-ci-性能回归门禁maven-与-gradle)
14. [IDE 插件（IntelliJ IDEA 与 VS Code）及 MCP 服务](#14-ide-插件intellij-idea-与-vs-code及-mcp-服务)
15. [安全实践、采集上限与常见问题排错](#15-安全实践采集上限与常见问题排错)

---

## 1. 架构概览

`vlx-profiler` 将低开销的进程内数据采集与重型离线/在线分析彻底解耦：

- **原生 JVMTI 代理（`libvlxagent.dylib` / `libvlxagent.so` / `vlxagent.dll`）**：运行在被测 JVM 进程内，负责 CPU 采样（POSIX 信号或 JVMTI）、内存分配采样、锁竞争采集、线程状态轮询、GC 停顿采集、遥测采样、流式落盘抓堆、触发器执行、`.vlxsnap` 快照落盘以及实时通道推送。
- **Java 代理（`vlx-agent.jar`）**：可选配套 `-javaagent`，在需要使用中间件探针、字节码插桩模式（`mode=instrument`）、Call Tracer、复杂度分析、请求追踪（`trace=true` / `asynctrace=...`）、方法调用触发器以及实时 MBean 查询时一同挂载。
- **分析服务与 Web 界面（`vlx-server.jar` + `vlx-web/dist`）**：通过 HTTP + WebSocket（默认 `http://127.0.0.1:19870`）承载在线实时会话与离线 `.vlxsnap` 快照，执行并行支配树与堆图分析，并支持通过 `--mcp` 启动 Model Context Protocol 服务。
- **命令行工具（`vprof` / `vlx-cli.jar`）**：面向无界面终端与 CI 流水线，支持快照查看、`vprof diagnose` 自动诊断、双快照/多快照对比、CSV/XML/HTML/SVG/OTLP 导出、HPROF/PHD/JFR 格式转换以及本机/远程/容器/Kubernetes 动态附加。
- **CI 与 IDE 生态集成**：提供 Maven（`vlx-maven-plugin`）与 Gradle（`vlx-gradle-plugin`）性能回归门禁插件，以及 IntelliJ IDEA（`vlx-idea-plugin`）与 VS Code（`vlx-vscode-plugin`）插件。

---

## 2. 安装与源码构建

### 2.1 使用预编译发布包

从 [GitHub Releases](https://github.com/vlinx-io/VlxProfiler/releases) 下载对应平台压缩包并解压：

```bash
tar -xzf vlx-profiler-1.0.0-macos-arm64.tar.gz
cd vlx-profiler-1.0.0-macos-arm64
```

校验可用性：

```bash
./vprof --help
java -jar ./vlx-server.jar --help
```

`vlx-server.jar` 会自动识别同级目录下的 `web/` 前端静态资源目录。

### 2.2 从源码构建

环境要求：

- **JDK 21**（用于编译和运行分析服务、引擎与 CLI；被测目标 JVM 支持 JDK 11+）
- **CMake 3.20+** 与 **C++17 编译器**（macOS 使用 Clang，Linux 使用 GCC/Clang，Windows 使用 MSVC 2022）
- **Node 20+** 与 **pnpm 10.16+**（`vlx-web/pnpm-workspace.yaml` 依赖 10.16 引入的 `allowBuilds`）

构建命令：

```bash
./build.sh          # 全量构建 native agent、全部 Java 模块与 Web 前端
./build.sh native   # 仅构建 C++ 原生 agent
./build.sh java     # 仅构建 Java 模块并输出 JAR 与 vprof 启动脚本至 dist/
./build.sh web      # 仅构建 React + TypeScript 前端至 vlx-web/dist/
./build.sh ide      # 构建 IntelliJ IDEA 与 VS Code 两套插件
./build.sh idea     # 仅构建 IntelliJ 插件 ZIP 至 dist/vlx-idea-plugin-1.0.0.zip
./build.sh vscode   # 仅编译 VS Code 扩展至 vlx-vscode-plugin/out/
```

Windows 平台可在 Cygwin、MSYS2 或 Git Bash 下执行 `./build.sh`（需安装 Visual Studio 2022「使用 C++ 的桌面开发」工作负载），细节见 [docs/windows-build.md](windows-build.md)。

运行全量 Java 单元测试：

```bash
mvn test
```

---

## 3. 启动分析服务与浏览器界面

### 3.1 服务端启动参数

```bash
java -jar ./dist/vlx-server.jar
```

默认仅绑定 IPv4 本地回环地址：

- **HTTP + WebSocket 界面与接口**：`http://127.0.0.1:19870`
- **agent 实时数据通道**：`127.0.0.1:19871`

常用启动参数：

| 参数 | 默认值 | 说明 |
|---|---|---|
| `--host <ip>` | `127.0.0.1` | HTTP/WebSocket 绑定地址（仅 IPv4；仅在确需跨机访问时改为 `0.0.0.0`） |
| `--port <num>` | `19870` | HTTP/WebSocket 监听端口 |
| `--agent-host <ip>` | `127.0.0.1` | 实时 agent 通道监听地址（默认锁定回环以保护控制面安全） |
| `--agent-port <num>` | `19871` | 实时 agent 数据接收端口 |
| `--agent-token <token>` | 自动生成 | 自定义握手令牌；默认随机生成并写入 `0600`（POSIX）或仅属主 ACL（Windows）文件并在启动日志中打印路径 |
| `--no-agent-channel` | 关闭 | 禁用实时 agent 通道（仅作离线快照分析服务） |
| `--open <path>` | 无 | 启动时自动加载指定的 `.vlxsnap` 快照文件 |
| `--no-browser` | 否 | 启动时不自动拉起系统浏览器 |
| `--exit-on-stdin-eof` | 否 | 当标准输入关闭时优雅收尾退出（便于脚本与 IDE 插件在 Windows 等平台托管进程） |
| `--debug` | 否 | 开启调试级别日志 |
| `--mcp` | 否 | 以 stdio JSON-RPC 模式启动 MCP 服务端，不监听 HTTP（详见 [docs/mcp.md](mcp.md)） |

日志环境变量：

- `VLX_LOG_LEVEL`：`DEBUG`、`INFO`（默认）、`WARN`、`ERROR` 或 `OFF`。
- `VLX_LOG_FILE`：可选日志文件路径，使用与控制台一致的时间戳与请求编号格式追加写入。

### 3.2 Web 界面页面与路由地图

所有分析视图均拥有独立 URL，支持地址栏直达、刷新还原、收藏与浏览器前进/后退：

| 功能区 | 路由路径 | 说明 |
|---|---|---|
| 会话列表 | `/` | 管理离线快照、上传 `.vlxsnap` 文件、查看并进入实时会话 |
| 会话总览 | `/s/:id` | 关键指标汇总、录制元信息与各视图快捷入口 |
| 实时控制台 | `/s/:id/live` | 在线启停采集类别、实时遥测曲线、抓堆、打书签、保存快照 |
| MBean 浏览器 | `/s/:id/mbeans` | 按域分组的 MBean 树、属性查看/修改、操作调用（仅在线会话显示） |
| 遥测曲线 | `/s/:id/telemetry` | 堆、非堆、GC、线程、类加载与 CPU 负载时序图 |
| CPU 视图 | `/s/:id/cpu/tree`、`/s/:id/cpu/hotspots`、`/s/:id/cpu/flame`、`/s/:id/cpu/graph`、`/s/:id/cpu/outliers`、`/s/:id/cpu/filters` | 调用树、热点方法、Canvas 火焰图、调用图、离群点检测、方法过滤器 |
| Call Tracer | `/s/:id/cpu/call-tracer`、`/s/:id/cpu/call-tracer/settings` | 逐次方法进入/退出有序时间线与采集开关设置 |
| 复杂度分析 | `/s/:id/cpu/complexity`、`/s/:id/cpu/complexity/configs/new` | 输入规模-墙钟耗时散点图与经验曲线拟合 |
| 插桩统计 | `/s/:id/instrument` | `mode=instrument` 精确调用次数与耗时表 |
| 内存分配 | `/s/:id/memory/tree`、`/s/:id/memory/hotspots` | 按调用栈归因的分配调用树与分配热点 |
| 堆分析 | `/s/:id/heap/classes`、`/s/:id/heap/dominators`、`/s/:id/heap/walker`、`/s/:id/heap/leaks`、`/s/:id/inspections`、`/s/:id/heap/objects/:oid` | 类直方图、支配树、Heap Walker 步骤链、泄漏嫌疑、堆 Inspections、单对象详情 |
| 线程与锁 | `/s/:id/threads`、`/s/:id/threads/dumps`、`/s/:id/monitors` | 线程状态时间线、线程转储与差异对比、锁竞争统计与死锁图 |
| 探针与追踪 | `/s/:id/probes`、`/s/:id/probes/grpc`、`/s/:id/probes/class-loading`、`/s/:id/trace` | 中间件探针、gRPC 与类加载明细、跨线程/跨进程请求追踪 |
| GC 与异常 | `/s/:id/gc`、`/s/:id/exceptions` | 逐次 GC 停顿明细与异常抛出点聚合 |
| 快照对比 | `/compare`、`/compare/objects`、`/compare/hotspots`、`/compare/alloc-hotspots`、`/compare/tree`、`/compare/alloc-tree`、`/compare/probe-hotspots`、`/compare/probe-tree`、`/compare/telemetry` | 两份快照对比（遥测对比支持 3 份及以上趋势对比） |

---

## 4. JVM 启动期挂载（`-agentpath` 与 `-javaagent`）

启动期挂载拥有完整的 JVMTI 能力集合（包含锁持有者查询、完整异常事件与启动阶段类插桩）。

### 4.1 基础挂载示例

```bash
# macOS: libvlxagent.dylib | Linux: libvlxagent.so | Windows: vlxagent.dll
java -agentpath:/path/to/dist/libvlxagent.dylib=cpu=true,alloc=true,locks=true,telemetry=true,heap=true,output=./app.vlxsnap \
     -jar your-app.jar
```

需要中间件探针、插桩模式、Call Tracer、复杂度分析、请求追踪或在线 MBean 时，同时挂载 Java agent：

```bash
java -agentpath:/path/to/dist/libvlxagent.dylib=cpu=true,alloc=true,telemetry=true,output=./app.vlxsnap \
     -javaagent:/path/to/dist/vlx-agent.jar=probes=jdbc:http:redis \
     -jar your-app.jar
```

### 4.2 原生 agent 完整参数参考（`-agentpath:...=<k=v,...>`）

各参数以逗号分隔；布尔值支持 `true`/`1`/`yes`/`on` 与 `false`/`0`/`no`/`off`；时长单位支持 `ns`、`us`、`ms`、`s`、`m`、`h`；大小单位支持 `k`/`kb`、`m`/`mb`、`g`/`gb`。

| 参数 | 默认值 | 说明 |
|---|---|---|
| `output` / `snapshot` | 无 | 输出 `.vlxsnap` 快照路径（未设置 `server=` 且无 `saveSnapshot` 触发器时必填） |
| `server` / `host` | 无 | 实时分析服务地址（支持 `主机:端口` 或主机名配合 `port=`） |
| `port` | `19871` | 实时分析服务端口 |
| `token` | 无 | 握手令牌；推荐使用 `token=@/path/to/token-file` 从受保护文件读取，避免在 `ps` 中暴露 |
| `mode` | `sample` | CPU 采集模式：`sample`（默认采样）或 `instrument`（插桩） |
| `instrfilter` | 无 | 插桩过滤规则（如 `profiled:com.example;compact:org.springframework`），仅与 `mode=instrument` 同用 |
| `sampler` | Linux/macOS 为 `signal`，Windows 为 `jvmti` | CPU 采样器实现：`signal`（`async`）或 `jvmti` |
| `cpu` | `true` | 开启 CPU 采样 |
| `interval` | `10ms` | CPU 采样周期（下限 `0.1ms`） |
| `maxdepth` | `128`（signal）/ `256`（jvmti） | 最大栈深（上限 `2048`） |
| `alloc` | `false` | 开启 JVMTI 采样式对象分配记录 |
| `allocinterval` | `512k` | 分配采样字节间隔 |
| `locks` / `monitors` | `false` | 开启锁竞争（blocked/waited）事件记录 |
| `monitorowner` | `false` | 记录锁竞争事件时解析锁持有者线程 |
| `threadstates` | `true` | 开启线程状态时间线轮询 |
| `threadstateinterval` | `100ms` | 线程状态轮询周期（下限 `1ms`，`0` 为关闭） |
| `telemetry` | `true` | 开启 JVM 遥测时序采样 |
| `telemetryinterval` | `1s` | 遥测采样周期 |
| `heap` | `false` | 进程退出或 `duration` 到期时抓全量堆快照 |
| `heap.primitives` | `false` | 抓堆时同步采集数组长度、字符串哈希/采样与集合大小（供 Inspections 使用） |
| `probes` | `true` | 开启 native 侧对 `vlx-agent.jar` 上报探针事件的记录 |
| `probestack` | `32` | 每条探针事件采集的调用栈深度（`0` 或 `off` 关闭取栈以降低开销） |
| `exceptions` | `false` | 开启异常抛出点聚合记录 |
| `maxexceptionspersecond` | `10000` | 异常回调每秒限流上限（`0` 不限） |
| `maxexceptionsites` | `4096` | 最多保留的异常抛出点数（`0` 不限） |
| `vthreadmount` | `false` | 跟踪虚拟线程挂载/卸载时长，并将挂载态 CPU 样本归属至对应虚拟线程 |
| `maxevents` | `10000000` | 事件表总条数上限（`0` 不限），超限后按时间窗丢弃最旧数据 |
| `maxeventbytes` | `256m` | 事件表内存占用上限（`0` 不限） |
| `maxvthreads` | `100000` | 虚拟线程单独登记上限（`0` 不限），超出后合并至单一聚合桶 |
| `duration` | `0`（直到退出） | 定长采集时间（如 `60s`、`5m`），到期后落盘快照 |
| `delay` | `0` | JVM 初始化后延迟开始采集的时间 |
| `buffer` | `4m` | 内部事件缓冲区大小（下限 `1m`） |
| `mbeanreadonly` / `mbeanro` | `false` | 实时会话中禁止修改 MBean 属性或调用操作（仅保留只读） |
| `triggers` | 无 | YAML 触发器配置文件路径 |
| `trigger` | 无 | 内联触发器定义（可重复，字段用 `;` 分隔，动作用 `\|` 分隔） |
| `log` | `info` | native agent 日志级别（`debug`、`info`、`warn`、`error`、`off`） |

### 4.3 Java agent 参数参考（`-javaagent:vlx-agent.jar=<k=v,...>`）

| 参数 | 默认值 | 说明 |
|---|---|---|
| `probes` | 全部 13 类默认探针 | 冒号分隔的探针白名单，如 `probes=jdbc:http:redis:files` |
| `normalize` | `true` | 归一化 SQL 字面量（`?`）、URL ID（`{}`）、Redis 键段（`{}`）及文件路径 |
| `probefile` | 无 | YAML 自定义探针配置文件路径 |
| `probe` | 无 | 内联自定义探针定义 |
| `annotations` | 无 | 扫描 `@Probe` 注解的包名前缀 |
| `maxprobeclasses` | `4096` | 探针模式允许变换的最大类数上限 |
| `classloading` | `false` | 开启类加载耗时与加载器委派探针 |
| `classloadingcapacity` | `10000` | 类加载明细事件保留上限 |
| `classloadingprefix` | 空 | 类加载明细可选类名前缀过滤 |
| `trace` | `false` | 开启跨进程请求追踪（读写 W3C `traceparent` 请求头） |
| `traceinject` | 开启（`trace=true` 时） | 设为 `off` 可禁用 OkHttp / `java.net.http` 的调用点请求包装 |
| `asynctrace` | `off` | 跨线程异步上下文传播模式（`off`、`callsite`、`all`，详见 [docs/request-tracing.md](request-tracing.md)） |
| `log` | `info` | Java agent 日志级别 |

---

## 5. 动态附加到运行中的 JVM（本机、SSH、Docker、Podman、Kubernetes）

`vprof attach` 可直接挂到正在运行的 JVM（可选同时加载 `vlx-agent.jar`），**目标主机、容器或 Pod 均无需预装任何文件或工具**。

### 5.1 本机附加

```bash
# 采录 30 秒 CPU + 分配 + 堆快照，默认输出 ./vlx-12345.vlxsnap
./dist/vprof attach 12345 --duration 30s --alloc --heap

# 以实时会话接入正在运行的 vlx-server
./dist/vprof attach 12345 --server 127.0.0.1:19871 --token-file /path/to/agent-token.txt

# 同时加载 native 与 Java agent（注意 --option 与 --java-option 严格区分）
./dist/vprof attach 12345 \
  --duration 30s \
  --option probes=true \
  --java-agent ./dist/vlx-agent.jar \
  --java-option probes=jdbc:http:grpc:grpcclient \
  --java-option trace=true
```

### 5.2 SSH 远程主机附加（`--host`）

```bash
# 在远程 Linux 主机采录 2 分钟并将快照拉回本机
./dist/vprof attach 1234 --host deploy@app-box --duration 2m --pull ./app.vlxsnap

# 远程实时会话（CLI 自动建立 ssh -R 反向隧道）
./dist/vprof attach 1234 --host deploy@app-box \
  --server 127.0.0.1:19871 \
  --token-file /path/to/agent-token.txt
```

### 5.3 Docker 与 Podman 容器附加（`--docker` / `--podman`）

请始终传入**容器内部 PID**（例如通过 `docker exec web-1 jps` 获取），不要传宿主机 PID：

```bash
# Docker 离线采录并拉回快照
./dist/vprof attach 1 --docker web-1 --duration 30s --alloc --pull ./web.vlxsnap

# Docker 实时会话（通过 docker exec -i 回环转发，无需暴露容器端口）
./dist/vprof attach 1 --docker web-1 \
  --server 127.0.0.1:19871 \
  --token-file /path/to/agent-token.txt

# Podman（离线支持 Podman 3+；实时转发已在 Podman 4+ 实测验证）
./dist/vprof attach 1 --podman web-1 --duration 30s --pull ./web.vlxsnap
```

### 5.4 Kubernetes Pod 附加（`--pod`）

需要具备 `pods/exec` 权限的 `kubectl` 访问能力；即使目标容器未安装 `tar`，也会自动回退到基于 `kubectl exec` 的二进制标准输入/输出传输：

```bash
# 指定命名空间与容器名离线采录
./dist/vprof attach 1 --pod orders-7f9 --namespace prod --container app \
  --duration 30s --pull ./orders.vlxsnap

# Kubernetes 实时会话（通过 kubectl exec -i 回环转发）
./dist/vprof attach 1 --pod orders-7f9 --namespace prod --container app \
  --server 127.0.0.1:19871 \
  --token-file /path/to/agent-token.txt
```

退出 `vprof attach`（Ctrl+C 或关闭 stdin）会自动关闭转发并清理临时助手，业务 JVM 继续无感运行。请确保容器内存限额预留约 15% 以上余量（超过 85% 时附加失败会给出明确内存提示）。详见 [docs/kubernetes.md](kubernetes.md)。

### 5.5 持续采集、触发器控制与免 agent 抓堆

```bash
# 持续采录直至目标 JVM 退出
./dist/vprof enable 12345 --alloc --output ./continuous.vlxsnap

# 查看或触发已挂载 JVM 上的触发器/快照保存
./dist/vprof control 12345 list
./dist/vprof control 12345 save ./now.vlxsnap

# 不加载分析 agent 直接导出 HPROF 堆转储
./dist/vprof dump 12345 -o ./heap.hprof
```

---

## 6. 实时会话与 MBean 浏览器

1. 启动分析服务：
   ```bash
   java -jar ./dist/vlx-server.jar
   ```
   复制启动日志打印的 `Agent token file` 路径。
2. 启动或附加目标 JVM 并指向分析服务：
   ```bash
   java -agentpath:./dist/libvlxagent.dylib=cpu=true,alloc=true,locks=true,server=127.0.0.1:19871,token=@<令牌文件路径> \
        -javaagent:./dist/vlx-agent.jar \
        -jar your-app.jar
   ```
3. 浏览器打开 `http://127.0.0.1:19870`，点击 **Live Session** 进入 `/s/:id/live`：
   - 实时开关各采集类别（受 JVMTI 机制限制，仅启动时已启用的类别支持在线开关）；
   - 实时观察遥测曲线与有界队列丢弃计数（非阻塞发送队列确保分析通道绝不拖慢业务线程）；
   - 一键触发即时抓堆、线程转储、打书签，或将当前在线数据存成永久 `.vlxsnap` 快照。
4. 切换到 `/s/:id/mbeans` 可按域浏览 MBean、查看和修改可写属性、调用基本类型/字符串入参的操作（全走既有 agent 通道，不新开 JMX 端口）；生产环境只想观测不许改动时传入 `mbeanreadonly=true`。

即使被测 JVM 断开或崩溃，在线会话仍保留在服务端，崩溃前采到的全部数据均可继续排查并保存为快照。

---

## 7. CPU 分析：采样、插桩、Call Tracer 与复杂度分析

### 7.1 采样模式（默认）

- **Linux / macOS**：默认 `sampler=signal`（`SIGPROF` + `AsyncGetCallTrace`），外包崩溃跳转保护（`setjmp`/`longjmp` + macOS Mach 异常守卫），并通过静态二进制扫描守卫信号路径零分配（详见 [docs/zero-allocation-audit.md](zero-allocation-audit.md)）。
- **Windows**：默认 `sampler=jvmti`（基于安全点，界面采样质量栏会明确标出安全点偏差提示）。
- **采样质量栏与伪帧**：所有 CPU 视图顶部展示实际采样覆盖率与回溯失败分类。栈回溯失败不会悄悄消失，而是显式记为 `vlx.Unwind.<原因>` 伪帧（如 `vlx.Unwind.unknownJavaState`、`vlx.Unwind.gcActive`、`vlx.Unwind.safepoint`）。
- **视图集合**：调用树（`/s/:id/cpu/tree`）、热点方法（`/s/:id/cpu/hotspots`）、Web Worker + Canvas 火焰图（`/s/:id/cpu/flame`）、调用图（`/s/:id/cpu/graph`）、离群点检测（`/s/:id/cpu/outliers`）以及与 JProfiler 语义一致的方法过滤器（`/s/:id/cpu/filters`，`profiled` / `compact` / `ignored`）。

### 7.2 插桩模式（`mode=instrument`）

需要精确调用次数或亚毫秒级方法耗时时开启插桩（务必配合 `instrfilter=` 将范围收窄到业务包）：

```bash
java -agentpath:./dist/libvlxagent.dylib=mode=instrument,instrfilter='profiled:com.example;compact:org.springframework',output=./instr.vlxsnap \
     -javaagent:./dist/vlx-agent.jar \
     -jar your-app.jar
```

查看精确统计并自动识别高开销的琐碎热点类：

```bash
./dist/vprof instrument ./instr.vlxsnap -n 20
./dist/vprof instrument ./instr.vlxsnap --tune
```

详见 [docs/instrument-mode.md](instrument-mode.md)。

### 7.3 Call Tracer（逐次调用追踪）

按实际先后顺序记录受插桩范围约束的每一次方法进入、正常退出与异常退出（支持递归与重载），独立启停、清空、后端分页筛选与有界保留。

- **Web 入口**：`/s/:id/cpu/call-tracer` 与 `/s/:id/cpu/call-tracer/settings`
- **CLI 入口**：`vprof call-tracer <快照>`（支持过滤与 JSON 导出）
- **详细文档**：[docs/call-tracer.md](call-tracer.md)

### 7.4 复杂度分析（Complexity Analysis）

为指定方法配置入参规模 `n` 提取规则（数值参数、数组/字符串长度、集合规模或表达式），逐次配对墙钟耗时，由后端分桶并拟合 `O(1)`、`O(log n)`、`O(n)`、`O(n log n)`、`O(n^2)`、`O(n^3)` 经验模型，给出 R²、误差指标与样本充分性提示。

- **Web 入口**：`/s/:id/cpu/complexity` 与 `/s/:id/cpu/complexity/configs/new`
- **CLI 入口**：`vprof complexity <快照> --json`
- **详细文档**：[docs/complexity.md](complexity.md)

---

## 8. 内存与堆分析（Heap Walker、标记堆、Inspections 与外部格式导入）

### 8.1 分配采样与流式堆快照

```bash
java -agentpath:./dist/libvlxagent.dylib=alloc=true,allocinterval=512k,heap=true,heap.primitives=true,output=./mem.vlxsnap \
     -jar your-app.jar
```

- `heap=true` 通过磁盘外归并排序流式落盘引用边（默认原生内存上限 `64 MB`，可通过 `VLX_HEAP_SPILL_BUDGET` 调整），避免抓大堆时把业务 JVM 撑爆 OOM。
- `heap.primitives=true` 同步采集数组长度、字符串哈希/采样与集合大小，供重复字符串、空集合、稀疏数组 Inspections 使用。
- **并行支配树**：按核数并行计算并与单线程结果逐位一致（详见 [docs/engine-parallelism.md](engine-parallelism.md)）。超大堆可先用 `vprof analyze ./mem.vlxsnap` 预计算并落盘缓存索引。

### 8.2 Heap Walker 与选择步骤链（`/s/:id/heap/walker`）

从类直方图（`/s/:id/heap/classes`）、支配树（`/s/:id/heap/dominators`）、Inspections（`/s/:id/inspections`）或泄漏嫌疑（`/s/:id/heap/leaks`）出发，在当前对象集上逐层筛选与回退：

- 支持选择实例、选中所属类、所有被保留对象、集合元素、指定类加载器加载的全部实例，或**标记之后新增的对象**；
- 支持合并出向引用、合并入向引用、合并支配引用与 GC Root 路径；
- 整条步骤链持久化在 `?steps=` URL 参数中，刷新不丢、可直接分享给同事复现排查路径。

### 8.3 标记堆（Mark Heap：定位区间新增对象）

配合 `markHeap` 与 `unmarkHeap` 触发器动作，精确定位两点之间净新增的存活对象：

```bash
java -agentpath:./dist/libvlxagent.dylib=\
'trigger=name=mark;on=methodCall;method=com.example.BatchJob.start;do=markHeap',\
'trigger=name=capture;on=methodCall;method=com.example.BatchJob.finish;do=heapDump|saveSnapshot(./batch-new.vlxsnap)' \
     -javaagent:./dist/vlx-agent.jar -jar your-app.jar
```

打开 `./batch-new.vlxsnap` 后，在 Heap Walker 起点中选择 **Objects Allocated After Mark** 即可只看区间内新增对象。

### 8.4 堆 Inspections（`/s/:id/inspections`）

内置 8 类堆诊断检查：重复字符串（需 `heap.primitives=true`）、空集合（需 `heap.primitives=true`）、稀疏数组与超大数组、`ThreadLocal` 持有对象、弱/软引用可达对象、重复不可变对象、未回收类加载器及按加载器分组。

### 8.5 导入已有 HPROF、OpenJ9 PHD 与 JFR 文件

将现网已有的标准转储文件一键转为 `.vlxsnap`，直接复用完整 Web 界面、CLI、快照对比与 `vprof diagnose`：

```bash
./dist/vprof convert ./heap.hprof -o ./heap.vlxsnap
./dist/vprof convert ./heap.phd -o ./openj9-heap.vlxsnap
./dist/vprof convert ./recording.jfr -o ./jfr.vlxsnap
```

更多转换选项（`--oop-size`、`--no-class-refs`、`--no-orphan-roots`、`--sample-period-ms`）见 [docs/hprof-import.md](hprof-import.md)。

---

## 9. 线程、虚拟线程、锁、GC 与异常

- **线程时间线与线程转储**（`/s/:id/threads`、`/s/:id/threads/dumps`）：展示每条线程的 `Runnable`、`Waiting`、`Blocked`、`Net I/O`、`File I/O`、`Inactive` 彩色时间轴；支持同栈线程自动分组与两份线程转储对比。
- **虚拟线程**：
  - 开启 `vthreadmount=true` 订阅 HotSpot 挂载/卸载事件，把挂载态 CPU 样本归属到虚拟线程并记录挂载/挂起时长与次数。
  - CLI 查看：`vprof vthreads <快照> --sort mounted`（支持 `cpu`、`mounted`、`unmounted`、`mounts`）。
  - `maxvthreads=100000` 自动将高并发场景超出上限的虚拟线程折叠进单一聚合桶（`Virtual threads over limit (aggregated)`）。
- **锁竞争与死锁图**（`/s/:id/monitors`）：开启 `locks=true,monitorowner=true` 可按 monitor / 类 / 线程统计阻塞与等待，并直接用红线标出死锁环。
- **GC 活动**（`/s/:id/gc`）：记录每次停顿的时刻、时长、收集器名称与回收前后堆大小（自动校准 HotSpot 启动时钟偏差）。
- **异常聚合**（`/s/:id/exceptions`）：开启 `exceptions=true` 按异常类型与抛出位置聚合计数（受 `maxexceptionspersecond` 与 `maxexceptionsites` 限流保护）。

---

## 10. 中间件探针、自定义探针与请求追踪

### 10.1 19 类内置探针

**默认开启的 13 类中间件探针**（挂载 `-javaagent:vlx-agent.jar` 即自动生效；未在类路径上的库零加载、零开销）：

| 探针名 | 覆盖范围 |
|---|---|
| `jdbc` | JDBC 连接、预编译语句、SQL 模板归一化、连接泄漏追踪 |
| `http` | Servlet / HTTP 服务端请求，按归一化 URL 路径拆分 |
| `httpclient` | 出站 HTTP 客户端（`HttpURLConnection`、`java.net.http.HttpClient`、Apache HttpClient 4/5、OkHttp） |
| `jpa` | JPA / Hibernate 操作并关联底层 JDBC 事件 |
| `redis` | Jedis 2.x / 3.x / 4.x 与 Lettuce 命令，按冒号分段归一化键名 |
| `mongodb` | MongoDB 驱动操作 |
| `kafka` | Kafka 生产者与消费者 |
| `grpc` / `grpcclient` | gRPC 服务端与客户端一元及全部流式形态、状态码、双向消息计数（`/s/:id/probes/grpc`） |
| `jms` | JMS 消息收发 |
| `cassandra` | DataStax Cassandra 同步/异步 CQL 执行与预编译 |
| `webservices` | JAX-WS（Metro）SOAP 客户端与服务端同步/异步调用 |
| `ai` | Spring AI 与 LangChain4j OpenAI 客户端（同步、异步、流式）及 Token 计数（绝不记录提示词） |

**默认关闭的 5 类引导层探针**（需在 `probes=` 中显式点名，通过 `vlx-agent-boot` 插桩 JDK 核心类，建议配合 `probestack=0`）：

- `files`、`sockets`、`processes`（只记可执行文件名，绝不记命令行参数）、`jndi`、`rmi`

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,probestack=0,output=./io.vlxsnap \
     -javaagent:./dist/vlx-agent.jar=probes=files:sockets:processes \
     -jar your-app.jar
```

**类加载耗时探针**：通过 `-javaagent:vlx-agent.jar=classloading=true` 启用，记录首次加载/缓存命中/失败耗时与类加载器委派关系（`/s/:id/probes/class-loading`、`vprof probe-details`），详见 [docs/probe-details.md](probe-details.md)。

### 10.2 自定义探针

支持三种方式在不改 agent 源码的前提下扩展内部框架：YAML 配置文件（`probefile=`）、命令行内联（`probe=`）以及编译期 `@Probe` 注解（`vlx-probe-api.jar` + `annotations=`）。详见 [docs/custom-probes.md](custom-probes.md) 与 `examples/acme/README.md`。

### 10.3 请求追踪（跨线程与跨进程）

- **跨进程（`trace=true`）**：通过标准 W3C Trace Context（`traceparent`）贯通 HTTP、gRPC、Kafka 与 JMS，天然互通 OpenTelemetry。
- **跨线程（`asynctrace=callsite` 或 `asynctrace=all`）**：关联平台线程、虚拟线程、线程池 / `CompletableFuture`、`java.util.Timer`、AWT/Swing、SWT（`Display.asyncExec` / `syncExec`）与 Kotlin 协程挂起/恢复全生命周期（含等待时长）。
- 在 Web 界面（`/s/:id/trace`）或 CLI 中关联多服务快照：
  ```bash
  ./dist/vprof trace service-a.vlxsnap service-b.vlxsnap
  ```

详见 [docs/request-tracing.md](request-tracing.md)。

---

## 11. 自动化触发器

适合生产无人值守自动抓现场。

- **7 类条件**：`jvmStart`、`jvmExit`、`timer`、`heapUsage`、`cpuLoad`、`oom`、`methodCall`
- **12 种动作**：`saveSnapshot`、`heapDump`、`markHeap`、`unmarkHeap`、`threadDump`、`monitorDump`、`startRecording`、`stopRecording`、`bookmark`、`sleep`、`print`、`printMethodCall`

内联示例（堆占用超过 80% 时自动抓堆并保存快照一次）：

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,\
'trigger=name=heap-high;on=heapUsage>80%;interval=1s;limit=1;do=heapDump|saveSnapshot(./leak.vlxsnap)' \
     -jar your-app.jar
```

YAML 配置示例（`triggers=/etc/vlx/triggers.yaml`）：

```yaml
triggers:
  - name: high-heap-capture
    on: heapUsage>80%
    interval: 1s
    limit: 1
    cooldown: 60s
    do:
      - heapDump
      - saveSnapshot(/var/log/vlx/leak.vlxsnap)
```

完整语法与案例见 [docs/triggers.md](triggers.md)。

---

## 12. CLI 命令参考、自动诊断、快照对比与脚本化导出

### 12.1 自动诊断（`vprof diagnose`）

```bash
./dist/vprof diagnose ./app.vlxsnap
./dist/vprof diagnose ./app.vlxsnap --heap
./dist/vprof diagnose ./app.vlxsnap --thresholds
./dist/vprof diagnose ./app.vlxsnap --set lock.minBlockedShare=0.10,nplusone.minCount=50
```

每条结论均输出判定阈值、证据链、可信度与复核路径。

### 12.2 快照对比（`vprof compare`）

```bash
./dist/vprof compare before.vlxsnap after.vlxsnap --view hotspots
./dist/vprof compare before.vlxsnap after.vlxsnap --view alloc-hotspots
./dist/vprof compare before.vlxsnap after.vlxsnap --view objects
./dist/vprof compare before.vlxsnap after.vlxsnap --view calltree --min 5ms
./dist/vprof compare before.vlxsnap after.vlxsnap --view probe-hotspots --probe jdbc
./dist/vprof compare before.vlxsnap after.vlxsnap --view probe-tree
./dist/vprof compare v1.vlxsnap v2.vlxsnap v3.vlxsnap --view telemetry --measure max
```

### 12.3 脚本化导出（`vprof export`）与 OTLP Profile

```bash
./dist/vprof export ./app.vlxsnap --view hotspots --format csv -o hotspots.csv
./dist/vprof export ./app.vlxsnap --view hotspots --format html -o hotspots.html
./dist/vprof export ./app.vlxsnap --view biggest-objects --format xml -o objects.xml
./dist/vprof export ./app.vlxsnap --view flame --format svg -o flame.svg
./dist/vprof export ./app.vlxsnap --view flame --format collapsed -o flame.txt
./dist/vprof export ./app.vlxsnap --view otlp -o profile.otlp.pb
```

退出码约定：`0` 成功、`1` 参数错误、`2` 快照不可读、`3` 视图无数据、`4` 写入失败。详见 [docs/cli-export.md](cli-export.md)。

---

## 13. CI 性能回归门禁（Maven 与 Gradle）

### 13.1 Maven（`io.vlinx.profiler:vlx-maven-plugin:1.0.0`）

```xml
<plugin>
  <groupId>io.vlinx.profiler</groupId>
  <artifactId>vlx-maven-plugin</artifactId>
  <version>1.0.0</version>
  <configuration>
    <mode>instrument</mode>
    <instrumentFilter>profiled:com.example</instrumentFilter>
    <driftPercent>50</driftPercent>
    <rules>
      <rule>
        <method>com.example.PriceEngine.revalue</method>
        <metric>total</metric>
      </rule>
    </rules>
  </configuration>
  <executions>
    <execution><goals><goal>prepare-agent</goal></goals></execution>
    <execution><goals><goal>check</goal></goals></execution>
  </executions>
</plugin>
```

```bash
mvn test vlx:save-baseline   # 生成 .vlx/baseline.vlxsnap 并随代码入库
mvn verify                   # 每次构建对比基线并生成 target/vlx/gate-report.json
```

### 13.2 Gradle（`io.vlinx.profiler:vlx-gradle-plugin:1.0.0`）

```groovy
buildscript {
    repositories { mavenLocal(); mavenCentral() }
    dependencies { classpath 'io.vlinx.profiler:vlx-gradle-plugin:1.0.0' }
}
apply plugin: 'io.vlinx.profiler'

vlxProfiler {
    mode = 'instrument'
    instrumentFilter = 'profiled:com.example'
    driftPercent = 50.0
    rule {
        it.method = 'com.example.PriceEngine.revalue'
        it.metric = 'total'
    }
}
```

```bash
gradle vlxSaveBaseline
gradle vlxCheck              # 自动挂在 check / build 下，输出 build/vlx/gate-report.json
```

当被测工程不在 `vlx-profiler` 目录下时，设置环境变量 `VLX_AGENT_HOME=/path/to/dist` 即可自动定位 agent 与 JAR。完整双构建工具示例见 `examples/ci-gate/`。

---

## 14. IDE 插件（IntelliJ IDEA 与 VS Code）及 MCP 服务

### 14.1 IntelliJ IDEA 插件

1. 构建或下载 `vlx-idea-plugin-1.0.0.zip`。
2. 在 IDE 中打开 **Settings -> Plugins -> 齿轮图标 -> Install Plugin from Disk...** 安装。
3. 在 **Settings -> vlx Profiler** 配置 `dist` 目录（或设置 `VLX_AGENT_HOME`）。
4. 通过 **Run -> Profile Once with vlx**（快捷键 `Ctrl+Alt+Shift+P`）启动采样，在底部 **vlx Hot Spots** 窗口双击方法即可跳到声明行，点击工具栏图标即可在浏览器（`127.0.0.1:19882`）查看完整界面。

### 14.2 VS Code 扩展

1. 执行 `./build.sh vscode` 并将 `vlx-vscode-plugin` 复制到 `~/.vscode/extensions/`。
2. 命令面板搜索 `vlx` 可调用：
   - `vlx: Attach Agent on Next Launch`
   - `vlx: Copy Agent VM Arguments`
   - `vlx: Open Snapshot Hot Spots`
   - `vlx: Open Snapshot in Browser`
   - `vlx: Refresh Hot Spots`
3. 在资源管理器 **vlx Hot Spots** 视图点击热点行即可跳转源码声明。

### 14.3 面向 AI 智能体的 MCP 服务

```bash
java -jar ./dist/vlx-server.jar --mcp
```

接入支持 MCP 的 AI 客户端后，智能体可直接打开 `.vlxsnap`、执行 `diagnose`、读取热点、调用树、支配树、Inspections、探针与请求追踪。配置方式见 [docs/mcp.md](mcp.md)。

---

## 15. 安全实践、采集上限与常见问题排错

### 15.1 安全建议

- 保持 `vlx-server` 与 `--agent-host` 仅绑定 `127.0.0.1`；跨机实时分析优先使用 `vprof attach --host`（SSH 反向隧道）或容器/Pod `exec -i` 转发，避免直接将 `19871` 暴露到公网或局域网。
- 始终通过 `token=@<文件>` 或 `--token-file` 传递令牌文件（权限 `0600` 或仅属主 ACL）。
- 生产环境只读观测时加上 `mbeanreadonly=true`。
- 安全漏洞私密上报方式见 [SECURITY.md](../SECURITY.md)。

### 15.2 常见问题排错

| 现象 | 原因与处理方式 |
|---|---|
| `Neither output= nor host= was specified` | 请至少指定 `output=./app.vlxsnap`、`server=127.0.0.1:19871` 或包含 `saveSnapshot(...)` 的触发器。 |
| `instrfilter= was specified without mode=instrument` | 使用 `instrfilter=` 时必须同时传入 `mode=instrument`。 |
| 实时界面中某个录制开关呈禁用状态 | 该能力（如 `alloc=true`、`locks=true`、`exceptions=true`）未在挂载时启用；需带上对应参数重启或重新挂载。 |
| 容器内 `vprof attach` 报 `Permission denied` 或 `AgentLoadException` | 常见原因一是 `/tmp` 挂载了 `noexec`，二是容器 cgroup 内存已接近上限（超过 85%）；请确认可执行临时目录或调高容器内存限额后重试。 |
| 信号采样覆盖率偏低 | 查看 CPU 视图顶部的采样质量栏；可为被测 JVM 添加 `-XX:+DebugNonSafepoints` 或用 `sampler=jvmti` 对照验证。 |
| Linux / SSH / 容器中非 ASCII 路径报错 | 启动 JVM 或 `vprof` 前先 `export LANG=en_US.UTF-8` 或 `export LANG=C.UTF-8`。 |

### 15.3 专项技术文档索引

- [docs/http-api.md](http-api.md) — 完整 HTTP 与 WebSocket API 规范
- [docs/snapshot-format.md](snapshot-format.md) — `.vlxsnap` 二进制快照格式
- [docs/live-protocol.md](live-protocol.md) — agent 与服务端实时二进制帧协议
- [docs/wire-format.md](wire-format.md) — 调用树与火焰图 `VLXW` 二进制传输格式
- [docs/call-tracer.md](call-tracer.md) — Call Tracer 使用说明与容量模型
- [docs/complexity.md](complexity.md) — 复杂度分析配置与统计边界
- [docs/instrument-mode.md](instrument-mode.md) — 插桩采集模式与 compact 折叠
- [docs/custom-probes.md](custom-probes.md) — 自定义探针 YAML / CLI / `@Probe` 指南
- [docs/probe-details.md](probe-details.md) — gRPC 与类加载探针明细语义
- [docs/request-tracing.md](request-tracing.md) — 跨线程与 W3C 跨进程请求追踪
- [docs/triggers.md](triggers.md) — 触发器条件、动作与 YAML 示例
- [docs/kubernetes.md](kubernetes.md) — Kubernetes Pod 附加与验证集群指南
- [docs/cli-export.md](cli-export.md) — CSV / XML / HTML / SVG / OTLP 脚本化导出
- [docs/hprof-import.md](hprof-import.md) — HPROF / PHD / JFR 导入转换说明
- [docs/engine-parallelism.md](engine-parallelism.md) — 并行支配树与类直方图设计
- [docs/zero-allocation-audit.md](zero-allocation-audit.md) — 信号采样路径零分配静态审计
- [docs/platform-notes.md](platform-notes.md) — macOS / Linux / Windows 平台差异说明
- [docs/windows-build.md](windows-build.md) — Windows MSVC 原生构建指南
- [docs/mcp.md](mcp.md) — Model Context Protocol（MCP）服务配置
