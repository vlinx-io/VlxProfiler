# vlx-profiler

[English](README.md) | 简体中文

[![License](https://img.shields.io/badge/License-Apache%202.0-blue?style=flat-square)](LICENSE)

<p>
  <a href="https://github.com/vlinx-io/VelaTerm">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/vlinx-io/VelaTerm/main/docs/assets/badges/built-with-velaterm-dark.svg">
      <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/vlinx-io/VelaTerm/main/docs/assets/badges/built-with-velaterm-light.svg">
      <img alt="Built with VelaTerm" src="https://raw.githubusercontent.com/vlinx-io/VelaTerm/main/docs/assets/badges/built-with-velaterm-dark.svg" width="196" height="44">
    </picture>
  </a>
</p>

开源 JVM 性能分析工具，提供浏览器界面，面向 JProfiler 级全栈分析能力。

> This project is built with [VelaTerm](https://github.com/vlinx-io/VelaTerm)（本项目使用 [VelaTerm](https://github.com/vlinx-io/VelaTerm) 构建）。

**文档入口：** [用户操作手册（中文）](docs/user-manual.zh-CN.md) · [User Manual (EN)](docs/user-manual.md) · [上手样例](examples/guide/README.md) · [HTTP API](docs/http-api.md) · [Kubernetes 附加](docs/kubernetes.md) · [MCP 服务](docs/mcp.md)

## 核心能力

- **CPU 采样**：信号驱动的异步栈采样，输出调用树（Call Tree）、热点方法（Hot Spots）与火焰图（Flame Graph）。
- **内存分配采样**：基于 JVMTI 采样式分配事件，按调用栈精确归因。
- **堆快照**：遍历完整堆对象图，计算支配树（Dominator Tree）与保留大小（Retained Size）定位内存大户。支配树与类直方图按核数并行计算，结果与单线程逐位一致（详见 [docs/engine-parallelism.md](docs/engine-parallelism.md)）。
- **线程与锁**：线程状态时间线、锁竞争剖析与死锁环检测。
- **遥测**：堆内存、GC、类加载、线程数、CPU 负载的时序曲线。
- **GC 活动**：逐次停顿时间戳、停顿时长、收集器名称以及回收前后堆占用。
- **异常聚合**：按异常类型与抛出点聚合，快速发现高频抛异常路径与未捕获异常。默认关闭，开销说明见 [docs/platform-notes.md](docs/platform-notes.md)。
- **中间件探针**：内置 JDBC、HTTP 服务端与客户端、JPA/Hibernate、Redis、MongoDB、Kafka、gRPC 服务端与客户端、JMS、Cassandra、Web Services（SOAP）、AI（大模型客户端），按归一化 SQL / 命令模板分组，直观展示接口或 RPC 下游的外部依赖调用。
- **文件、套接字、子进程、JNDI、RMI 探针**：通过向引导类路径挂载精简运行时对 JDK 核心类插桩；默认关闭，需在 `probes=` 中显式启用。
- **自定义探针**：无需修改 agent 代码，通过 YAML 配置、命令行定义或 `@Probe` 注解扩展任意内部框架（详见 [docs/custom-probes.md](docs/custom-probes.md)）。
- **请求追踪**：跨进程通过共享追踪编号关联多份快照，跨线程将线程池任务回接到所属请求；采用 W3C Trace Context（`traceparent`）标准头，天然与 OpenTelemetry 互通。两项开关默认关闭（详见 [docs/request-tracing.md](docs/request-tracing.md)）。
- **堆 Inspections**：内置堆专项检查，直接检出超大数组、稀疏数组、`ThreadLocal` 持有对象、重复字符串、空集合与未回收类加载器。
- **自动化诊断**：`vlx diagnose` 一次完成锁竞争热点、GC 压力、N+1 查询与线程池饥饿检测，加 `--heap` 同时执行泄漏嫌疑与堆 Inspections。每条结论均标明判据阈值、来源依据、具体证据（SQL、接口、次数、纳秒）与可信度，样本不足时明确提示低可信度。
- **MCP 服务**：`java -jar vlx-server.jar --mcp` 启动 Model Context Protocol 服务端，供 AI 智能体直接打开快照、执行诊断并顺藤摸瓜定位根因（详见 [docs/mcp.md](docs/mcp.md)）。
- **实时会话**：agent 直连分析服务边跑边看；全部九类视图与离线快照共用同一套页面，支持在线启停录制、抓堆、打书签与保存快照。
- **MBean 浏览器**：在线会话直接浏览 MBean 属性与操作、修改可写属性并调用操作；走既有 agent 通道，无需另开 JMX 端口。
- **快照管理**：按需抓取、离线分析与多快照对比。
- **Call Tracer**：按实际进入/退出顺序记录逐次方法调用，支持独立启停、清空、筛选与有界保留；在线、快照与 CLI 共用同一事件模型（详见 [docs/call-tracer.md](docs/call-tracer.md)）。
- **复杂度分析**：版本化方法配置、入参规模提取、逐次墙钟耗时采集、后端分桶与经验曲线拟合；经验拟合不构成渐近复杂度数学证明（详见 [docs/complexity.md](docs/complexity.md)）。
- **gRPC 与类加载明细**：记录 gRPC 完整方法名、方向、状态码与双向消息计数，以及类加载首次/缓存/失败、加载器委派关系与真实耗时（详见 [docs/probe-details.md](docs/probe-details.md)）。
- **Kubernetes 附加**：支持带 `tar` 与无 `tar` 双向文件传输、多容器选择及实时回环转发，可同时挂载 native 与 Java agent（详见 [docs/kubernetes.md](docs/kubernetes.md)）。

## 架构与模块

| 模块 | 说明 |
|---|---|
| `vlx-agent-native` | C++17 JVMTI 原生采集代理，运行于被测 JVM 内，只采集不做重分析 |
| `vlx-agent-boot` | 引导类路径运行时层，使注入 JDK 核心类的探针字节码对引导类加载器可见 |
| `vlx-agent-java` | Java 字节码插桩与中间件探针 |
| `vlx-probe-api` | 自定义探针注解库，仅编译期依赖，运行时无需携带 |
| `vlx-protocol` | agent 与 server 之间的二进制线协议 |
| `vlx-snapshot` | `.vlxsnap` 快照文件格式读写与外部格式导入 |
| `vlx-engine` | 分析引擎：调用树聚合、并行堆图分析、快照对比与自动诊断 |
| `vlx-server` | 会话管理、HTTP/WebSocket 服务与 MCP 服务端 |
| `vlx-web` | 浏览器前端界面 |
| `vlx-cli` | 命令行工具 |
| `vlx-gate` | CI 性能回归门禁判定核心：拼装参数、对比快照、评估规则 |
| `vlx-bench` | 采集开销基准工具，随主构建编译，通过 `vlx-bench/run.sh` 显式运行 |
| `vlx-maven-plugin` | Maven 插件：测试期自动采录快照并与基线比对 |
| `vlx-gradle-plugin` | Gradle 插件：提供与 Maven 插件一致的 CI 性能门禁 |
| `vlx-idea-plugin` | IntelliJ IDEA 插件：一键给运行配置挂 agent、查看热点并双击跳源码 |
| `vlx-vscode-plugin` | VS Code 扩展：提供一致的 IDE 采样与源码跳转体验 |

两个 IDE 插件不由 Maven 构建，也不在根 `pom.xml` 的 `<modules>` 中：IntelliJ 插件使用 Gradle，VS Code 扩展使用 npm，避免拖慢日常核心模块编译与 `mvn test`。

## 端口说明

| 服务 | 端口 | 监听地址 |
|---|---|---|
| `vlx-server` HTTP + WebSocket | 19870 | `127.0.0.1` |
| agent 实时数据通道 | 19871 | `127.0.0.1` |
| `vlx-web` 开发服务器 | 19872 | `127.0.0.1` |
| 自定义探针样例 RPC 服务（`examples/acme`） | 18787 起 | `127.0.0.1` |
| 中间件集成测试容器（Redis / MongoDB / Kafka / Artemis） | 18781、18782、18793、18794 | `127.0.0.1` |
| gRPC 集成测试靶子 | 22180 | `127.0.0.1` |
| gRPC 流式样例靶子（`examples/GrpcStreamDemo`） | 18810 | `127.0.0.1` |
| 引导层探针套接字样例（`examples/BootProbeDemo`） | 18797、18798 | `127.0.0.1` |
| JNDI / RMI 样例注册表（`examples/JndiRmiDemo`） | 18799 | `127.0.0.1` |
| Cassandra 集成测试容器 | 19875 | `127.0.0.1` |
| Web Services SOAP 样例（`examples/webservice`） | 19876 | `127.0.0.1` |
| AI 探针模拟 OpenAI 服务（`examples/AiDemo`） | 19877 | `127.0.0.1` |
| IDE 插件拉起的 `vlx-server`（IntelliJ 与 VS Code 默认共用） | 19882 | `127.0.0.1` |
| 上手样例订单服务（`examples/guide`） | 19890 | `127.0.0.1` |
| 上手样例临时 `vlx-server`（`examples/guide`） | 19891 | `127.0.0.1` |
| 上手样例网页控制台（`examples/guide`） | 19893 | `127.0.0.1` |
| 上手样例快照查看器 `vlx-server`（`examples/guide`） | 19894 | `127.0.0.1` |

所有本地服务默认仅监听 IPv4；仅在明确需要跨机访问时才手动改为 `0.0.0.0`。

## 构建方式

需要 JDK 21、CMake 3.20+、C++17 编译器、Node 20+ 与 pnpm 10.16 或更新版本（`vlx-web/pnpm-workspace.yaml` 使用了 pnpm 10.16 引入的 `allowBuilds` 字段）。

```bash
./build.sh          # 构建全部核心产物（native + Java + Web）
./build.sh native   # 仅构建 C++ 原生 agent
./build.sh java     # 仅构建 Java 模块并输出到 dist/
./build.sh web      # 仅构建前端到 vlx-web/dist/
./build.sh ide      # 构建 IntelliJ 与 VS Code 两套编辑器插件（默认不跑）
./build.sh idea     # 仅构建 IntelliJ 插件 ZIP
./build.sh vscode   # 仅编译 VS Code 扩展
```

Windows 下在 Cygwin、MSYS2 或 Git Bash 中执行相同命令即可，脚本会自动定位 Visual Studio 2022 的 `vcvars64.bat` 及其自带的 `cmake` / `ninja` 编译出原生 `dist\vlxagent.dll`，详见 [docs/windows-build.md](docs/windows-build.md)。

### 平台验证基线

| 平台 | 最近全验日期 | 实测范围 | 验证环境 |
|---|---|---|---|
| macOS ARM64 | 2026-10-18 | 全量构建 + 1,425 项单测 + 全量集成检查点（116 步、1,031 条判据全过，0 跳过，1 项按清单不适用 RMI） | macOS ARM64（Apple Silicon，JDK 21） |
| Linux x86_64 | 2026-10-18 | 全量构建 + 1,425 项单测 + 全量集成检查点（116 步、1,021 条判据全过，含 10 组真实 Kubernetes Pod；3 项不适用） | Linux x86_64（Ubuntu 22.04，OpenJDK 21，kind 集群） |
| Windows x64 | 2026-10-18 | 全量构建 + 112 步集成检查点（944 条判据全过，含 10 组真实 Kubernetes Pod；18 项因无 Docker/`nm`/信号采样不适用） | Windows 10 x64（MSVC 2022，Zulu JDK 21） |
| Linux aarch64 | 2026-10-18 | 全量构建 + 1,425 项单测 + 信号路径安全扫描 + 高频新线程信号采样回归 + `docker exec` 附加（子集） | Linux aarch64（Ubuntu 容器，Temurin JDK 21） |

此外还完成了 SSH 远程附加（离线与实时）、Docker/Podman 附加及 55 个独立 URL 页面的真实浏览器深层链接、刷新与响应式宽度校验。各平台细节见 [docs/platform-notes.md](docs/platform-notes.md)，Kubernetes 说明见 [docs/kubernetes.md](docs/kubernetes.md)。

### 新增能力与已知限制

| 能力 | 使用入口 | 验收概况 |
|---|---|---|
| Call Tracer | `/s/:id/cpu/call-tracer`；`vlx call-tracer` | 43 条判据覆盖真实 JVM、重连、容量上限、GC 与开销分布，三平台通过 |
| 复杂度分析 | `/s/:id/cpu/complexity`；`vlx complexity` | 159 条判据覆盖基础能力、真实负载扩展与独立数值校验，三平台通过 |
| gRPC 与类加载明细 | `/s/:id/probes/grpc`、`/s/:id/probes/class-loading`；`vlx probe-details` | 启动挂载、动态附加、在线控制与保存窗口，三平台 + 真实 Pod 复验 |
| 协程等待与 SWT | `/s/:id/trace`；`vlx trace` | 协程生命周期、并行子协程、取消、动态附加与真实 SWT Display，三平台通过 |
| Kubernetes 附加 | `vlx attach --pod ...` | 10 组真实 Pod 场景（复制、离线、实时恢复、重启、退出、鉴权、权限错误、探针），三平台通过 |
| Web 界面路由 | 每个视图独立 URL | 55 个路由的深层访问、刷新与前进后退；1440 / 1024 / 768 / 375 宽度零横向溢出 |

等待时长代表观测窗口内的墙钟区间，剩余墙钟并非真实 CPU 时间；未测量与不完整分别标注。复杂度结果为有限观测上的经验拟合，不证明算法渐近复杂度。MBean 复杂入参、运行期调整采样周期、动态附加时的锁事件能力及 Windows JVMTI 安全点偏差均按实际边界说明，不宣称逐项复刻 JProfiler。未进行独立第三方审核。

native agent 使用 zlib 压缩快照。Linux 和 macOS 链接系统 zlib；缺失系统库时（如 Windows），CMake 会自动拉取并编入 zlib。离线构建可通过 `VLX_CMAKE_ARGS=-DFETCHCONTENT_SOURCE_DIR_VLXZLIB=<源码目录>` 指定本地 zlib 目录。

## 快速上手

如需覆盖安装、全部原生与 Java agent 参数、Web 界面视图、实时会话、远程与 Kubernetes 附加、触发器、CLI 工作流、CI 性能门禁、IDE 插件与排错的完整分步指南，请阅读 **[用户操作手册（中文）](docs/user-manual.zh-CN.md)**（英文版见 [docs/user-manual.md](docs/user-manual.md)）。

想通过交互式样例体验，可从 [examples/guide](examples/guide/README.md) 开始：一个埋了八类典型性能问题的样例服务，配套分步练习与 JProfiler 对照方法；运行 `examples/guide/console.zsh` 即可在网页控制台点选场景并对比开销。

```bash
# 启动被测程序时挂载 agent
java -agentpath:./dist/libvlxagent.dylib=cpu=true,alloc=true,heap=true,output=./demo.vlxsnap -jar yourapp.jar

# 或动态附加到正在运行的 JVM
./dist/vlx attach <pid> --duration 30s --alloc --heap --output ./demo.vlxsnap

# 在终端直接查看与诊断
./dist/vlx info ./demo.vlxsnap
./dist/vlx hotspots ./demo.vlxsnap -n 20
./dist/vlx diagnose ./demo.vlxsnap

# 启动浏览器分析服务并打开 http://127.0.0.1:19870
java -jar ./dist/vlx-server.jar
```

agent 参数跟在 `-agentpath:` 的 `=` 后以逗号分隔，常用参数包括 `cpu`、`alloc`、`locks`、`telemetry`、`heap`、`sampler`、`interval`、`duration`、`delay`、`output`、`server`、`token`，完整清单见 [用户操作手册第 4 节](docs/user-manual.zh-CN.md#42-原生-agent-完整参数参考-agentpathkv) 与 `vlx-agent-native/src/options.cpp`。

抓堆时加上 `heap.primitives=true` 会顺带记录数组长度、字符串哈希与长度采样及常见集合的 `size`，供重复字符串、空集合与稀疏数组等 Inspections 使用（默认关闭，普通应用约增 2% 体积，字符串/集合极密集场景约增 35%）。

### 中间件探针

探针依赖 Java 字节码插桩，需要同时挂载 `-javaagent`：

```bash
java -agentpath:./dist/libvlxagent.dylib=cpu=true,output=./demo.vlxsnap \
     -javaagent:./dist/vlx-agent.jar=probes=jdbc:http:redis \
     -jar yourapp.jar
```

默认开启 13 类中间件探针：`jdbc`、`http`、`httpclient`、`jpa`、`redis`、`mongodb`、`kafka`、`grpc`、`grpcclient`、`jms`、`cassandra`、`webservices`、`ai`。

另外 5 类引导层探针默认**关闭**，需在 `probes=` 中显式点名：`files`、`sockets`、`processes`、`jndi`、`rmi`。使用 `files` / `sockets` / `processes` 时建议同时设置 `probestack=0` 以避免对高频短调用取 32 层栈带来额外开销（约 74 ns vs 758 ns）。子进程探针只记录可执行文件名而不记命令行参数，AI 探针只记动作、模型与 token 汇总而不记任何提示词内容。

### 实时会话与 MBean 浏览器

```bash
# 启动分析服务，记录启动日志打印的令牌文件路径
java -jar ./dist/vlx-server.jar

# 挂载 agent 连接实时分析服务
java -agentpath:./dist/libvlxagent.dylib=cpu=true,alloc=true,\
server=127.0.0.1:19871,token=@<令牌文件路径> \
     -javaagent:./dist/vlx-agent.jar \
     -jar yourapp.jar
```

- 网络故障或服务重启绝不阻塞业务线程（定容出队列，满则丢旧并在界面报数）。
- 在线会话提供 MBean 浏览器（走既有 agent 通道，无需另开 JMX 端口）；生产只读观测请加 `mbeanreadonly=true`。
- 服务端日志默认输出到控制台，可通过 `VLX_LOG_LEVEL`（`DEBUG`/`INFO`/`WARN`/`ERROR`/`OFF`）与 `VLX_LOG_FILE` 配置。

### 远程主机、容器与 Kubernetes 附加

```bash
# SSH 远程机器离线采录并拉回快照
./dist/vlx attach 1234 --host deploy@box --duration 2m --pull

# Docker 容器（PID 使用容器内部 PID，如 docker exec web-1 jps）
./dist/vlx attach 1 --docker web-1 --pull ./web.vlxsnap

# Kubernetes Pod（支持无 tar 容器，支持 -c/--container 指定容器）
./dist/vlx attach 1 --pod orders-7f9 --namespace prod --pull

# SSH 实时会话（自动建 ssh -R 反向隧道）
./dist/vlx attach 1234 --host deploy@box --server 127.0.0.1:19871 --token-file <令牌文件路径>
```

同时挂载 Java agent 时使用 `--option KEY=value` 传给 native、使用 `--java-agent <本地JAR>` 搭配 `--java-option KEY=value` 传给 Java。目标机器和容器无需预装任何工具。

### 触发器、采集上限与虚拟线程

- **触发器**：支持 7 种条件（`jvmStart`、`jvmExit`、`timer`、`heapUsage`、`cpuLoad`、`oom`、`methodCall`）× 12 种动作（含 `markHeap` / `unmarkHeap` 标记堆与 `saveSnapshot`），支持内联 `trigger=` 或 YAML 文件 `triggers=`（详见 [docs/triggers.md](docs/triggers.md)）。
- **有界采集**：`maxevents`（默认 `10000000`）、`maxeventbytes`（默认 `256m`）、`maxvthreads`（默认 `100000`）防止长时采集撑爆内存。
- **虚拟线程挂载跟踪**：开启 `vthreadmount=true` 将挂载态 CPU 样本归属到对应虚拟线程，并统计挂载/挂起时长与次数，可用 `vlx vthreads <快照>` 查看。

## CI 性能回归门禁

- **Maven**：`io.vlinx.profiler:vlx-maven-plugin:1.0.0`（`vlx:prepare-agent`、`vlx:check`、`vlx:save-baseline`）
- **Gradle**：`io.vlinx.profiler:vlx-gradle-plugin:1.0.0`（插件 ID `io.vlinx.profiler`，任务 `vlxCheck`、`vlxSaveBaseline`）

两者共用 `io.vlinx.profiler:vlx-gate` 判定引擎，支持盯方法（`self`/`total`/`count`）、探针模板（`total`/`count`/`avg`）与遥测曲线，输出人类可读结论与 JSON 趋势报告。完整配置与示例见 [用户操作手册第 13 节](docs/user-manual.zh-CN.md#13-ci-性能回归门禁maven-与-gradle) 与 `examples/ci-gate/`。

## IDE 插件集成

- **IntelliJ IDEA**：运行 `./build.sh java && ./build.sh idea` 生成 `dist/vlx-idea-plugin-1.0.0.zip`，从磁盘安装后提供 **Run -> Profile Once with vlx**（`Ctrl+Alt+Shift+P`）、底部 **vlx Hot Spots** 窗口双击跳方法声明及一键在浏览器中打开快照。
- **VS Code**：运行 `./build.sh vscode` 后复制到 `~/.vscode/extensions/`，命令面板搜 `vlx` 即可使用 6 条命令与资源管理器 **vlx Hot Spots** 视图。

详细安装与命令表见 [用户操作手册第 14 节](docs/user-manual.zh-CN.md#14-ide-插件intellij-idea-与-vs-code及-mcp-服务)。

## 许可

Apache License 2.0

---

*This project is built with [VelaTerm](https://github.com/vlinx-io/VelaTerm)（本项目使用 [VelaTerm](https://github.com/vlinx-io/VelaTerm) 构建）。*
