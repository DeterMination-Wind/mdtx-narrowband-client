# 构建与安装指南（零补丁独立 Mod）

本 Mod 是 **100% 零补丁独立 Mod**：不需要修改 Mindustry / MindustryX 的任何源码，不需要 `git apply`，编译出的通用 JAR（`.class` + `classes.dex`）放进 `mods/` 即可在原版 v160.8 客户端、MindustryX 客户端与 Android 客户端上运行。

---

## 一、构建 Java Mod（Java 17）

### 1. 编译 JAR

确保本机已安装 JDK 17+，在仓库根目录执行：

```bash
# PC + Android 通用 JAR（推荐，发布用）
gradle jar -Pr8Jar=/path/to/r8-9.5.34.jar -PandroidJar=/path/to/android-36/android.jar

# 仅 PC（产物不含 classes.dex）
gradle jar
```

产物：`build/libs/mdtx-narrowband-client-1.0.0.jar`。

Android 端 Mindustry 只从 JAR 内的 `classes.dex` 加载 Java Mod，因此通用 JAR 会额外执行 `dex` 任务：

- `-Pr8Jar`：D8 所在 JAR（[`com.android.tools:r8`](https://dl.google.com/dl/android/maven2/com/android/tools/r8/)，本项目使用 `9.5.34`）；
- `-PandroidJar`：Android 平台 `android.jar`（Android SDK `platforms/android-36/android.jar`，或官方 `platform-36_r01.zip` 内的 `android-36/android.jar`）；
- 两者也可用环境变量 `R8_JAR` / `ANDROID_JAR` 提供。

若已安装 Android SDK，可直接使用 SDK 自带的 D8 与平台包（与独立 r8 生成的 dex 等效，Release 产物使用 r8 `9.5.34` 构建）：

```bash
gradle jar -Pr8Jar="$ANDROID_HOME/build-tools/34.0.0/lib/d8.jar" \
           -PandroidJar="$ANDROID_HOME/platforms/android-34/android.jar"
```

`dex` 任务使用 `--min-api 21`（Mindustry Android 的 `minSdkVersion`），并对 record、`instanceof` 模式匹配等 Java 17 语法做脱糖（desugaring）；同时启用 `--android-platform-build`，在构建期拦截高于 API 21 的 `java.*` 调用（例如 `List.of`、`Comparator.comparingInt`、`Float.isFinite`）。

默认从 `Zelaux/MindustryRepo` + Maven Central 解析 `arc-core` / `core` / `lz4-java` 编译依赖。若仓库不可达，可直接指向官方 Release 的 Mindustry 160.8 胖 JAR（已内嵌 arc-core 与 lz4-java）：

```bash
gradle jar -PmindustryJar=/path/to/server-release-160.8.jar
# 或环境变量 MINDUSTRY_JAR=/path/to/Mindustry.jar
# 注意：不带 -Pr8Jar/-PandroidJar 时产物仅含 .class，只能用于 PC
```

官方下载：<https://github.com/Anuken/Mindustry/releases/tag/v160.8>（`server-release.jar` 或 `Mindustry.jar`）。

### 2. 运行编解码往返测试

`test/V2CodecRoundTripTest.java` 覆盖 SoA 编解码、1-MTU 分片、绝对坐标自愈与畸形包越界防护（纯 `main()`，无 JUnit）：

```bash
javac -cp "<mindustry-fat.jar>;build/classes/java/main" -d build/test test/V2CodecRoundTripTest.java
java -cp "<mindustry-fat.jar>;build/classes/java/main;build/test" V2CodecRoundTripTest
```

> Linux / macOS 把 classpath 分隔符 `;` 换成 `:`。

预期输出 `ALL HARDENED V2 UNIFIED PROTOCOL TESTS PASSED!`。

---

## 二、零补丁原理

补丁版客户端曾提供两个便利接口，本 Mod 已全部解耦，因此不再需要 `client-v2-hook.patch`：

| 补丁版接口 | 本 Mod 的等价实现 |
| :--- | :--- |
| `NetClient.touchSnapshotTimestamp()` | `Reflect.set(Vars.netClient, "lastSnapshotTimestamp", Time.millis())`，反射写原版私有字段，失败仅降级不崩溃 |
| `NetConnection.v2State` 字段 | `V2Protocol` 内部 `WeakHashMap<NetConnection, ConnectionState>`，随连接对象自动回收 |
| 构造期 `V2Protocol.initClient(this)` | `Mod.init()` + `ClientLoadEvent` 中调用 `V2Protocol.initClient(Vars.netClient)`（幂等） |
| `finishConnecting()` 发送握手 | `WorldLoadEvent` 中由 Mod 主动发送 `"v2:hello"` |

其余全部使用原版公开 API：`NetClient.addPacketHandler` / `addBinaryPacketHandler`、`Call.serverPacketReliable`、`Call.clientBinaryPacketUnreliable`，因此：

- 不会与 MindustryX 内置的 `NetClient` 改动冲突（即使 MindustryX 客户端带有补丁，也只会多一层无害的握手触发）；
- 在纯原版 v160.8 客户端上同样工作，无需任何源码级集成。

---

## 三、PC / Android 安装步骤

### PC 端（Windows / Linux / macOS）

1. 启动 Mindustry（v160.8+），打开 **Mod → 打开 Mod 文件夹**（或直接定位至 `%AppData%\Mindustry\mods\` / `~/.local/share/Mindustry/mods/`）。
2. 将 `mdtx-narrowband-client-1.0.0.jar` 放入该目录并重启游戏。
3. 本 Mod 标记为 `"hidden": true`，重启后即可直连任意原版或 V2 优化服务器。

### Android 端

发布用的通用 JAR 已内置 `classes.dex`（见上文 `dex` 任务），**无需自行转换**：

1. 在 Android 端 Mindustry 中点击 **Mod → 导入 Mod → 导入文件**，选中 `mdtx-narrowband-client-1.0.0.jar`；
2. 导入成功后重启游戏即可。

Android 端的 `Mods.loadMod` 使用 `DexClassLoader` 加载 JAR 内的 `classes.dex`，因此缺少该文件时会报 `ClassNotFoundException: mindustryX.features.net.v2.V2ClientMod`。如果你是自己构建的 JAR，请确认打包时带了 `-Pr8Jar` 与 `-PandroidJar`。

---

## 四、常见问题排障

- **连服后未触发 V2 协议**：
  1. 确认目标服务端为 `mdtx-narrowband` 且控制台 `config v2ProtocolEnabled` 为 `true`。
  2. 检查客户端日志是否输出 `[V2] MDTX Narrowband client mod initialized (ver=1).` 与 `[V2] Server acknowledged V2 protocol`。
- **日志出现 `[V2] Snapshot keepalive reflection skipped`**：说明当前客户端版本的 `lastSnapshotTimestamp` 字段名不同，V2 同步仍可工作，但快照保活退化为依赖服务端心跳；请提 issue 并附客户端版本。
- **回放录制需求**：若需录制可供未装 V2 Mod 客户端播放的标准回放，可临时禁用本 Mod 或让管理员在服务端执行 `config v2ProtocolEnabled false`。
