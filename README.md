# RobustTick

Minecraft 26.3 与 1.21.11 的 Carpet 附属模组。它把服务器刻与客户端刻变成一对齿轮：每一刻严格一比一交替，并且只有在这一刻可能改变世界的全部运算——包括原版放在 tick 之外异步处理的区块读取与生成、光照、实体载入、POI、方块与实体同步——都结束、客户端也收齐并应用了它需要的区块之后，服务器才把这一刻的数据发出去并等待客户端跑完对应的那一客户端刻。刻速不做任何预设：客户端按负载尽可能快地跑刻，服务器跟着它走，每个客户端刻恰好包含一个服务器刻。录制与回放的时间轴由 Flashback 决定，本模组不写时间戳、不规定回放速率。

## 行为

每一刻执行原版完整的处理流程，包括网络包、区块、实体、方块实体、计划刻、命令与函数等。刻结束时，稳健刻把原版放在 tick 之外、异步执行的收尾工作全部做完，再逐项核对结果，而不是只看队列计数：

- 每个玩家视野环内的区块不仅票据等级到了，而是已经生成、解析、光照并达到可发送状态（`ChunkMap.getChunkToSend` 能取出它）；
- 每个玩家模拟距离内、被原版判定为 entity-ticking 的区块，实体已经加载并且正在 ticking（`ServerLevel.areEntitiesActuallyLoadedAndTicking`），不是只看区块票据等级；
- 光照队列、`ThreadedLevelLightEngine` 的 `lightTasks`/调度标志、POI 队列和区块系统的主线程队列都为空；
- 客户端侧：服务器把玩家视角内还没送达的区块分批推给客户端，并等客户端对每一批的确认。确认只在客户端真正应用完这一批之后才发出，所以“客户端已收齐”是事实而不是假设。等待期间客户端在放行循环里持续处理入站包，因此这一步不需要额外的客户端刻。

开启稳健刻时，原版按“本刻还有没有剩余时间”决定做多少的维护工作（区块卸载、及时保存、POI tick）不再被跳过，因此这些工作也在各自的上限内完整执行。

**有集成客户端（单人）时**，一刻的顺序固定为：跑刻 → 补齐并核对上述异步工作 → 补齐客户端缺的区块并等确认 → flush 连接 → 开一个新轮次等客户端跑完 → 才允许进入下一刻。客户端不能自己开刻：每次 `Minecraft.tick()` 开始前都必须等到服务器开了一个自己还没服务过的轮次；而且在开刻之前会先应用掉所有已到达的包和任务，所以客户端跑这一刻时看到的已经是这一刻的数据，而不是上一刻的。

每一轮是一个状态机（让客户端跑、客户端已领取、已完成、已取消），不是两个可以在事后加减的计数。服务器只等“已完成”或“已取消”；客户端只能领取“开放”的轮次。取消不会回退计数，也不会留下一个可以少等一轮的空洞。客户端领取后服务器必须等它完成，暂停或关闭不会把已经开始的客户端刻切成两半。

循环本身**没有任何速率上限**：原版那一段固定的帧间等待被去掉（用一个无限冲刺预算，只去掉等待，不改变一刻做什么），也没有用别的东西替代；上一刻的客户端跑完，下一刻立刻开始。所以实际节奏完全取决于“这一刻的运算 + 延后工作补齐 + 区块传输 + 客户端往返”需要多久：机器快就快、机器慢就慢，一刻始终只对应一刻。配置的 `/tick rate` 不参与这个节奏；`/tick robust status` 只是诊断工具，不规定回放速率。录制与回放的时间轴完全由 Flashback 决定。

**实体精度**：两个版本在稳健刻开启期间都会让每个被追踪的非玩家实体每刻同步一次绝对位置、朝向、头部朝向与速度，而不是按实体类型的更新间隔（26.3 的 `UpdateInterval`、1.21.11 的整数间隔）隔几刻才发一次。玩家实体保持原版同步，避免和本地玩家的客户端预测互相拉扯。客户端收到包时只记录本刻目标；在 `Minecraft.tick()` 返回、录制取样之前，把逻辑位置设成该目标，并把上一刻位置留在渲染用的旧位置字段里。这样 Flashback 每刻取到的是服务器刻末位置，而渲染帧画面仍在相邻两刻之间正常插值，不会因为网络插值队列而闪烁。本地玩家仍由客户端预测，不做特殊处理。

**没有集成客户端时**（无头服务器、Carpet 假玩家、只有网络客户端）：屏障只做服务器侧的补齐与核对，没有人等待，sprint 仍然保持，因此服务器会以 CPU 允许的最快速度运行；这不会阻塞服务器，也不是 1:1 场景。假玩家和网络客户端不参与 1:1。

稳健刻不修改 `/tick rate`。客户端必须安装本模组，并且必须是单人本地存档的内存连接，才能参与 1:1；专用服务器上的普通网络客户端不参与（避免一个无响应客户端把服务器卡住）。

失败处理只有一种：**不允许“不等客户端就继续”**。服务器等客户端刻超过 10 秒、或准备阶段（补齐异步工作与传输区块）超过 60 秒，稳健刻会自己关闭，在聊天栏和日志里说明当时在等什么，然后游戏按原版方式继续。长时间等待期间日志每 10 秒报告一次还在等哪一项。

暂停与冻结按“两边都不跑世界刻”处理：暂停时不开轮次，客户端也不会被强制补刻，Flashback 因此不会录到没有服务器刻的帧；解除暂停后从下一个轮次继续。冻结同理。

第一次开启稳健刻、或其间走进新地形时，视野环需要完整加载并传输，游戏会停顿到这些工作完成——这是“等加载完再继续”的直接结果，不是卡死。



## 命令

| 命令 | 作用 |
|---|---|
| `/tick robust true` | 开启并保持稳健刻，直到手动关闭或服务器停止 |
| `/tick robust false` | 关闭稳健刻，客户端刻不再等待服务器刻 |
| `/tick robust status` | 报告已开的服务器轮数、已完成的客户端刻数、取消轮数、未配对的客户端刻数、历时和每秒刻数 |

`status` 只用于诊断。服务器轮数应等于“已完成客户端刻 + 取消轮”；未配对客户端刻必须为 0，录制才是干净的一比一序列。这个命令不决定、也不建议回放速率；回放由 Flashback 自己的时间轴决定。

权限沿用原版 `/tick` 的管理员权限。已经关闭时再次执行 `false` 不会有副作用。

## 与其他刻控制的关系

- `/tick freeze`、`/tick step` 和单人游戏暂停优先。冻结或暂停期间不开轮次、双方都不跑世界刻，也不会强制补客户端刻；解除后从下一个轮次继续。
- 稳健刻开启期间会维持一个无限冲刺预算（`/tick sprint` 的机制），目的只是去掉原版的帧间等待；一刻的节奏仍由握手决定，所以冲刺不会让服务器多跑刻。
- 稳健刻不修改 `/tick rate`，但也不受它限制：实际速率是循环能跑多快就多快，见 `/tick robust status`。
- 开关只保存在当前服务器进程内，重启后默认关闭。
- 录制与回放的时间轴由 Flashback 决定；本模组不写时间戳，也不规定回放速率。`status` 报出的数字只用于诊断。

## 环境要求

两个版本都只依赖 Fabric Loader 与 Carpet，不需要 Fabric API。构建本身需要 JDK 25：1.21.11 版把编译目标设为 Java 21。

首次构建需要访问 `maven.fabricmc.net`、`services.gradle.org`、Maven 中央仓库与 Mojang 的文件服务器。下载前先检查本机系统代理设置。

Gradle 由仓库根目录的 wrapper 自动下载，无需单独安装。

## 构建

在仓库根目录执行一次，全部版本一起编译：

```powershell
cd robusttick
.\gradlew.bat build
```

产物在根目录的 `output\`：

| 文件 | 用途 |
|---|---|
| `robusttick-26.3-1.0.0.jar` | 26.3 版，装进 26.3 客户端或服务器 |
| `robusttick-1.21.11-1.0.0.jar` | 1.21.11 版 |
| 同名的 `-sources.jar` | 对应的源码包，只用于查阅 |

Carpet 不会被打包进任何一个 jar。依赖已经缓存时可以在命令后加 `--offline`。

`.\gradlew.bat clean` 会清掉各版本工程里的 `build\` 目录，并删除 `output\` 里的 jar（`output\` 中的其他文件不动）。所以 `clean` 之后 `output\` 里不会留下旧版本号的文件。

只编译其中一个版本时，进入该版本目录执行它自带的 wrapper 即可，结果同样写进 `output\`：

```powershell
cd versions\1.21.11
.\gradlew.bat build
```

两个版本的工程彼此独立（各自固定了不同的 Fabric Loom 版本），根目录只是把它们汇总起来调用，不包含任何源码。

## 版本兼容性

- 每个 jar 只针对一个 Minecraft 版本构建，不能互换，文件名里带版本号（`robusttick-26.3-1.0.0.jar`、`robusttick-1.21.11-1.0.0.jar`）。
- 26.3 版的 class 文件版本是 Java 25，直接使用官方名称；1.21.11 版按官方映射编译，打包时由 Loom 重映射到 1.21.x 运行时的 intermediary 命名。
- 两个构建编译同一份源码（`common/src/main/java`）与语言文件，只有模组元数据、Mixin 兼容级别和实体逐刻同步的实现分开。
- 1.21.11 的适配只分叉必要的部分：`/tick` 命令、`MinecraftServer.processPacketsAndTick(boolean)`、`MinecraftServer.tickChildren(BooleanSupplier)`、`Minecraft.tick()`、`Minecraft.packetProcessor()`、`BlockableEventLoop.runAllTasks()`、`ChunkMap.getChunkToSend(long)`、`ServerLevel.areEntitiesActuallyLoadedAndTicking(ChunkPos)`、`ThreadedLevelLightEngine.waitForPendingTasks`、`PlayerChunkSender.isPending(long)` 与 `ServerCommonPacketListenerImpl.connection` 在两个目标版本里都存在。
- 实体逐刻同步按版本分开：26.3 的 `ServerEntity.sendChanges` 用 `UpdateInterval` 对象判断，1.21.11 用整数间隔和 `SynchedEntityData.isDirty()` 判断；两个版本各有一个 `ServerEntityMixin`。绝对位置、头部朝向和客户端逐刻对齐使用同一套公共代码。
- 1.20.2 及更早没有 `/tick` 命令，混入用的 `processPacketsAndTick` 也不存在。

## 构建缓存位置

Gradle 的用户级缓存没有放在 `C:\Users\<用户名>\.gradle`，而是放在工作区内的 `.gradle-home\`（仓库上一级目录）。原因是所有构建都需要读写这个缓存，放在用户目录下会让每次构建都要求额外授权。

该路径通过用户级环境变量 `GRADLE_USER_HOME` 指定。新开的终端、IDE 会自动继承；已经打开的进程需要重启才会生效。手动构建时也可以临时指定：

```powershell
$env:GRADLE_USER_HOME = "D:\My Game\1.57.MOD\.gradle-home"
```

`.gradle-home\` 全部是下载缓存，删除后下次构建会重新下载；它不在仓库内。若要恢复默认位置，删除该环境变量并把目录内容移回 `%USERPROFILE%\.gradle` 即可。

## 安装

把目标版本的 jar 和 Carpet 一起放入游戏的 `mods` 目录，两个版本不要同时安装。单人游戏会运行集成服务器，因此客户端也需要安装；专用服务器只需装在服务器端。`fabric.mod.json` 已将 Carpet 声明为必需依赖，缺少 Carpet 时不会加载本模组。

## 开发运行

在任一版本目录下执行：

```powershell
.\gradlew.bat runServer
```

26.3 版加载 `libs\fabric-carpet-26.3+v260915.jar`，1.21.11 版加载 `libs\fabric-carpet-1.21.11-1.4.194+v251223.jar`。运行目录是该版本工程下的 `run\`，首次运行会在其中生成测试世界和 `server.properties`，已被 `.gitignore` 排除。

两个版本的运行目录互相独立，不会打开同一个世界。

## 验证

`.\gradlew.bat build` 对两个版本都通过。编译阶段同时确认了所有混入目标在两个映射集里都存在。

两个版本的服务端都已经用开发服务器启动验证过（Fabric Loader、Carpet 与本模组的服务端 mixin 正常加载，世界能生成、服务器能进入 tick 循环）。客户端 mixin 与 Flashback 的逐刻取样尚未在真实客户端里实测；回合状态机（开放 → 领取 → 完成/取消，取消不回退计数）也还没有用真实客户端验证。

单人世界里的检查步骤：

1. `/tick robust true`，正常走动、飞行、放下盔甲架/falling block/display block，或运行红石装置几秒；
2. `/tick robust status`：未配对的客户端刻应为 0；取消轮数只在暂停/关闭时出现；
3. 用 Flashback 录一段，回放时观察实体是否有逐刻闪烁；回放时间轴由 Flashback 控制，不要再按 `status` 的速率设置。

如果聊天栏出现“稳健刻已自动关闭”，说明有一次等待超过了时限，原因写在同一条消息和日志里。把 `status` 的输出与 `logs\latest.log` 里带 `robusttick` 的行发出来即可定位。

## 工程结构

```
robusttick/
├── build.gradle                          根目录：把 build / clean 转发给所有版本
├── settings.gradle                       根目录：自动引入 versions/ 下的每个版本工程
├── gradle.properties                     根目录：聚合构建的 Gradle 设置
├── gradle/version-common.gradle          各版本共用的构建逻辑
├── gradle/wrapper/、gradlew、gradlew.bat 根目录 wrapper（编译任意版本都用它）
├── common/
│   └── src/main/
│       ├── java/com/robusttick/          所有版本共用的 Java 源码
│       └── resources/assets/robusttick/ 所有版本共用的语言文件
├── versions/
│   ├── 26.3/                             26.3 的独立 Gradle 工程
│   └── 1.21.11/                          1.21.11 的独立 Gradle 工程
├── output/                               产物目录（构建生成，不进版本库）
└── README.md
```

根目录的三个构建文件只做汇总：

- `settings.gradle` 把 `versions\` 下每个含 `build.gradle` 的目录登记为一个独立构建。之所以每个版本各自成工程，是因为它们要用不同版本的 Fabric Loom，而两个版本的工具在同一个构建里无法共存；汇总不带来任何源码重复。
- `build.gradle` 把 `build` 和 `clean` 转发给这些工程，所以一条命令就能编译全部版本。
- `gradle\version-common.gradle` 存放各版本完全相同的构建逻辑：共用源码目录、Java 目标版本、模组 ID、产物输出位置。

每个版本目录里剩下的都是该版本特有的内容：

- `build.gradle` — Loom 插件与版本、映射方式、依赖，以及引入 `gradle/version-common.gradle`
- `gradle.properties` — 该版本的游戏、Loader、Loom、模组版本号，`java_version`（Java 目标版本），`remap_jar`（产物是否由 Loom 重映射）
- `settings.gradle` — 工程名，决定产物文件名
- `src/main/resources/fabric.mod.json` — 该版本的模组元数据与版本限制
- `src/main/resources/robusttick.mixins.json` — 该版本的 Mixin 兼容级别（26.3 为 `JAVA_25`，1.21.11 为 `JAVA_21`）与启用的 mixin 列表
- `src/main/java/` — 仅该版本需要的源码；目前只有 26.3 的实体逐刻同步（`ServerEntityMixin`），因为它依赖 26.3 才有的 `UpdateInterval` 抽象
- `libs/` — 该版本的 Carpet 编译依赖，不会打进产物
- `gradlew`、`gradlew.bat`、`gradle/wrapper/` — 该工程自带的 Gradle wrapper，只用于单独编译这一版本

## 增加新版本

1. 复制 `versions\1.21.11`（同为需要重映射的旧版本）或 `versions\26.3`（无映射的新版本）为新目录名，例如 `versions\1.21.10`。
2. 改 `gradle.properties`：`minecraft_version`、`loader_version`、`loom_version`、`java_version`、`remap_jar`，必要时改 `mixin_version` 等依赖版本。
3. 改 `settings.gradle` 里的 `rootProject.name`（决定产物文件名），并把 `libs\` 里的 Carpet 换成对应版本。
4. 改 `src\main\resources\fabric.mod.json` 的 `minecraft` 版本范围与 `java` 要求，必要时改 `robusttick.mixins.json` 的 `JAVA_XX`。

不需要改根目录的文件：`settings.gradle` 会自动发现新目录，下次 `.\gradlew.bat build` 就会一起编译，产物同样写进 `output\`。


## 许可

CC0-1.0。
