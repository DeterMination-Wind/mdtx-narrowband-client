# 构建、源码集成与多端安装指南

本指南涵盖两种使用方式：**独立 Mod 构建安装**（适用于原版 PC / Android 客户端）与 **MindustryX 客户端源码级集成**（推荐，包含 `NetClient.touchSnapshotTimestamp()` 完整钩子）。

---

## 一、独立 Java Mod 构建（Java 17）

### 1. 编译 PC 端 JAR
确保本机已安装 JDK 17+，在仓库根目录执行：
```bash
gradle jar
```
生成的 Mod 文件位于 `build/libs/mdtx-narrowband-client-1.0.0.jar`。

### 2. 运行编解码往返单元测试
`test/V2CodecRoundTripTest.java` 验证了 SoA 编码/解码、1-MTU 分片、绝对坐标自愈与畸形包越界防护，可在配置 Mindustry `core` 与 `lz4-java` classpath 后直接运行。

---

## 二、MindustryX 客户端源码级集成（推荐）

若您正在维护或自编译 MindustryX 客户端：

1. 将本仓库 `src/mindustryX/features/net/v2/` 完整拷贝至 MindustryX 根目录 `src/mindustryX/features/net/v2/`。
2. 在 MindustryX `work/` 子仓库应用精简客户端补丁 `patches/client-v2-hook.patch`：
   ```bash
   cd /path/to/MindustryX/work
   git apply /path/to/mdtx-narrowband-client/patches/client-v2-hook.patch
   ```
   该补丁仅包含 2 个文件的最小钩子：
   - `core/src/mindustry/core/NetClient.java`：构造期调用 `V2Protocol.initClient(this)`、新增 `touchSnapshotTimestamp()` 刷新快照保活时间戳、`finishConnecting()` 发送 `"v2:hello"`、`reset()` 调用 `V2Protocol.onClientReset()`。
   - `core/src/mindustry/net/NetConnection.java`：新增 `public transient @Nullable Object v2State;` 与 `bwSyncState`。
3. 正常执行 `./gradlew :desktop:dist` 或 `./gradlew :android:assembleRelease` 构建即可。

### 构建前自动应用补丁（`applyMindustryxPatch`）

本仓库在 `build.gradle` 中内置 `applyMindustryxPatch` 任务，并已挂到 `compileJava` 之前；配置好 MindustryX 源码目录后，`gradle jar` 会自动把补丁打到正确位置，无需手工 `git apply`：

```bash
# 方式 1：命令行参数
gradle jar -PmindustryxPath=/path/to/MindustryX

# 方式 2：仓库根目录 gradle.properties
#   mindustryxPath=D:/code/MindustryX

# 方式 3：环境变量
export MINDUSTRYX_PATH=/path/to/MindustryX
```

行为说明：
- 路径既可以是 MindustryX 根目录，也可以直接是 `work/` 子仓库；存在 `<path>/work/core` 或 `<path>/work/.git` 时自动落到 `work/`（补丁内路径以 `work/` 为根）。
- **幂等**：已应用过（`git apply --reverse --check` 通过）会直接跳过；未配置 `mindustryxPath` 时也安全跳过，不影响独立 Mod 构建。
- 直接应用失败时自动尝试 `git apply --3way`；仍失败则中断构建并打印 git 原始输出，提示源码版本不匹配。
- 该任务只负责打补丁，源码集成时仍需把 `src/mindustryX/features/net/v2/` 拷贝到 MindustryX 源码目录（补丁中的 `import mindustryX.features.net.v2.*` 依赖它）。

---

## 三、PC / Android 安装步骤

### PC 端（Windows / Linux / macOS）
1. 启动 Mindustry（v160.8+），打开 **Mod → 打开 Mod 文件夹**（或直接定位至 `~/.local/share/Mindustry/mods/` / `%AppData%\Mindustry\mods\`）。
2. 将 `mdtx-narrowband-client-1.0.0.jar` 放入该目录并重启游戏。
3. 本 Mod 标记为 `"hidden": true`，重启后即可直连任意原版或 V2 优化服务器。

### Android 端
Mindustry Android 端要求 Java Mod 内含 `classes.dex`：
1. 使用 Android Build Tools 的 `d8` 将编译产物中的 `.class` 文件转为 `classes.dex`（`--min-api 14`），并与 `mod.hjson` 重新打入 `.jar`。
2. 在 Android 端 Mindustry 中点击 **Mod → 导入 Mod → 导入文件** 选中该 `.jar` 并重启即可。

---

## 四、常见问题排障

- **连服后未触发 V2 协议**：
  1. 确认目标服务端为 `mdtx-narrowband` 且控制台 `config v2ProtocolEnabled` 为 `true`。
  2. 检查客户端日志是否输出 `[V2] MDTX Narrowband client mod initialized (ver=1).` 与 `[V2] Server acknowledged V2 protocol`。
- **回放录制需求**：若需录制可供未装 V2 Mod 客户端播放的标准回放，可临时禁用本 Mod 或让管理员在服务端执行 `config v2ProtocolEnabled false`。
