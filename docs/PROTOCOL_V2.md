# V2 紧凑协同线缆协议规范（`PROTOCOL_V2`）

V2 协议（D1 纯 Java 配置档）完全承载在 Mindustry 原生 `serverPacketReliable` / `clientPacketReliable` / `clientBinaryPacketUnreliable` 自定义通道之上，**绝不注册新 `Packet` ID**，从而保证与原版 v160.8 100% 混合同服兼容。

---

## 一、握手与能力协商（TCP 可靠通道）

| 方向 | 通道 / 类型 | 载荷格式 | 语义 |
| :--- | :--- | :--- | :--- |
| Client → Server | `serverPacketReliable` / `"v2:hello"` | `"ver=1,caps=delta,soa,quant,dr,batch"` | 客户端加载完世界后主动宣告支持的 V2 协议版本与特性集 |
| Server → Client | `clientPacketReliable` / `"v2:ack"` | `"ver=1,mode=d1,caps=delta,soa,quant,dr,batch"` | 服务端验证版本且 `v2ProtocolEnabled=true` 后激活该连接的 V2 状态并确认 |

- 若服务端未安装 V2 支持或关闭了 `v2ProtocolEnabled`，会忽略 `"v2:hello"` 且不返回 `"v2:ack"`，客户端保持原版协议运行。
- 断连、地图重载（`WorldLoadEvent` / `ResetEvent`）或 `/sync` 时，双端均重置 V2 影子预测器与可见集合状态。

---

## 二、快照帧线缆格式（UDP 不可靠通道 `"v"`）

每个 `"v"` 频道二进制载荷为一个独立的 1-MTU（`<= 1280 B`）V2 帧：

### 1. 帧头
- `byte magic = 0x56`（`'V'`）
- `byte flags`：
  - `bit 0`（`FLAG_COMPRESSED = 1`）：内部是否启用 LZ4 压缩（在 `ArcNetProvider` 之上默认 `compressInner = false`，由传输层 C++20 原生 `liblz4` HC 一次性压缩，避免双重压缩）。
  - `bit 1`（`FLAG_KEEPALIVE = 2`）：空保活心跳帧标志（每 3000ms 无数据时触发，刷新客户端 `lastSnapshotTimestamp` 防止 20 秒断连）。
- 若 `FLAG_COMPRESSED` 置位，紧跟 `int uncompressedLen`（受 `MAX_UNCOMPRESSED_LEN = 32768` 硬上限保护）。

### 2. SoA（Structure-of-Arrays）列式主体布局
为了最大化 LZ4 滑动窗口的字节级重复率，同一帧内所有单位按**字段列**而非逐对象交错排列：

1. `uCount`（本帧单位数量，硬上限 `MAX_UNITS_PER_FRAME = 2048`）
2. **列 1**：`uid[]`（排序后的实体 ID 差分编码）
3. **列 2**：`dirtyMask[]`（每单位 16-bit 脏位掩码）
4. **列 3（仅 `BIT_FULL_SPAWN` 单位）**：`classId`、`typeId`、`teamId` 等静态属性
5. **动态属性列（按掩码按需写出）**：
   - 位置列（`BIT_POS` 差分量化 / `BIT_ABS_POS` 绝对 1/64 格量化）
   - 速度列（`BIT_VEL`）、朝向列（`BIT_ROT`）、合并标志位列（`BIT_FLAGS`：`isShooting` / `updateBuilding` / `spawnedByCore` / `sharedAim`）
   - 瞄准点列（`BIT_AIM`）、血量/护盾列（`BIT_HEALTH`）、武器挂载列（`BIT_MOUNTS`，单单位硬上限 `MAX_MOUNTS_PER_UNIT = 64`）
6. **回退实体区**：`fCount`（硬上限 `MAX_FALLBACKS_PER_FRAME = 2048`），承载 `Player`、`WorldLabel`、`Fire`、`Puddle` 等非标准单位实体（`Fire`/`Puddle` 100% 豁免脏过滤，`WorldLabel` 采用 40 周期兜底哈希过滤）。

### 3. 16-bit 脏掩码定义（`V2EntityCodec`）

| 位（Bit） | 常量名 | 含义 |
| :---: | :--- | :--- |
| `1 << 0` | `BIT_FULL_SPAWN` | 首次出现 / 露头完整静态属性同步 |
| `1 << 1` | `BIT_POS` | 相对影子基准的差分位置更新 |
| `1 << 2` | `BIT_VEL` | 速度向量更新 |
| `1 << 3` | `BIT_ROT` | 朝向角更新 |
| `1 << 4` | `BIT_FLAGS` | 开火 / 建造 / 核心生成等合并布尔标志 |
| `1 << 5` | `BIT_AIM` | 相对单位坐标的瞄准点更新 |
| `1 << 6` | `BIT_HEALTH` | 血量与护盾更新 |
| `1 << 7` | `BIT_MOUNTS` | 武器挂载点角度与开火状态 |
| `1 << 8` | `BIT_ABS_POS` | 绝对量化坐标关键帧（用于 2× 新生重发与每 5 秒滚动自愈） |

---

## 三、抗丢包自愈、1-MTU 分片与 FoW 迷雾

1. **1-MTU 分片**：编码器严格控制每个 `"v"` 帧线缆长度 `<= 1280 B`（单超大回退实体独占帧硬上限 `MAX_SOLO_FALLBACK_FRAME_BYTES = 16000 B`），彻底避免公网 UDP IPv4 分片。
2. **丢包自愈**：
   - 新生/露头单位连续 2 周期以 `BIT_FULL_SPAWN | BIT_ABS_POS` 发送；
   - 在线单位按 5 秒周期滚动发送 `BIT_ABS_POS` 绝对坐标关键帧，自动修正 UDP 丢包导致的航位推算漂移。
3. **FoW 战争迷雾**：
   - **Visible → Hidden**：连续 3 周期按每包最多 `MAX_HIDDEN_IDS_PER_PACKET = 280` ID 分片下发原生 `HiddenSnapshotCallPacket`；
   - **Hidden → Visible**：连续 2 周期以 `BIT_FULL_SPAWN | BIT_ABS_POS` 强制即时露头；
   - **FoW 换队**：连续 3 周期单连接刷新新队伍隐藏 ID 并重置预测器。

---

## 四、事件批处理频道（UDP 不可靠通道 `"e"`）

`V2EventBatcher` 将同一周期内发往同一 V2 连接的高频不可靠事件（特效、音效等）合并打包进单个 `"e"` 频道二进制载荷，大幅削减 UDP 小包 PPS 与包头开销。

---

## 五、客户端安全边界硬上限（防 OOM / 防畸形包）

解码器在读取任何数组或变长块前强制执行 `ensureRemaining()` 校验，并实施以下不可绕过上限：
- `MAX_UNCOMPRESSED_LEN = 32768`
- `MAX_UNITS_PER_FRAME = 2048`
- `MAX_FALLBACKS_PER_FRAME = 2048`
- `MAX_MOUNTS_PER_UNIT = 64`
- 解码异常被隔离捕获并记录日志，绝不导致客户端闪退。
