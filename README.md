# RobustTick

Minecraft 26.3 与 1.21.11 的 Carpet 附属模组。它把服务器刻与客户端刻变成一对齿轮：每一刻严格一比一交替，并且只有在这一刻可能改变世界的全部运算——包括原版放在 tick 之外异步处理的区块读取与生成、光照、实体载入、POI、方块与实体同步、以及本刻调度出去的区块写盘——都结束、客户端也处理完本刻的包之后，服务器才把这一刻的数据发出去并等待客户端跑完对应的那一客户端刻。刻速不做任何预设：客户端每帧固定跑十个刻，服务器跟着它走，每个客户端刻恰好包含一个服务器刻，帧率（每秒画面数）等于刻率除以十。录制与回放的时间轴由 Flashback 决定，本模组不写时间戳、不规定回放速率。

## 行为

每一刻执行原版完整的处理流程，包括网络包、区块、实体、方块实体、计划刻、命令与函数等。刻结束时，稳健刻把原版放在 tick 之外、异步执行的收尾工作全部做完，再逐项核对结果，而不是只看队列计数：

- 每个玩家视野环内的区块不仅票据等级到了，而是已经生成、解析、光照并达到可发送状态（`ChunkMap.getChunkToSend` 能取出它）；玩家在刻内被函数或命令传送后，屏障会先补跑 `ServerChunkCache.move`，把模拟距离的票据中心移到服务端的新位置，再由 `ChunkMap.tick` 更新视野环，所以新视野环立即进入票据和待发送状态，而不是等到下一 tick；
- 每个玩家模拟距离内、在本刻开始前已经加载并 entity-ticking 的区块，实体保持加载并且正在 ticking（`ServerLevel.areEntitiesActuallyLoadedAndTicking`），不是只看区块票据等级；本刻内才因玩家移动进入模拟距离的区块属于下一 tick，不会让屏障停在模拟距离边界上等它的实体加载；
- 光照队列、`ThreadedLevelLightEngine` 的 `lightTasks`/调度标志、POI 队列、区块系统的主线程队列和区块卸载/及时保存工作都处理完；
- 客户端侧：服务器把玩家视角内还没送达的区块分批推给客户端，并等客户端对每一批的确认。确认是网络层的，只说明包到了客户端；真正的“应用”发生在客户端领刻之前：它看到本刻结束标记后会再清一次包队列，把包括区块在内的本刻包全部应用、把包排的任务执行完，才跑自己的刻。所以录到的是应用之后的状态，客户端处理慢也只会让服务器多等，不会和下一轮的服务端抢。
- 屏障等待期间只处理区块确认和 keepalive；玩家的移动、攻击、物品使用和命令包会被推迟到下一 tick 的开头，按到达顺序执行，不会在两次 tick 之间改世界。

开启稳健刻时，原版按“本刻还有没有剩余时间”决定做多少的维护工作（区块卸载、及时保存、POI tick）不再被跳过，因此这些工作也在各自的上限内完整执行。

**有集成客户端（单人）时**，一刻的顺序固定为：跑刻 → 补跑玩家追踪 → 循环补齐异步工作（区块/光照/实体/POI、区块写盘、区块传输，直到一整轮不再启动新工作）→ 只在固定点之后做刻末同步（非玩家实体的整套状态、实体 tick 造成的方块和方块实体变更、绝对状态）→ flush 连接 → 发送该刻的结束标记并再次 flush → 开一个新轮次等客户端跑完 → 才允许进入下一刻。客户端不能自己开刻：每次 `Minecraft.tick()` 开始前都必须等到服务器既开了轮次、又收到了该轮次的结束标记；看到标记后它还会再清一次包队列（应用包并执行这些包排的任务），然后才领取这一刻，所以客户端跑这一刻时看到的已经是这一刻的数据，而不是上一刻的。结束标记只说明该刻的包已经全部过连接；正是领刻前的第二次清队列把“包到了”变成“包用上了”。暂停、冻结、世界卸载或等待没有拿到轮次时，客户端会取消这个 tick，而不是跑一个没有服务器刻对应的未配对 tick 让 Flashback 录进去。

每一轮是一个状态机（让客户端跑、客户端已领取、已完成、已取消），不是两个可以在事后加减的计数。服务器只等“已完成”或“已取消”；客户端只能领取“开放”的轮次。取消不会回退计数，也不会留下一个可以少等一轮的空洞。客户端领取后服务器必须等它完成，暂停或关闭不会把已经开始的客户端刻切成两半。

循环本身**不额外等待**：原版那一段固定的帧间等待被去掉（用一个无限冲刺预算，只去掉等待，不改变一刻做什么），也没有用别的东西替代；上一刻的客户端跑完，下一刻立刻开始。客户端每帧固定跑十个刻、每个刻都等一个服务器轮次，所以一帧要跨十个服务器刻，**帧率等于刻率除以十**（20 tps 对应 2 fps，100 tps 对应 10 fps），而实际刻率完全取决于“这一刻的运算 + 刻末同步 + 延后工作补齐 + 区块写盘 + 区块传输 + 客户端往返”需要多久：机器快就快、机器慢就慢，一刻始终只对应一刻。配置的 `/tick rate` 不参与这个节奏；`/tick robust status` 只是诊断工具，不规定回放速率。录制与回放的时间轴完全由 Flashback 决定。

**实体精度**：两个版本在稳健刻开启期间都会把每个被追踪的非玩家实体的同步整体推迟到服务器刻结束之后：位置、朝向、头部朝向、速度、着地、metadata、乘客和装备都在同一个刻末点发送，而不是在原版那个“实体还没 tick”的中途点。实体 tick 造成的方块和方块实体变更也在同一刻末广播，不再等到下一刻开头。随后再发一个绝对状态包（位置、身体朝向、速度、着地），只有相对上一次发送发生变化时才发，并在移动停止后再补一拍相同状态，用来取消客户端残余插值。静态实体在第一次发送和这一拍收尾后不再占包；移动实体仍每刻发送，因为每刻的终点确实不同。玩家实体保持原版同步，避免和本地玩家的客户端预测互相拉扯。**block/item/text display 实体也参与刻末同步，但不发绝对状态包**：它们的 vanilla `ServerEntity.sendChanges` 同样被推迟到刻末，位置、朝向和 metadata 都描述刻末状态；如果再发一次绝对定位，上万 display 的场景会多出一倍的包，所以 display 只保留这一条同步路径。客户端收到包时只记录本刻目标；在 `Minecraft.tick()` 返回、录制取样之前，把逻辑位置设成该目标，并把上一刻位置留在渲染用的旧位置字段里。这样 Flashback 每刻取到的是服务器刻末位置，而渲染帧画面仍在相邻两刻之间正常插值。本地玩家仍由客户端预测，不做特殊处理。

**没有集成客户端时**（无头服务器、Carpet 假玩家、只有网络客户端）：屏障只做服务器侧的补齐与核对，没有人等待，sprint 仍然保持，因此服务器会以 CPU 允许的最快速度运行；这不会阻塞服务器，也不是 1:1 场景。假玩家和网络客户端不参与 1:1。

稳健刻不修改 `/tick rate`。客户端必须安装本模组，并且必须是单人本地存档的内存连接，才能参与 1:1；专用服务器上的普通网络客户端不参与（避免一个无响应客户端把服务器卡住）。

失败处理只有一种：**不允许“不等客户端就继续”**。服务器等客户端刻、准备阶段（补齐异步工作与传输区块）、或本刻调度的区块写盘，任何一项超过 300 秒仍未完成，稳健刻会自己关闭，在聊天栏和日志里说明当时在等什么，然后游戏按原版方式继续。长时间等待期间日志每 10 秒报告一次还在等哪一项。三项使用同一个 300 秒上限，避免“慢但仍在推进”的生产场景被不同阶段的时限误杀。

暂停与冻结按“两边都不跑世界刻”处理：客户端在每帧末尾发布自己的暂停状态；服务器在等轮次时看到它，就把还开着的轮次取消（记为取消，不退出模式），并停掉无限冲刺、进入低功耗等待，所以暂停多久都不会撞 300 秒超时，也不会把 CPU 烧满。解除暂停后从下一个轮次继续。冻结同理；`/tick step` 在稳健刻开启期间会被拒绝，因为单步会让服务器走一刻而客户端不走，录像会缺刻。

第一次开启稳健刻、或其间走进新地形时，视野环需要完整加载并传输，游戏会停顿到这些工作完成——这是“等加载完再继续”的直接结果，不是卡死。



## 命令

| 命令 | 作用 |
|---|---|
| `/tick robust true` | 开启并保持稳健刻，直到手动关闭或服务器停止 |
| `/tick robust false` | 关闭稳健刻，客户端刻不再等待服务器刻 |
| `/tick robust status` | 报告已开的服务器轮数、已完成的客户端刻数、取消轮数、未配对的客户端刻数、每轮各阶段耗时和客户端等待/应用耗时 |

`status` 只用于诊断。服务器轮数应等于“已完成客户端刻 + 取消轮”；未配对客户端刻必须为 0，录制才是干净的一比一序列。每轮耗时会列出实体同步、延后运算、写盘、地形、flush、等客户端各占多少毫秒，另有一行报告客户端自己等轮次和应用包的累计时间；哪一项变大，瓶颈就在哪一项。这个命令不决定、也不建议回放速率；回放由 Flashback 自己的时间轴决定。

权限沿用原版 `/tick` 的管理员权限。已经关闭时再次执行 `false` 不会有副作用。

## 与其他刻控制的关系

- `/tick freeze` 和单人游戏暂停优先：冻结或暂停期间不开轮次、双方都不跑世界刻，也不会强制补客户端刻；解除后从下一个轮次继续。`/tick step` 在稳健刻开启期间被拒绝，因为单步会推进服务器刻而不产生客户端刻，录像会缺一刻；先关闭稳健刻再单步。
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
- 两个构建编译同一份源码（`common/src/main/java`）与语言文件，只有模组元数据、Mixin 兼容级别和少量随版本变化的包处理代码分开。
- 1.21.11 的适配只分叉必要的部分：`/tick` 命令、`MinecraftServer.processPacketsAndTick(boolean)`、`MinecraftServer.tickChildren(BooleanSupplier)`、`Minecraft.tick()`、`Minecraft.packetProcessor()`、`BlockableEventLoop.runAllTasks()`、`ChunkMap.getChunkToSend(long)`、`ServerLevel.areEntitiesActuallyLoadedAndTicking(ChunkPos)`、`ThreadedLevelLightEngine.waitForPendingTasks`、`PlayerChunkSender.isPending(long)` 与 `ServerCommonPacketListenerImpl.connection` 在两个目标版本里都存在。
- 实体绝对状态同步使用同一套公共代码：`RobustTick.sendAbsoluteState` 比较每个实体的位置、朝向、头部朝向、速度和 on-ground，只在变化时发送。原先按版本强制每刻 `sendChanges` 的 `ServerEntityMixin` 已移除，metadata 回到原版 dirty 机制。display 实体不进入绝对状态包，但它们的 vanilla `sendChanges` 同样被 `ServerEntitySyncMixin` 推迟到刻末，因此位置、朝向和 metadata 仍然描述刻末状态；26.3 额外用 `ClientPositionSyncMixin` 捕获 `ClientboundEntityPositionSyncPacket`，避免 display 的位置目标只经过原版插值而不进入客户端刻末应用。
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

26.3 服务端已经在开发服务器上启动验证：Fabric Loader、Carpet 与本模组的服务端 mixin 正常加载，世界能生成、能进入 tick 循环；`/tick robust true`、`/tick robust status`、`/tick step` 被拒绝都在服务端实测过，带一个被追踪实体时也没有异常。1.21.11 目前只做了编译验证。客户端 mixin、10 刻/帧、暂停取消、刻末实体同步与区块写盘等待尚未在真实客户端里实测；真实客户端的回合状态机（开放 → 领取 → 完成/取消，取消不回退计数）也还没有验证。

已知边界情况：只有本刻开始前已经加载并 entity-ticking 的区块才要求实体加载完成；本刻内才进入模拟距离的区块归下一 tick，不会让屏障停在边界上。如果仍然出现某个出生点或边界区块一直等到 300 秒，请把 `status` 和 `logs\latest.log` 里带 `robusttick` 的行发出来，那说明该区块在 tick 开始时已被判定为 ticking、但实体加载本身没有完成。

单人世界里的检查步骤：

1. `/tick robust true`，正常走动、飞行、放下盔甲架/falling block/display block，或运行红石装置几秒；
2. 看日志里 `Robust tick client` 那一行的“帧/秒”和“刻/秒”，比例应为 1:10（20 tps 约 2 fps，100 tps 约 10 fps）；
3. 按 Esc 停一分钟再回来：聊天栏不应出现“稳健刻已自动关闭”，`status` 里只应看到取消轮数增加；
4. `/tick step` 应被拒绝并给出说明；`/tick freeze` 与解冻应正常；
5. 放一个下落中的方块并录一小段，回放时方块落点和实体位置应在同一刻；
6. `/tick robust status`：未配对的客户端刻应为 0；每轮耗时的“写盘”“等客户端”应能反映当时的瓶颈。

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
- `src/main/java/` — 仅该版本需要的源码；目前是移动/速度包读取的版本差异（`ClientMoveEntityMixin`），因为 26.3 与 1.21.11 的包字段布局不同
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
