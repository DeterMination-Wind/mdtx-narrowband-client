# MDTX Narrowband（MDTX 带宽优化）客户端 Mod（`mdtx-narrowband-client`）

轻量级、**纯 Java、零原生依赖、零补丁**的 Mindustry v160.8 / MindustryX 客户端配套 Mod，与 [`mdtx-narrowband`](https://github.com/DeterMination-Wind/mdtx-narrowband) 协同工作，在多人联机高单位负载场景下将实体同步带宽再削减至原版的 **12% ~ 15%（降幅 -85% ~ -88%）**，UDP 包频（PPS）降低约 **-88%**。

> 直接编译出一个 JAR 丢进 `mods/` 即可，**不需要修改或重编译任何客户端源码，不需要打补丁**。

---

## 核心优势

- **`"hidden": true` 无感兼容任意原版服**：不修改任何内容注册表，绝不调用 `Net.registerPacket`，装有本 Mod 的玩家可像未装 Mod 一样自由连接**任何原版 v160.8 服务器**。
- **零补丁独立 Mod**：只使用原版公开 API，快照保活时间戳通过反射写入（`lastSnapshotTimestamp`），连接状态存放在 Mod 自己的弱引用表里，因此原版客户端与 MindustryX 客户端都能直接安装，无需任何源码补丁。
- **自动无感握手与混合同服**：
  - 连接支持 V2 的 `mdtx-narrowband` 时，客户端在进图完成后自动发送 `"v2:hello"`，服务端回复 `"v2:ack"` 即无缝切换至 V2 紧凑协议；
  - 连接不支持 V2 的普通/原版服务器时，服务端静默忽略 `"v2:hello"`，客户端自动保持 100% 原版同步流程；
  - 同一台优化服内，装了本 Mod 的玩家与未装 Mod 的原版玩家可**同服共存、互不干扰**。
- **跨平台零原生依赖**：纯 Java 17 实现，完整支持 **PC 原版客户端**、**MindustryX 桌面客户端**与 **Android 客户端**（通过 dex 打包即可安装）。
- **公网抗丢包与防恶意包加固**：
  - 严格 1-MTU（≤ 1280 B）分片零 IPv4 分片；
  - 新生成单位 2× 重复发送 + 每 5 秒 `BIT_ABS_POS` 绝对坐标滚动自愈，抵抗公网 UDP 丢包；
  - FoW 战争迷雾支持 Visible→Hidden（3× 分片清除）与 Hidden→Visible（2× FullSpawn 露头）；
  - 全链路严格边界校验（`uncompressedLen <= 32768`、`uCount/fCount <= 2048`、`mCount <= 64`），杜绝畸形包导致 OOM 或崩溃。

---

## 实测带宽与包频收益

| 客户端类型 | 实测出站带宽降幅 | UDP 包频（PPS）降幅 | 单包大小上限 |
| :--- | :---: | :---: | :---: |
| 原版 v160.8 客户端（连接原版服） | 基准（0%） | 基准（0%） | 存在 > 1472 B 分片 |
| 原版 v160.8 客户端（连接 `mdtx-narrowband`） | -47% 左右 | -73% 左右 | ≤ 1280 B（零分片） |
| **安装本 Mod（连接 `mdtx-narrowband`）** | **-85% ~ -88%** | **-88% 左右** | **≤ 1280 B（零分片）** |

---

## 下载

- [**mdtx-narrowband-client-1.0.0.jar**](https://github.com/DeterMination-Wind/mdtx-narrowband-client/releases/latest) — 直接放入 `mods/` 即可（PC 端）
- `SHA256SUMS` — 校验和

---

## 快速构建与安装

```bash
gradle jar
# 产物：build/libs/mdtx-narrowband-client-1.0.0.jar
```

PC 端直接把 JAR 放进 Mindustry `mods/` 目录；Android 端用 `d8` 转成含 `classes.dex` 的 JAR 后导入。**无需任何源码补丁或重新编译客户端。**

编译依赖走公共 Maven 仓库；网络不可用时可用官方 Mindustry 160.8 胖 JAR 作为本地 classpath：

```bash
gradle jar -PmindustryJar=/path/to/server-release-160.8.jar
```

详细步骤与零补丁原理见 [`docs/BUILD_AND_INSTALL.md`](docs/BUILD_AND_INSTALL.md)。

---

## 已知权衡与注意事项

1. **1/64 格坐标量化精度**：V2 帧将单位坐标量化至 1/64 格（`0.125 px`）以最大化 LZ4 压缩率，肉眼几乎不可感知，且每 5 秒通过 `BIT_ABS_POS` 绝对坐标自愈消除累积误差。
2. **回放（`ReplayController`）兼容性**：V2 实体同步走二进制自定义频道 `"v"` 而非原版 `EntitySnapshotCallPacket`。若需录制与未装本 Mod 客户端通用的原始 MindustryX 回放文件，可在联机前临时在服务端关闭 `v2ProtocolEnabled` 或禁用本 Mod。
3. **快照保活（`lastSnapshotTimestamp`）**：V2 帧不经原版 `EntitySnapshotCallPacket`，Mod 会通过反射刷新原版私有的 `lastSnapshotTimestamp` 以维持保活；若未来版本改名字段，仅记录一条 debug 日志并退化为依赖服务端心跳，不影响同步正确性。

---

## 文档索引

- [V2 线缆协议完整规范](docs/PROTOCOL_V2.md)
- [独立构建与多端安装指南（零补丁）](docs/BUILD_AND_INSTALL.md)
