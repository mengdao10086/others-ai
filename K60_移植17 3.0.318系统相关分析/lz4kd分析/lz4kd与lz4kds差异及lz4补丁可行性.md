# K60 标准 LZ4 与 LZ4KD / LZ4KDS 的源码级差异及补丁可行性分析

- 分析日期：2026-11-18
- 目标内核：`5.10.257-android12-9-Kirara-26Y08Alkane-nemo`（GKI android12-5.10 定制，clang 18 + LTO/CFI）
- 公开源码基线：`NetizenNemo/android_gki_kernel_5.10_common` @ `android12-5.10`（SUBLEVEL=245；运行内核为 257，存在未推送本地补丁）
- LZ4KD/LZ4KDS 源码基线：`whitewhale0612/android_kernel_common_oneplus_sm8750-C16`，tag `v3.5` = `cdb8a029f30b8cd4fa56d05af3766f09abeb3a28`；LZ4KD port 提交 `a276cf10e7d122d89ef6ac0d44a6057de0b1185d`（2026-08-07）；LZ4KDS 命名/限制文档提交 `5d6a242c375e656097504b02a2cb613ae090028e`（2026-08-26）。该仓库默认分支是空壳，内核内容在 tag/commit 中
- 前序结论只读引用：`lz4等级自定义分析/lz4等级可行性.md`（K60 二进制侧：`crypto/lz4.c` 调 `LZ4_compress_default`、acceleration 写死 1、无 `lz4hc-*` 注册）
- 方式：只读分析（源码、提交、GitHub API、公开资料）；**未编译、未刷机、未实测压缩率/吞吐**
- 素材：`lz4kd分析/源码/k60/`（K60）、`源码/oneplus_sm8750-C16/`（Crystal v3.5）、`源码/华为_bengal/`（华为 LZ4KD+SDDC 原始实现转存）、`源码/溯源/`（LZ4K、OPPO、openEuler、NEON、注册模块）

---

## 一、一句话结论

**LZ4KD 是华为 2022 年基于 LZ4K 码流家族的独立 LZ 系 codec（D = delta，块格式与标准 LZ4 完全不同）；LZ4KDS 不是第三个 codec，而是 Crystal 2026 年对「LZ4KD + SDDC」的命名。K60 的标准 LZ4 只能补到 NEON 解压、acceleration 旋钮、lz4hc 注册/等级这些外围项；LZ4KD 的普通/delta 码流和 SDDC 去重收益必须换 codec 或改 zram 数据面，不能靠改 `crypto/lz4.c` 拿到。**

---

## 二、结论速览

| 问题 | 结论 |
|---|---|
| LZ4K 是什么 | 华为 2020 年自研的 “LZ HUAWEI” 专有码流 codec，API `lz4k_encode/decode`，块大小 4–64 KiB；不是 LZ4 分支；未找到 OpenHarmony 主线/Linux upstream 包含它的证据 |
| LZ4KD 是什么 | 华为 2022 年的 LZ4K 演进版，D = delta；普通模式固定 4 KiB 块，新增 `lz4kd_encode_delta/decode_delta`；仍是独立码流，不兼容标准 LZ4 |
| LZ4KDS 是什么 | Crystal（whitewhale0612）2026 年的命名：`LZ4KD + SDDC`；没有独立 `lz4kds` codec，底层仍是 LZ4KD 码流 + Crystal 的 REF/ALIAS/DELTA 表示层 |
| 与标准 LZ4 互通 | 不互通。LZ4 是 token + 2 字节 offset；LZ4K/KD 是 1 字节块头 + 24-bit tag。LZ4KD 普通 4 KiB 与 LZ4K 4 KiB 大概率同格式，delta 只能由 `lz4kd_decode_delta` 解 |
| K60 能补到的 | NEON 解压（可独立移植）、acceleration 旋钮（收益为负/中性）、lz4hc 后端注册（配置或小模块）、lz4hc 等级（20–30 行） |
| K60 拿不到的 | LZ4KD 的块格式/算法、LZ4KD delta、SDDC alias/dedup、LZ4KDS 的压缩率；这些必须换 codec 或改 zram |
| 推荐 | 先做 lz4hc 注册模块 + NEON 解压 PoC 并实测；LZ4KD/SDDC 只作为独立项目评估，不直接移植 Crystal v3.5 |

---

## 三、证据等级与边界

本文把结论分成四档：

- **确证**：源码原文、提交、Kconfig/Makefile 可直接复核。
- **旁证**：作者 README、社区模块说明、邮件列表；方向可信，但未独立复现。
- **推断**：由源码结构或命名推出，未找到直接文本。
- **未找到**：没有可靠来源，明确写出，不编造。

两个必须提前说明的边界：

1. **运行内核与公开源码不完全一致**。公开仓库 SUBLEVEL=245，运行内核是 257；前序报告已确认 Nemo 有未推送的 zstd 等级补丁。K60 的 `CONFIG_CRYPTO_LZ4HC` 状态、`zram.ko` 的构建配置，本文沿用前序报告的二进制证据，但本源码树只能证明“代码存在、配置未开”。
2. **本文没有编译和实测**。所有吞吐/压缩率数字，除注明“作者自测”的外，都是源码推断或未量化；补丁工作量为按代码规模的估算，不是工时承诺。

---

## 四、溯源：LZ4K、LZ4KD、LZ4KDS 分别是谁的

### 4.1 时间线

| 时间 | 事件 | 证据 |
|---|---|---|
| 2013–2016 | MediaTek 3.10/3.18 内核存在同名 “LZ4K Compressor by Vovo”，API `lz4k_compress/lz4k_decompress_safe`；与华为 LZ4K 无关 | 旁证；AOSP `kernel/mediatek` 后以 “not used” 删除。本文不把它计入华为谱系 |
| 2020-03-25 | 华为 LZ4K 创建；作者 Aleksei Romanovskii；版本串 `2020.05.07` | 确证：`源码/溯源/hz128_lz4k.h:2-5`、`hz128_lz4k_encode.c:631-640` |
| 2022 | 华为 LZ4KD（版本 `2022.03.20`）+ 华为 SDDC（`drivers/block/zram/sddc`） | 确证：`源码/华为_bengal/lib_lz4kd_lz4kd_encode.c:410-417`、`drivers_block_zram_sddc_sddc.c:1-4` |
| 2023-06/07 | openEuler OLK-5.10 转发 LZ4K zram 补丁（1,798 行），PR 关闭未合入 | 确证：openEuler 邮件列表 v2/v3；Gitee PR !1273/!1277 `merged_at` 为空 |
| 2026-08-07 | Crystal 移植 LZ4KD（提交 `a276cf10`） | 确证：commit API；`crystal_Kconfig:122-132` |
| 2026-08-26 | Crystal v3.6 文档把 `LZ4KD + SDDC` 命名为 `LZ4KDS`，并声明已知读回问题 | 确证：提交 `5d6a242c` 的 README 48-50、62-64 行 |

### 4.2 LZ4K：华为 2020 年的 “LZ HUAWEI”

原始头文件写得很直白：

```text
Copyright (c) Huawei Technologies Co., Ltd. 2012-2020. All rights reserved.
Description: LZ4K compression algorithm
Author: Aleksei Romanovskii aleksei.romanovskii@huawei.com
Created: 2020-03-25
...
\li "LZ HUAWEI" proprietary codec competing with LZ4 - LZ4K_Encode(),
    LZ4K_EncodeWithHistory(), LZ4K_Decode(), LZ4K_DecodeWithHistory()
```

来源：`源码/溯源/hz128_lz4k.h:2-5,20-21`。

关键事实：

- **不是 LZ4 的分支**。它是华为自研的 LZ 系码流，注释明确写 “proprietary codec competing with LZ4”。
- **API 是 `lz4k_*`**：`lz4k_encode`、`lz4k_decode`、`lz4k_encode_state_bytes_min`、`lz4k_version`；头文件 docstring 还列了 history API，部分机型源码包存在 `lz4k_encode_with_history` 变体（旁证，本文未逐文件核验）。
- **块大小 4–64 KiB**：`BLOCK_4KB_LOG2` 到 `BLOCK_64KB_LOG2`，编码器按输入大小选择 4/8/16/32/64 KiB 路径（`源码/溯源/hz128_lz4k_private.h:106-116`、`hz128_lz4k_encode.c:468-587`）。
- **state 基准 16 KiB**（`ENCODE_STATE_BYTES_LOG2=14`）；`BETTER_CR` 多哈希变体使用 2–3 张哈希表，state 更大（`hz128_lz4k_encode.c:35-99`）。
- **发布渠道**：华为设备内核开源包（EMUI/HarmonyOS）。未找到 OpenHarmony 主线或 Linux upstream 包含它的证据；openEuler 2023 年的转发补丁未合入，当前 OLK-5.10 的 `lib/lz4k/` 为 404（OLK-6.6 未逐路径核验）。

**许可证**：LZ4K 的 encode/decode 文件末尾是 `MODULE_LICENSE("Dual BSD/GPL")`（`hz128_lz4k_encode.c:639`），即双 BSD/GPL。头文件里的 “proprietary” 指的是**码流/算法专有**，不是许可证专有；这一点容易误读。

### 4.3 LZ4KD：华为 2022 年的 delta 版

原始头文件：

```text
Copyright (c) Huawei Technologies Co., Ltd. 2022. All rights reserved.
Description: LZ4K compression algorithm with delta compression
...
\li "LZ" proprietary codec competing with LZ4 - lz4kd_encode(),
    lz4kd_encode_delta(), lz4kd_decode(), lz4kd_decode_delta()
```

来源：`源码/华为_bengal/include_linux_lz4kd.h:1-25`。

版本串：

```c
const char *lz4kd_version(void)
{
    static const char *version = "2022.03.20";
    return version;
}
```

来源：`源码/华为_bengal/lib_lz4kd_lz4kd_encode.c:410-417`。

关键事实：

- **D = delta**。不是 dedup，不是 dual；文件头、API、zram 的 `ZCOMP_EXT_DELTA_COMP` 都指向 delta compression。
- **普通模式固定 4 KiB**：`HT_LOG2=12`、`STEP_LOG2=5`、`NR_4KB_LOG2=6`、`BLOCK_4KB_LOG2=12`（`sddc_lz4kd_lz4kd_encode.c:18-21,343-346`）。
- **delta 模式使用 8 KiB 合并窗口**：`HT_LOG2=13`、`OFF_LOG2=13`、`NR_8KB_LOG2=5`；参考流和当前流都必须是 4 KiB 以内的普通压缩流，且在同一 8 KiB 窗口内、参考在前（`sddc_lz4kd_lz4kd_encode_delta.c:12-20,203-223`）。
- **不是基于 LZ4HC**。LZ4HC 是 chain table + 更优解析；LZ4KD 是哈希表 + 贪心匹配，delta 模式最多 4 个候选链（`Q_MAX=4`），不是 HC 的 optimal parser。
- **配套华为 SDDC**：`drivers/block/zram/sddc/sddc.c` 做相似页采样、去重、delta 重压缩；文件头同样是 Huawei 2022（`drivers_block_zram_sddc_sddc.c:1-4`）。

**分发布局**：华为设备源码中，LZ4KD 既可放在 `lib/lz4kd/` + `crypto/lz4kd.c` 作为 crypto 算法，也可放在 `drivers/block/zram/sddc/lib/lz4kd/` 供 SDDC 使用；两条路径的 codec 相同，差别是 crypto 包装是否带 `CONFIG_CRYPTO_DELTA` 扩展。

### 4.4 LZ4KDS：Crystal 的命名，不是第三个 codec

v3.6 README 原文：

```text
- **LZ4KD / LZ4KDS**：`LZ4KD` 是独立的普通压缩算法；原先的
  “LZ4KD + SDDC” 已经独立成为 `LZ4KDS`，当前 4 KiB 构建默认使用
  `LZ4KDS`。`LZ4KD` 和 `LZ4KDS` 是两种不同算法。
```

来源：`5d6a242c.../README.md:48-50`。

v3.6 README 同时给出已知问题：

```text
> [!WARNING]
> `LZ4KDS` 仍存在已知的读回稳定性问题：读回时可能读到错误页或零页，进而导致应用崩溃或
> `system_server` 崩溃。因此不建议在日常使用中启用；表中的 `LZ4KDS` 数据仅供测试参考。
```

来源：`5d6a242c.../README.md:62-64`。

关键事实：

- **v3.5 代码里没有 `lz4kds` 字面量**。`grep -rn "lz4kds"` 在 v3.5 源码中零命中；v3.5 的 `zcomp.c` 只注册 `"lz4kd"`（`crystal_zcomp.c:21-48,163-170`）。
- **v3.5 的 `"lz4kd"` 后端带 delta ops**：`lz4kd_backend_ops` 同时提供 `compress_delta/decompress_delta`（`crystal_zcomp.c:89-160`）。因此开启 SDDC 时，v3.5 的 `"lz4kd"` 实际行为就是 v3.6 所说的 `LZ4KDS`。
- **v3.6 只是文档拆分**：`5d6a242c` 是 docs-only 提交（只改 README.md/README_EN.md），没有改代码。
- **下游代码实现拆分**：`2108282/zram-lz4kds-sddc-houji-6.1` 在 `zcomp.c` 中注册 `"lz4kds"`（带 SDDC）和纯 `"lz4kd"`（delta ops 为 NULL）两个后端；纯后端注释写 “与 lz4kds 拆分对齐 v3.5 语义”。
- **LZ4KDS 不是华为/OPPO 的算法名**。华为源码中零命中；Crystal 的 zram-bench README 自述 “lz4kds 是作者自己内核特有的算法，官方/上游/各厂商都没有”。

**S 的含义**：S = SDDC。Crystal DESIGN 把 SDDC 称为 “resident similarity-deduplication and delta-compression layer”（`sddc/DESIGN.md:5-9`），README 明确写 LZ4KDS = 原先的 “LZ4KD + SDDC”。SDDC 的官方全称在华为源码中没有展开；只能确定它是“相似性 + 去重 + delta”层。

### 4.5 OPPO 的 LZ4K 支线

OPPO/一加官方内核模块里有 `vendor/oplus/kernel/mm/hybridswap_zram/lz4k/`，注册名 `"lz4k"`，构建 `oplus_bsp_lz4k.ko`；没有 `lz4kd`、没有 delta。

- 源码常量与华为 LZ4K 高度一致：`HT_LOG2 12`、`STEP_LOG2 5`、`hash64_5b`（`源码/溯源/oppo_lz4k_compress.c:5-6,224`）。
- 没有华为版权头；`MODULE_LICENSE("GPL")`（`源码/溯源/oppo_lz4k.c:87`）。
- **是否直接派生自华为**：只能算旁证/推断，不能断言授权关系；本文只把它作为“OPPO 用普通 LZ4K、不用 LZ4KD”的证据。

### 4.6 名字含义

| 名称 | 含义 | 证据 | 可靠度 |
|---|---|---|---|
| LZ4K | K 没有公开定义。最合理的推断是 Kirin（首个可见源码包是 Kirin 990/P40 系列，Created 2020-03-25 与 P40 发布只差一天），但没有文本依据 | 源码只写 “LZ4K” / “LZ HUAWEI” | **推断**；不要当确证 |
| LZ4KD | D = delta | 文件头 “with delta compression”、API `*_delta`、zram `ZCOMP_EXT_DELTA_COMP`、Crystal DESIGN “Huawei's LZ4KD delta codec” | **确证** |
| LZ4KDS | S = SDDC（Crystal 对“相似页去重 + delta”层的叫法） | v3.6 README “原先的 LZ4KD + SDDC”；DESIGN 称 SDDC 为 similarity-deduplication/delta-compression layer | **确证（S=SDDC）**；SDDC 全称 **未找到** |

### 4.7 谱系图

```text
[MediaTek/Vovo LZ4K] 2013–2016，同名不同物
  lz4k_compress.c / lz4k_decompress_safe
  ✗ 不计入华为谱系

[华为 LZ4K] 2020-03-25 创建，版本 2020.05.07
  “LZ HUAWEI” proprietary codec competing with LZ4
  API: lz4k_encode / lz4k_decode / lz4k_encode_state_bytes_min
  块大小 4–64 KiB；state 16 KiB 基准
  发布：华为设备内核开源包（EMUI/HarmonyOS），非 OpenHarmony 主线
  openEuler 2023 转发 → PR closed，未合入

        │ 华为 2022 年演进：固定 4 KiB + delta
        ▼

[华为 LZ4KD] 2022-03-20
  API: lz4kd_encode / lz4kd_encode_delta / lz4kd_decode / lz4kd_decode_delta
  普通 4 KiB；delta 8 KiB 合并窗口（ref+current）
  配套华为 SDDC：zram 相似页采样 + alias/dedup + delta

        │ 2026 年 Crystal 移植 + 命名
        ▼

[Crystal LZ4KD] 2026-08-07，commit a276cf10
  drivers/crystalfrostwork/crystal_hybridswap/sddc/lz4kd/*
  Kconfig: “private copy of Huawei's LZ4KD ordinary and delta codec”
  v3.5 注册名仍是 “lz4kd”，带 delta ops

        │ 2026-08-26 文档拆分
        ▼

[Crystal LZ4KDS] 只存在于 Crystal 及其下游
  “lz4kds” = LZ4KD + SDDC 的后端名
  底层码流仍是 LZ4KD；没有独立 lz4kds codec
```

**结论**：LZ4K → LZ4KD 是华为内部的同一码流家族演进；LZ4KD → LZ4KDS 是 Crystal 的命名/封装拆分。把 LZ4KDS 说成“华为算法”或“OPPO 算法”都不准确。

### 4.8 四者一页纸对照

| 维度 | LZ4（标准） | LZ4K | LZ4KD | LZ4KDS |
|---|---|---|---|---|
| 本质 | 通用快速 LZ77 codec | 华为“LZ HUAWEI”专有码流 codec | 华为 LZ4K 的 4 KiB + delta 演进版 | Crystal 的 `LZ4KD + SDDC` 组合名 |
| 算法 | 4 字节哈希、贪心匹配、token/offset | 8 字节哈希、4–64 KiB 块、可选多哈希 BETTER_CR | 8 字节哈希、4 KiB 普通块、delta 4 候选链 | 底层 LZ4KD + SDDC 相似页索引/alias/delta |
| 数据格式 | token + literals + 2 B offset | 1 B 块头 + 24-bit tag | 1 B header 0 + 24-bit tag；delta 13/6/5 位分配 | LZ4KD 码流 + 24 B SDDC delta 头 / alias 头 |
| API | `LZ4_compress_default/fast`、`LZ4_decompress_safe`、dict/stream | `lz4k_encode/decode` | `lz4kd_encode/decode` + `*_delta` | 无 codec API；zcomp 后端名 `lz4kds` |
| 状态 | 16,416 B | 16 KiB 基准 | 普通 8 KiB；delta 32 KiB | codec 32 KiB + SDDC 索引/元数据 |
| 来源 | Yann Collet / upstream LZ4 | 华为 2020，Aleksei Romanovskii | 华为 2022 | whitewhale0612/Crystal 2026 |
| 许可证 | BSD-2-Clause（内核 crypto 封装 GPL） | Dual BSD/GPL | Dual BSD/GPL | Crystal SDDC GPL-2.0-or-later；codec BSD-3/GPL |
| 适用场景 | 通用 zram/EROFS/f2fs，标准格式、生态最广 | 华为设备 zram；比 LZ4 略好的比率/接近速度（社区说法），无 upstream | 华为 zram 的相似页 delta；必须配 SDDC/reference | Crystal Hybridswap 私有 zram；实验性，已知读回问题，不适合通用 |
| 互通性 | 仅 LZ4 | 与 LZ4KD 普通 4 KiB 大概率互通 | 与 LZ4K 4 KiB 大概率互通；delta 只能自己解 | 只能 LZ4KDS 自己解 |

---

## 五、标准 LZ4（K60）源码基线

### 5.1 块格式：token + literals + 2 字节 offset

K60 的 `lib/lz4` 是 Sven Schmidt 的 1.8 一代内核移植（拆分布局：`lz4_compress.c`/`lz4hc_compress.c`/`lz4_decompress.c`/`lz4defs.h`），不是 1.9 的 `lib/lz4/lz4.c` 单文件。

解码主循环：

```c
/* lz4_decompress.c:126-128 */
unsigned int const token = *ip++;
length = token>>ML_BITS;          /* 高 4 bit = literal length */
...
/* lz4_decompress.c:263-266 */
offset = LZ4_readLE16(ip);        /* 2 字节小端 offset */
ip += 2;
match = op - offset;
length = token & ML_MASK;         /* 低 4 bit = match length - 4 */
```

格式常量（`lib/lz4/lz4defs.h:73-77,93-94`）：

```text
MINMATCH 4
WILDCOPYLENGTH 8
LASTLITERALS 5
MFLIMIT (WILDCOPYLENGTH + MINMATCH) = 12
MAXD_LOG 16
MAX_DISTANCE ((1 << 16) - 1) = 65535
```

即：标准 LZ4 块 = 1 字节 token（literal len 高 4 bit、match len-4 低 4 bit）+ 可选 255 扩展 + literals + 2 字节小端 offset + 可选 match 扩展；最小匹配 4 字节，最后至少 5 字节 literal，匹配不能贴近块尾（MFLIMIT=12）；最大回溯 64 KiB。

压缩端每次 `LZ4_compress_fast_extState` 都会先 `LZ4_resetStream`（`lib/lz4/lz4_compress.c:468-473`），所以 zram 的每页压缩都是无历史、无字典的独立块。

### 5.2 API 与状态

K60 已有完整 API，且都导出：

| API | 位置 | 说明 |
|---|---|---|
| `LZ4_compress_fast` | `lib/lz4/lz4_compress.c:503-509` | 带 acceleration 参数，导出 |
| `LZ4_compress_default` | `:511-517` | 内部 `LZ4_compress_fast(..., LZ4_ACCELERATION_DEFAULT=1, ...)` |
| `LZ4_compress_fast_extState` | `:458` | **static**，crypto 层不能直接调 |
| `LZ4_loadDict` | `:775-810` | 字典最大 64 KiB；保存的是指针，不是拷贝 |
| `LZ4_saveDict` | `:836-855` | 把字典拷到安全缓冲区；>64 KiB 截断 |
| `LZ4_compress_fast_continue` | `:857-937` | 外部字典/prefix 模式；导出 |
| `LZ4_compress_HC` | `lib/lz4/lz4hc_compress.c:608-614` | 带 level，导出 |
| `LZ4_compress_HC_continue` | `:716-730` | HC 流式，导出 |
| `LZ4_decompress_safe` | `lib/lz4/lz4_decompress.c:460-467` | 标准块解压，导出 `:709` |
| `LZ4_decompress_safe_usingDict` | `:679-693` | 外部字典解压，导出 `:715` |
| `LZ4_decompress_safe_continue` | `:587-...` | 流式解压，导出 `:713` |

状态大小（`include/linux/lz4.h:58-88,156-157`）：

```text
LZ4_MEMORY_USAGE 14
LZ4_HASHLOG (14-2) = 12
LZ4_HASHTABLESIZE (1 << 14) = 16 KiB
LZ4_STREAMSIZE = ((1 << (14-3)) + 4) * 8 = 16,416 B
LZ4_STREAMHCSIZE = 262,192 B
LZ4_MEM_COMPRESS = LZ4_STREAMSIZE (16,416 B)
LZ4HC_MEM_COMPRESS = LZ4_STREAMHCSIZE (262,192 B)
```

### 5.3 K60 的 crypto/zram 现状

`crypto/lz4.c` 的压缩入口只有一句：

```c
/* crypto/lz4.c:53-57 */
static int __lz4_compress_crypto(...)
{
    int out_len = LZ4_compress_default(src, dst, slen, *dlen, ctx);
    ...
}
```

`lz4_scompress`（`:66-71`）和 `lz4_compress_crypto`（`:73-79`）都转到这个函数；解压 `__lz4_decompress_crypto`（`:81-91`）调 `LZ4_decompress_safe`。注册：

```c
/* crypto/lz4.c:107-130 */
.cra_name        = "lz4",
.cra_driver_name = "lz4-generic",
...
.cra_name        = "lz4",
.cra_driver_name = "lz4-scomp",
```

**acceleration 写死 1**：`LZ4_compress_default` 内部就是 `LZ4_compress_fast(..., 1, ...)`（`lib/lz4/lz4_compress.c:511-517`），crypto 层没有 level/accel 入参。前序报告的二进制反汇编也确认 `mov w5,#1`。

zram 侧是无状态一页进一页出：

- `struct zcomp_strm` 只有 `lock`、`buffer`、`tfm`，没有流状态/字典字段（`drivers/block/zram/zcomp.h:10-16`）。
- `zcomp_compress` 每次传 `PAGE_SIZE`，调 `crypto_comp_compress`（`zcomp.c:115-137`）；`zcomp_decompress` 每次 `dst_len=PAGE_SIZE`（`:139-147`）。
- zram 写路径 `__zram_bvec_write` 调 `zcomp_compress`（`zram_drv.c:1362-1364`）；读路径 `__zram_bvec_read` 调 `zcomp_decompress`（`:1281-1293`）。
- `zcomp_available_algorithm` 用 `crypto_has_comp(comp,0,0)`，不查白名单（`zcomp.c:62-72`）；显示名单只是 `backends[]`（`:17-32`）。
- 同值页（零页/常量页）已由 `page_same_filled` + `ZRAM_SAME` 特判，不进入压缩路径（`zram_drv.c:1352-1357`、读路径 `:1266-1275`）。

**LZ4HC**：`crypto/lz4hc.c` 存在，注册 `lz4hc`/`lz4hc-generic` 与 `lz4hc`/`lz4hc-scomp`（`:108-130`），压缩用 `LZ4_compress_HC(..., LZ4HC_DEFAULT_CLEVEL=9, ctx)`（`:52-56`）。Kconfig `CONFIG_CRYPTO_LZ4HC` 在 `crypto/Kconfig:1821-1828`，Makefile 规则在 `crypto/Makefile:154-155`；但 K60 的 arm64 配置没有任何 `CONFIG_CRYPTO_LZ4HC=y`（`grep` 零命中），运行内核 IKCONFIG 也是 `# CONFIG_CRYPTO_LZ4HC is not set`，而库 `CONFIG_LZ4HC_COMPRESS=y`（前序报告第 31-40 行）。所以是“库在、crypto 注册不在”。

**LZ4HC 等级范围**：K60 头文件是 `LZ4HC_MIN_CLEVEL 3`、`DEFAULT 9`、`MAX 16`（`include/linux/lz4.h:71-73`），`LZ4HC_init` 把 >16 夹到 16、<=0 夹到 9（`lib/lz4/lz4hc_compress.c:368-371`）。前序报告写的 “1–12” 不是这棵树的常量，本文以源码为准。

### 5.4 标准 LZ4 与 LZ4KD 的格式/API 对照

| 维度 | 标准 LZ4（K60） | LZ4K | LZ4KD |
|---|---|---|---|
| 码流家族 | LZ4 block | LZ HUAWEI | LZ HUAWEI |
| 块头 | 无独立头；token 即首字节 | 1 字节 `in_log2 - 12` | 1 字节 `0`（普通/delta 都是） |
| 长度编码 | token 高/低 4 bit + 255 扩展 | 24-bit tag：off/r/nr | 24-bit tag：off/r/nr |
| offset | 2 字节小端，最大 65535 | tag 内 `off_log2` 位 | 普通 12 bit；delta 13 bit |
| 块大小 | 任意（zram 4 KiB） | 4/8/16/32/64 KiB | 普通 4 KiB；delta ref+current ≤8 KiB |
| 状态 | 16,416 B | 16 KiB 基准（BETTER_CR 更大） | 普通 8 KiB；delta 32 KiB |
| 普通 API | `LZ4_compress_default/fast` | `lz4k_encode` | `lz4kd_encode` |
| 字典 API | `LZ4_loadDict` + `LZ4_compress_fast_continue` | 无（history 变体是另一套） | 无；delta 是独立 `lz4kd_encode_delta` |
| 解压 | `LZ4_decompress_safe` | `lz4k_decode` | `lz4kd_decode`；delta 用 `lz4kd_decode_delta` |
| 互通 | 仅 LZ4 | 仅 LZ4K（4 KiB 与 LZ4KD 普通大概率互通） | 普通 4 KiB 与 LZ4K 大概率互通；delta 只能自己解 |

---

## 六、LZ4KD 源码级解剖

### 6.1 普通模式：4 KiB、24-bit tag、8 KiB state

编码入口：

```c
/* sddc_lz4kd_lz4kd_encode.c:399-431 */
int crystal_lz4kd_encode(void *state, const void *in, void *out,
                         unsigned in_max, unsigned out_max,
                         unsigned out_limit)
{
    ...
    m_set(state, 0, 1U << (HT_LOG2 + 1));   /* 每次清零 8 KiB 哈希表 */
    *((uint8_t*)out) = 0;                   /* lz4kd header */
    ...
    return crystal_lz4kd_encode_fast(state, in, out, in_max, out_limit);
}
```

在 Crystal zram 中，普通模式由 `lz4kd_backend_compress` 直接对 4 KiB 原始页调用（`crystal_zcomp.c:108-114`）；delta 模式才接收“参考普通流 + 当前普通流”。两者不是同一个入口。

关键常量：

```c
/* sddc_lz4kd_lz4kd_encode.c:18-27 */
HT_LOG2 = 12;      /* 4096 个 uint16 表项 = 8 KiB */
STEP_LOG2 = 5;     /* 初始 step=32，之后按 ++step>>5 增大 */
crystal_lz4kd_encode_state_bytes_min() = 1U << 15;  /* 32 KiB，兼容 delta */
```

普通编码 `encode_any`（`:335-381`）的块参数：

```c
/* sddc_lz4kd_lz4kd_encode.c:343-346 */
NR_LOG2 = NR_4KB_LOG2;        /* 6 */
OFF_LOG2 = BLOCK_4KB_LOG2;    /* 12 */
```

因此普通模式的 tag 位分配是：offset 12 bit、`r_len-4` 6 bit、`nr_len` 6 bit，共 24 bit；`r_log2 = 24 - (12+6) = 6`。

tag 的构造在 `sddc_lz4kd_lz4kd_encode_private.h:28-49` 有完整注释：

```text
<24bits tag: (off_log2 rOffset| r_log2 rSize|nr_log2 nrSize)>
{nrSize byte}[<nr bytes>]{<rSize byte>}
<rSize byte> 和 <nrSize byte> 序列以 !=255 的字节终止
```

`update_utag` 把 `r_len-4` 放到 `off_log2` 位起；`out_non_repeat` 把 `nr_len` 放到 `off_log2+r_log2` 位起（`sddc_lz4kd_lz4kd_encode.c:39-48,121-148`）。超过 mask 时用 255 连续字节扩展（`out_size_bytes`，`:50-55`）。

匹配搜索：

- 8 字节哈希 `hash64_5b`（乘常数 889523592379，右移取高位），12-bit 表（`sddc_lz4kd_lz4kd_encode.c:310-315`）。
- 初始 step 32，每轮 `r += (++step >> STEP_LOG2)` 跳步（`:353-365`）。
- 找到 4 字节相等后，`repeat_end` 向前扩展匹配；先做 128 字节标量热身，剩余 ≥128 字节时进入 NEON 64 字节异或扫描（`:254-308`）。
- `repeat_start` 向前回退匹配起点（`sddc_lz4kd_lz4kd_encode_private.h:62-70`）。
- literal 用 16 字节块复制（`out_non_repeat` 的 `copy_x_while_total`），输出缓冲区必须有 16 字节级 slack；zram 的 2 页 dst 满足。

普通模式限制（`sddc_lz4kd_lz4kd_encode.c:416-427`）：

- 输入 `in_max` 在 `[NR_COPY_MIN, 1<<12]`，即 16 B–4 KiB。
- `out_max > max(64, min(in_max,out_max)>>6)`，否则直接失败。
- `out_limit` 为 0 或大于 `min(in_max,out_max)` 时，取 `io_min`。
- `nr_encoded_bytes_max(4KB)` 若大于 `out_max`，返回 0（不可压缩）。

解码（`sddc_lz4kd_lz4kd_decode.c:134-194,221-240`）：

- `crystal_lz4kd_decode` 要求输入 `in_max` 在 `2+3` 到 `2<<12`（8 KiB）之间，输出 `out_max` 最多 `1<<12`（4 KiB）。
- 输入首字节是 header，跳过；`decode_4kb` 用 `NR_4KB_LOG2=6`、`BLOCK_4KB_LOG2=12`。
- 特殊路径：`in_max == 8` 时，把 8 字节 pattern 重复填满 4 KiB（`decode_pattern_4kb`，`:196-209`）；这是对整页同 pattern 的快捷表示，不是普通编码器必产物。
- 匹配复制有 16 字节快路径、overlap 慢路径（`out_repeat_overlap`，`:89-111`），并用 `R_COPY_SAFE_2X` 做越界保护。

### 6.2 delta 模式：4 KiB 参考流 + 4 KiB 当前流，8 KiB 合并窗口

delta 入口：

```c
/* sddc_lz4kd_lz4kd_encode_delta.c:182-223 */
int crystal_lz4kd_encode_delta(void *state, const void *in0,
                               const void *in, void *out,
                               unsigned in_max, unsigned out_max,
                               unsigned out_limit)
{
    ...
    if (in0_addr >= in_addr)
        return LZ4K_STATUS_FAILED;
    if (in_addr - in0_addr > (1U << BLOCK_8KB_LOG2) - in_max)
        return LZ4K_STATUS_FAILED;
    ...
    *((uint8_t*)out) = 0;   /* header */
    ...
    ret = encode_any2(state, in0, in, in + in_max, out,
                      out + out_max, NR_8KB_LOG2, ...);
}
```

关键参数：

```c
/* sddc_lz4kd_lz4kd_encode_delta.c:12-20 */
HT_LOG2 = 13;
OFF_LOG2 = 13;   /* 13 for 8KB */
ht_bytes_max() = (1 << 13) * sizeof(uint16_t) = 16 KiB
state = 13-bit ht + 13-bit past_offset = 32 KiB
```

`encode_any2`（`:106-180`）：

- 先用 `update_hash_table` 把参考区（`in0+1` 到 `in`）的 4 字节/8 字节片段填入 hash + past_offset 链。
- 当前流从 `r=in` 开始；`past_offset[s-in0]` 记录同 hash 的前一个位置，形成链。
- 初始 `STEP_LOG2=5`，找不到就跳步；找到后 `utag = s - q`（offset），`repeat_end` 扩展，`repeat_start` 回退。
- `Q_MAX=4`：在当前流内（`q >= in`）最多看 4 个候选；参考区内（`q < in`）可以继续沿链找，直到 `MATCH_MAX=160` 或链空（`:149-166`）。
- `match_max(q,s,r_bytes_max+1)` 先快速判断候选是否能超过当前最佳，再 `repeat_end/repeat_start` 精确比较。

delta 解码（`sddc_lz4kd_lz4kd_decode.c:242-264`）：

- `out0` 是参考流输出起点，`out` 是当前流输出起点；要求 `out0` 非空、`out0 <= out`、`out - out0 <= 4 KiB`。
- 输入 `in_max` 在 `2+3` 到 `8 KiB`，输出 `out_max` 最多 4 KiB。
- `decode_delta` 用 `NR_8KB_LOG2=5`、`BLOCK_8KB_LOG2=13`，即 offset 13 bit、`r_len-4` 6 bit、`nr_len` 5 bit。
- 解码时 `out0` 作为 low bound；offset 可以指回参考区或当前流已输出的部分。

**重要**：delta 的“8 KiB”是参考流 + 当前流的合并窗口，不是 8 KiB 的原始页字典；参考流本身最多 4 KiB。`crystal_sddc_codec_compress_delta` 会把 ref 和 src 拷进一个 8 KiB 的 `delta_window`，再调 codec（`crystal_sddc_codec.c:96-123`）。这满足 codec 的“参考在前、同一窗口”的要求。

**它不是流式 API，codec 本身也不做去重**：LZ4KD 没有 `continue/loadDict` 之类的流式接口，delta 是一次“参考 + 当前”调用；完全相同的页由 SDDC 的 ALIAS 层处理，不是 codec 的职责。这一点是 LZ4KD 与标准 LZ4 字典 API 的关键区别。

### 6.3 与 LZ4K 的关系：同码流家族，不同裁剪

- LZ4K 支持 4–64 KiB 块，编码器按 `in_log2` 选择 `encode4kb/8kb/16kb/32kb/64kb`；还支持 `BETTER_CR` 的 2–3 哈希模式（`源码/溯源/hz128_lz4k_encode.c:35-99,468-587`）。
- LZ4KD 固定 4 KiB 普通块 + 8 KiB delta 窗口，只保留一套快速哈希；它是 ZRAM 场景的裁剪/演进版，不是 LZ4K 的完整实现。
- 两者的 tag 解码核心同源：LZ4K 的 `decode4kb` 用 `NR_LOG2=6`、`BLOCK_4KB_LOG2=12`，tag 读取方式与 LZ4KD 的 `decode` 相同（`hz128_lz4k_decode.c:149-157,197-208`）。
- 因此 **LZ4KD 普通 4 KiB 码流与 LZ4K 4 KiB 码流大概率可以互解**（同样的 header 0、同样的 tag 位分配、同样的终止规则）；但这是源码推断，本文未做互解测试。
- **delta 码流不能**用 LZ4K 的普通解码器解：delta 用 13-bit offset / 5-bit nr，普通解码器按 12/6 解析，tag 位分配不同，必须 `lz4kd_decode_delta`。

### 6.4 不是 LZ4HC

LZ4HC 的实现是 `LZ4HC_compress_generic` + chain table + 更优解析（`lib/lz4/lz4hc_compress.c`），输出仍是标准 LZ4 块。LZ4KD：

- 没有 chain table（普通模式只有一张 12-bit 哈希表；delta 模式是 hash + past_offset 链，但只用于字典候选，不是 HC 的最优解析）。
- 没有 level 参数；只有 `in_max/out_max/out_limit`。
- 输出不是标准 LZ4 块，而是 LZ4K/KD tag 流。

所以“LZ4KD 是基于 HC 的变体”不成立；它是独立的快速 LZ 系 codec。

### 6.5 NEON 只加速匹配扩展，不是完整 codec

`lz4kd_neon.c` 只有 `crystal_lz4kd_repeat_end_neon`：

```c
/* sddc_lz4kd_lz4kd_neon.c:15-49 */
while (end - r >= 64) {
    uint8x16_t d0 = veorq_u8(vld1q_u8(q), vld1q_u8(r));
    ... 4 个 16 字节异或 ...
    if (vmaxvq_u8(diff)) break;
    q += 64; r += 64;
}
```

它只做“两个匹配串的相等长度扫描”，不参与哈希、token 编码、解压。调用点在 `crystal_lz4kd_repeat_end`（`sddc_lz4kd_lz4kd_encode.c:278-282`），条件是 `CONFIG_ARM64 && CONFIG_KERNEL_MODE_NEON`、`may_use_simd()`、剩余 ≥128 字节。Crystal 的 Makefile 对 NEON 文件去掉 `-mgeneral-regs-only` 并加 `-ffreestanding`（`crystal_Makefile:11-15`）。

因此：

- 这段 NEON **不能直接搬到标准 LZ4**，因为标准 LZ4 的匹配扩展循环结构不同；可以单独给 LZ4 写 NEON 匹配扩展，但收益远小于“NEON 解压”，且要实测。
- LZ4KD 的 NEON 只影响压缩速度，不影响压缩率（Crystal DESIGN 明确说“encoded bytes and compression ratio preserved”，`sddc/DESIGN.md:235-241`）。

### 6.6 关键函数/证据表

| 功能 | 文件:行 | 说明 |
|---|---|---|
| 普通编码 API | `sddc_lz4kd_lz4kd_encode.c:399-431` | 4 KiB、header 0、8 KiB state 清零 |
| 普通编码主循环 | `:335-381` | 哈希、跳步、repeat_end、out_tuple |
| tag 格式 | `sddc_lz4kd_lz4kd_encode_private.h:28-49` | 24-bit tag、255 扩展、最大编码尺寸 |
| 普通解码 | `sddc_lz4kd_lz4kd_decode.c:134-194,221-240` | 4 KiB、tag 解析、overlap 复制 |
| delta 编码 API | `sddc_lz4kd_lz4kd_encode_delta.c:182-223` | 参考在前、8 KiB 窗口、32 KiB state |
| delta 主循环 | `:106-180` | past_offset 链、Q_MAX=4、MATCH_MAX=160 |
| delta 解码 | `sddc_lz4kd_lz4kd_decode.c:242-264` | 8 KiB 参数、out0 参考 |
| NEON 扫描 | `sddc_lz4kd_lz4kd_neon.c:15-49` | 64 字节异或块 |
| 状态大小 | `sddc_lz4kd_lz4kd_encode.c:23-27` | 32 KiB（兼容 delta） |
| 格式注释 | `sddc_lz4kd_lz4kd.h:19-26,52-53` | “proprietary format”“only lz4kd_decode” |

---

## 七、LZ4KDS = LZ4KD + SDDC

### 7.1 v3.5 与 v3.6 的命名差异

- v3.5 代码（tag `cdb8a029`）：LZ4KD 只有一个 `"lz4kd"` 后端，`lz4kd_backend_ops` 带 `compress_delta/decompress_delta`（`crystal_zcomp.c:89-160`）；`CONFIG_CRYSTAL_HYBRIDSWAP_SDDC` 默认 y（`crystal_Kconfig:112-115`），默认压缩器是 `"lz4kd"`（`:158-161`）。因此默认构建下，v3.5 的 `"lz4kd"` 就是“LZ4KD + SDDC”。
- v3.6 文档（提交 `5d6a242c`）：把“LZ4KD + SDDC”命名为 `LZ4KDS`，把纯普通压缩命名为 `LZ4KD`；只是文档拆分，代码未改。
- 下游 `2108282/zram-lz4kds-sddc-houji-6.1`：在 `zcomp.c` 里真正拆成 `"lz4kds"`（带 SDDC）和 `"lz4kd"`（delta ops 为 NULL）两个后端（`源码/溯源/downstream_zcomp.c:40-42,155-235`）。

**读法**：看到 v3.5 的 `"lz4kd"`，要确认有没有开 SDDC；看到 v3.6/下游的 `"lz4kds"`，就是带 SDDC 的组合。不要把 v3.5 的 `"lz4kd"` 当成“纯普通压缩”。

### 7.2 SDDC 的四种表示

Crystal DESIGN 定义了四种 slot 表示（`sddc/DESIGN.md:28-36`）：

| 表示 | zram handle/size | 参考 | 含义 |
|---|---|---|---|
| `NONE` | 普通 zsmalloc handle + 精确流大小 | 无 | 普通 zram 对象，可作为候选被观察 |
| `REF` | handle 0、size 0 | 必需 | 一个不可变 reference 的源 slot |
| `ALIAS` | handle 0、size 0 | 必需 | 完全相同的流，字节全部来自 reference |
| `DELTA` | zsmalloc handle + delta wire size | 必需 | 相对 reference 的 delta |

关键设计：

- SDDC 比较/压缩的是**普通压缩流**（或不可压缩时的原始 4 KiB 流），不是解压后的页内容（`DESIGN.md:37-40`）。这与 LZ4KD delta 的输入一致：参考流和当前流都是 zram 会存储的字节。
- `REF` 是 immutable：reference 对象拥有原 zsmalloc handle，记录 stream size、compressor priority、memcg id、cookie `{id, generation}`；ID 可复用，generation 防止 ABA（`DESIGN.md:65-92`）。
- `ALIAS` 不占 payload 字节；`DELTA` 占 delta wire 字节。
- 引用图只有一层：只有普通 `NONE` 源或已有 `REF` 能作为新目标的 reference；`ALIAS`/`DELTA` 不会再被提升为 reference，所以没有 delta-on-delta、没有环（`DESIGN.md:88-92`）。
- reference graph 不跨 reset/初始化持久化（`DESIGN.md:115-121`）。

### 7.3 写、读、写回路径

**写路径**（`DESIGN.md:123-263`，代码 `crystal_sddc.c`）：

1. 普通 store 落盘后，用 slot index + mutation_seq + handle + size + priority 生成 job key；只把 slot index 入队，pending bitmap 做 latest-state 合并。
2. 观察 worker 在 slot 锁内抓取当前对象，释放锁后计算三个哈希：完整流的 exact hash、前 16 字节 hash、后 16 字节 hash。
3. 先查 exact index（最多 8 个候选）；没有 exact alias 命中，再合并 head/tail sample 候选（最多 16 个）。
4. exact alias：比较完整流，提升源为 `REF`，目标提交为 `ALIAS`。
5. delta：源和目标必须同为 raw page 流或同为压缩流；`crystal_lz4kd_encode_delta` 编码；要求目标 > PAGE_SIZE/8、24 字节头 + 至少 8 字节 gain、wire 必须落到更小的 zsmalloc size class、memory limit 允许（`DESIGN.md:216-241`；代码 `crystal_sddc.c:2104-2231`）。
6. 提交时重新校验 job key；任何失败都只放弃本次转换，不影响普通 store。

**读路径**（`DESIGN.md:267-285`；代码 `crystal_sddc.c:3178-3252,3337-3377`）：

- 在 slot 锁内校验 kind、pin reference、把 delta wire 拷到目标页做 staging；释放锁后 restore。
- `REF`/`ALIAS` 直接拷贝 reference 流；如果 reference 是压缩流且需要整页，则 `zcomp_decompress`。
- `DELTA` 校验 24 字节头，调 `zcomp_decompress_delta_borrowed`，得到目标的普通流；如果目标是 raw PAGE_SIZE 就直接拷贝，否则再 `zcomp_decompress` 得到页。
- `-EAGAIN` 表示瞬时 identity/lifecycle 冲突，zram 读路径重试；其他错误返回 I/O error。

**写回路径**（`DESIGN.md:287-313`）：

- 默认 flatten：把 `REF`/`ALIAS`/`DELTA` 还原成普通 zram 流（不是解压成页）再写 ZMS。
- `CONFIG_CRYSTAL_HYBRIDSWAP_SDDC_ZMS_NATIVE` 开启时，`DELTA` 的 wire 原样写 ZMS，`ALIAS` 用 16 字节紧凑头；resident reference 继续 pin 到 ZMS 对象释放。
- 写回前后校验 mutation_seq、kind、cookie、handle/size/flags；不匹配就丢弃 stale ZMS 对象。

### 7.4 Delta wire format（Crystal 私有）

`sddc/DESIGN.md:94-113` 和 `sddc/crystal_sddc.c:98-106`：

| offset | size | 字段 | 校验 |
|---:|---:|---|---|
| 0 | 4 | magic `0x43444453`（"SDDC"） | 必须匹配 |
| 4 | 2 | version = 1 | 必须匹配 |
| 6 | 2 | header_size = 24 | 必须匹配 |
| 8 | 4 | ref_id | 必须匹配 pinned reference cookie |
| 12 | 4 | ref_generation | 必须匹配 |
| 16 | 4 | ref_size | 必须等于 reference 流大小 |
| 20 | 4 | target_size | 还原后的普通流大小，1..PAGE_SIZE |
| 24 | 可变 | LZ4KD delta payload | 剩余部分，必须通过 codec 校验 |

整个 wire 对象必须大于 24 字节、不超过一页；decode 拒绝未知 magic/version、header_size 变化、cookie/ref_size 不匹配、非法 target_size、codec 错误、还原长度不等于 target_size。这个格式是**内部内核格式**，不是 on-disk/user ABI（`DESIGN.md:115`）。

### 7.5 候选发现与内存开销

Crystal 的索引是两张表：

```c
/* sddc/crystal_sddc.c:38-40 */
#define CRYSTAL_SDDC_HASH_BITS      17
#define CRYSTAL_SDDC_HASH_BUCKETS   (1U << 17)
#define CRYSTAL_SDDC_BUCKET_WAYS    8
```

每个 bucket 是 8 个 `u32` cell（`:131-138`），所以一张表 = 131072 × 32 B = **4 MiB**；`exact_index` + `sample_index` 两张 = **8 MiB**（分配在 `:2626-2629`）。此外：

- `mutation_seq` = 8 B × `nr_pages`；4 GiB zram（1,048,576 个 4 KiB slot）= **8 MiB**。
- `observe_pending` bitmap = `nr_pages/8`；4 GiB = **128 KiB**。
- `slot_states`/`refs` XArray 节点、workspace、per-CPU zcomp buffer：按活跃 alias/delta 数量增长；reference payload 本身是原 zsmalloc 对象，不重复计费。
- 固定开销估算：**4 GiB zram 约 16 MiB+**（8 MiB 索引 + 8 MiB mutation_seq + 128 KiB bitmap + 少量元数据），6/8 GiB 按页数线性增加 mutation_seq。

注意：`DESIGN.md:177-178` 写的是 “65536 exact buckets and 65536 sample buckets”，但代码是 2^17 = 131072；代码注释（`:32-36`）明确说为了大 zram 设备把 16-bit 桶加到 17-bit。**以代码为准，DESIGN 这段是滞后描述。**

华为原始 SDDC 的表更小：`HT_BUCKETS_LOG2=16`、`BUCKET_CELLS_LOG2=3`，`shared`/`shared2` 各 2 MiB，共 4 MiB（`源码/华为_bengal/drivers_block_zram_sddc_sddc.c:93-97,124-129`）。Crystal 把桶加倍到 17-bit，换来大设备上更低的哈希饱和。

### 7.6 已知读回问题

v3.6 README 明确警告 LZ4KDS 读回可能返回错误页/零页，导致应用或 `system_server` 崩溃，不建议日常启用（`5d6a242c.../README.md:62-64`）。这是**作者自述**，不是本文复现。

从源码结构看，问题更可能在 SDDC 的 alias/delta 生命周期/并发路径，而不是 LZ4KD codec 本身：

- Crystal 有 KUnit 覆盖 codec 的普通/delta round-trip、raw contract、delta chain（`sddc_crystal_sddc_codec_test.c:54-79,110+`），但没有覆盖完整 zram 读回并发。
- `crystal_sddc_restore` 对 `REF`/`ALIAS`/`DELTA` 分别处理，依赖 pin reference、generation、mutation_seq；任何一处 ABA/生命周期漏洞都可能读回旧页或空页。
- 纯普通 LZ4KD（不带 SDDC）只走 `crystal_lz4kd_encode/decode`，理论上没有 alias/delta 的引用生命周期问题；但 v3.6 的警告只针对 LZ4KDS，不能反推纯 LZ4KD 一定稳定（未实测）。

**结论**：如果要在 K60 上探索 LZ4KD，先做纯普通模式（无 SDDC）；LZ4KDS 的读回问题在复现和修复前不应进入日常使用。

### 7.7 对 Crystal 框架的依赖

SDDC 不是独立模块，它深度依赖 Crystal 的私有 zram：

- Crystal 用 `CONFIG_ZRAM=n` + 自己的 `zram.o` 替换标准 zram（`crystal_Kconfig:4-20`）。
- SDDC 直接操作 `zram->table[index]`、`zram->mem_pool`、`zram->comps[]`、`ZRAM_WB/UNDER_WB` 标志、`zcomp_stream_get/put`、`zcomp_decompress_delta` 等（`crystal_sddc.c` 全文）。
- 需要 `zcomp_backend_ops` 的 `compress_delta/decompress_delta`（`crystal_zcomp.c:151-160`）；K60 的 upstream zcomp 没有这个抽象。
- 写回/ batch-in / memcg / pressure 是 Crystal 自己的控制面；SDDC 与这些路径共享 slot 快照和锁序。

因此**不能把 `crystal_sddc.c` 当成一个可 insmod 的去重模块**；它和 Crystal zram 是一体设计。K60 若要 SDDC，只能在“Crystal 整体替换 zram”或“仿写一个简化层”之间选，不能直接复用。

---

## 八、兼容性、内存与许可证

### 8.1 互通矩阵

| 压缩端 \ 解压端 | 标准 LZ4 | LZ4K 4 KiB | LZ4KD 普通 4 KiB | LZ4KD delta | LZ4KDS wire |
|---|---|---|---|---|---|
| 标准 LZ4 | 是 | 否 | 否 | 否 | 否 |
| LZ4K 4 KiB | 否 | 是 | 大概率是（同 tag） | 否 | 否 |
| LZ4KD 普通 4 KiB | 否 | 大概率是 | 是 | 否 | 否 |
| LZ4KD delta | 否 | 否（tag 位分配不同） | 否 | 是（需同一 ref） | 否 |
| LZ4KDS wire | 否 | 否 | 否 | 否 | 是（需 24 B 头 + ref + codec） |

“大概率是”是源码推断：LZ4K 4 KiB 和 LZ4KD 普通都用 header 0 + 24-bit tag（off 12 / r 6 / nr 6），解码核心同源；本文未做互解测试。delta 用 13/6/5 位分配，不能与普通解码器互解。

### 8.2 作为 zram 后端

| 算法 | 能否作为 K60 zram 后端 | 需要什么 |
|---|---|---|
| 标准 LZ4 | 是（现状） | `crypto_alloc_comp("lz4")` → `lz4-generic`（comp，不是 scomp） |
| LZ4HC | 是（配置/模块） | `CONFIG_CRYPTO_LZ4HC=y` 或注册模块；zram 显示名单会自动补 `[lz4hc]` |
| LZ4KD 普通 | 是（新 codec） | 把 codec + crypto 包装编入/模块；注册 `"lz4kd"`；zram 无状态一页进一页出即可 |
| LZ4KD delta | **否（标准 crypto comp API）** | K60 `crypto/compress.c` 只有 `coa_compress/coa_decompress`，没有 `coa_compress_delta`；Huawei 用 `CRYPTO_ALG_EXT_PROP_DELTA` + `coa_*_delta` 扩展，并配 `zcomp_ext`/SDDC |
| LZ4KDS | **否（需要 Crystal zram）** | REF/ALIAS/DELTA slot 元数据、reference 生命周期、delta zcomp ops、读/写回/重压缩路径 |

**关键源码证据**：

- K60 `crypto/compress.c:10-26` 只有 `crypto_comp_compress/decompress`，分别调 `coa_compress/coa_decompress`；全树 grep `compress_delta|EXT_PROP_DELTA` 零命中。
- Huawei `crypto/lz4kd.c:64-117` 在 `CONFIG_CRYPTO_DELTA` 下把 `cra_flags` 加 `CRYPTO_ALG_EXT_PROP_DELTA`，并填 `coa_compress_delta/coa_decompress_delta`；`zcomp_ext.c:162-180` 调 `crypto_comp_compress_delta/decompress_delta`。
- K60 zram 走 `crypto_alloc_comp`（`zcomp.c:49`），只认 legacy comp 类型；scomp 分支不被 zram 使用（前序报告也确认）。
- K60 zram 的 `comp_algorithm` 显示名单只是 `backends[]`（`zcomp.c:17-32`），但 `zcomp_available_algorithm` 用 `crypto_has_comp`（`:62-72`），所以新注册的 crypto comp 算法可以被写入，显示时会在末尾补 `[name]`（`:96-98`）。

### 8.3 内存开销

| 项 | 标准 LZ4 | LZ4HC | LZ4KD 普通 | LZ4KDS（Crystal） |
|---|---:|---:|---:|---:|
| 每 CPU 压缩状态 | 16,416 B | 262,192 B | 32,768 B（Crystal 统一按 delta 分配） | 32,768 B + SDDC workspace |
| 每 zram 固定索引 | 0 | 0 | 0 | 8 MiB（两张 2^17×8×4 B） |
| 每页 mutation_seq | 0 | 0 | 0 | 8 B |
| pending bitmap | 0 | 0 | 0 | 1 bit |
| reference payload | — | — | — | 原 zsmalloc 对象（不重复计） |

按 8 CPU、4 GiB zram 估算：

- LZ4KD 普通：8 × 32 KiB = 256 KiB，可忽略。
- LZ4KDS：8 MiB 索引 + 8 MiB mutation_seq + 128 KiB bitmap + 8 × 32 KiB codec + refs/工作区 ≈ **16–20 MiB 固定开销**，另加活跃 alias/delta 的 wire 和 reference 对象。
- LZ4HC：8 × 256 KiB = 2 MiB（`LZ4HC_MEM_COMPRESS` 262,192 B），比 LZ4 多约 2 MiB。

这些是代码常量估算，不是实测 RSS；zsmalloc 的 size class、fragmentation、metadata 会额外增加。

### 8.4 许可证与 GPL 合规

| 组件 | 许可证 | 证据 |
|---|---|---|
| 标准 LZ4（K60 `lib/lz4`） | BSD 2-Clause | `源码/k60/lib/lz4/lz4_compress.c:3-27` |
| K60 `crypto/lz4.c` | GPL-2.0-only | `源码/k60/crypto/lz4.c:1` |
| 华为 LZ4K/LZ4KD codec | Dual BSD/GPL | `hz128_lz4k_encode.c:639`、`华为_bengal/lib_lz4kd_lz4kd_encode.c:417` |
| 华为 `crypto/lz4kd.c` | GPL | `华为_bengal/crypto_lz4kd.c:132` |
| Crystal LZ4KD port | `BSD-3-Clause OR GPL-2.0`（文件头 SPDX） | `sddc_lz4kd_lz4kd_encode.c:1` |
| Crystal SDDC | GPL-2.0-or-later | `sddc_crystal_sddc.c:1`、`sddc_crystal_sddc_codec.c:1` |
| C16 `lz4armv8` | **无 SPDX/版权行** | `grep` 无命中；这是合规风险 |

要点：

- 华为头文件的 “proprietary” 指码流/算法专有，不是许可证；codec 文件末尾的 `MODULE_LICENSE("Dual BSD/GPL")` 才是许可声明。Crystal 把它统一成 `BSD-3-Clause OR GPL-2.0`。
- 并入 GPL 内核或 GPL 模块是兼容的，但必须保留 Huawei 版权通知。
- `lz4armv8.S`/`lz4accel.c`/`lz4accel.h` 没有许可证头；虽然它出现在 GPL 内核树里，但不能仅凭仓库推断许可。**在 K60 上使用前应确认来源/许可，或重写等价实现。**
- Crystal SDDC 是 GPL-2.0-or-later，和 K60 GPL 内核兼容；但如果只拿 SDDC 代码进 proprietary 模块，不兼容。

### 8.5 4 KiB、NEON、CFI 依赖

- **4 KiB**：Crystal Kconfig `depends on ARM64_4K_PAGES`（`crystal_Kconfig:122-132`）；`crystal_sddc_codec_available()` 直接检查 `PAGE_SIZE == SZ_4K`（`crystal_sddc_codec.c:20-23`）。LZ4KD 的 delta 窗口和 Crystal 的索引都按 4 KiB slot 设计。K60 是 4 KiB（`zram_drv.h:26-27`、`arch/arm64/Kconfig` 默认 4K），所以这一条不构成障碍。
- **NEON**：LZ4KD 的 `repeat_end_neon` 需要 `CONFIG_ARM64 && CONFIG_KERNEL_MODE_NEON`、`may_use_simd()`；Crystal Makefile 对 NEON 文件做特殊 flags（`crystal_Makefile:11-15`）。K60 arm64 默认 `KERNEL_MODE_NEON=y`，可用。
- **CFI/LTO**：K60 `CONFIG_CFI_CLANG=y`、`CONFIG_LTO_CLANG_FULL=y`（`gki_defconfig:97-98`）。NEON 汇编/函数指针调用需要 CFI 类型匹配；C16 的 `lz4accel.c` 用 `__cfi_` 包装 + 每 CPU 函数指针表处理 CFI，模块路径还要 `__nocfi`（misaka 的 lz4hc 模块就是这么做）。K60 若移植 NEON，必须按同样的 CFI 规则处理，否则间接调用会被 CFI 拦。

---

## 九、K60 补丁可行性逐项判定（核心）

判定口径：

- **可补丁**：只改 `crypto/lz4.c` / `crypto/lz4hc.c` / 配置，或加少量 lib 文件；不改 zram 数据面。
- **需改 zram/zcomp**：必须增加 per-slot 元数据、reference 生命周期或 delta 接口。
- **需换 codec**：必须引入 LZ4K/KD 的编码器/解码器，输出不再是标准 LZ4。
- **不可**：在 K60 现有 zram/crypto 架构下，无法以可维护的方式做到。

### 9.1 P1：acceleration 可调

**判定：可补丁，但不推荐作为优化项。**

改哪里：

- `crypto/lz4.c:53-57` 把 `LZ4_compress_default(src,dst,slen,dlen,ctx)` 换成 `LZ4_compress_fast(src,dst,slen,dlen,acceleration,ctx)`。
- 加 `static int acceleration = 1; module_param(acceleration, int, 0644);`，并夹到安全范围（建议 1–16）。
- `LZ4_compress_default` 内部本来就是 `LZ4_compress_fast(..., 1, ...)`（`lib/lz4/lz4_compress.c:511-517`）；`LZ4_compress_fast` 已导出（`:503-509`），crypto 层可以直接调。

工作量：**S，<20 行**。

格式兼容性：**兼容**。acceleration 只影响匹配搜索跳步，不改变 LZ4 块格式；解压端不用改。

预期收益：

- acceleration=1 是**压缩率最好**的一档；调大只会“更快、更差”。
- 对 zram 容量目标：收益为负（压缩率下降，占用上升）。
- 对 CPU 目标：写入 CPU 降，但 zram 的写路径通常不是持续 CPU 瓶颈；收益取决于负载。
- 解压速度不受影响。

风险：低。module_param 对 built-in 也会生成 `/sys/module/lz4/parameters/acceleration`（如果模块名是 `lz4`）；如果 `crypto/lz4.c` 被编成模块，参数节点在 `/sys/module/lz4/...`。没有标准 zram ABI，用户态需要知道这个私有节点。

验证方法：同一批真实 swap 页，accel=1/2/4/8，测压缩率、写延迟、zram 占用；确认没有越界/跳步导致的错误匹配。

**结论**：技术上可补，但不是 LZ4KD 的“优化”；默认 1 已是最优压缩率。除非明确要降 CPU 且能接受内存上升，否则不做。

### 9.2 P2：NEON 解压（可独立移植的加速项）

**判定：可补丁，推荐先做 PoC；收益方向明确，但未实测。**

这不是 LZ4KD 独有的东西，而是 C16 树里已经接入的 ARM64 NEON LZ4 解压：

- `lib/lz4/lz4armv8/lz4armv8.S`：312 行汇编，两个入口 `_lz4_decompress_asm`、`_lz4_decompress_asm_noprfm`；文件头自述 “support Huawei EROFS filesystem striving for maximum decompression speed”。
- `lib/lz4/lz4armv8/lz4accel.c`：CFI 包装 + 每 CPU 函数指针表；Cortex-A53 选 `noprfm` 版本。
- `lib/lz4/lz4armv8/lz4accel.h`：`may_use_simd()`、`kernel_neon_begin/end`、`lz4_decompress_asm()`。
- `lib/lz4/lz4.c:3264-3304`：`LZ4_arm64_decompress_safe/_partial`，先用 asm 解到距末尾 128 字节，再回退到 `__LZ4_decompress_generic` 收尾。
- 接入提交：`8b9f0ce9df`（crypto/lz4.c、crypto/lz4hc.c、erofs）与 `755c7455ae`（lib/decompress_unlz4）。

改哪里（K60）：

1. 新增 `lib/lz4/lz4armv8/` 三个文件（汇编 + accel C/H）。
2. 在 K60 的 `lib/lz4/lz4_decompress.c` 增加 `LZ4_arm64_decompress_safe` 包装：先调 asm，再用 K60 的 `LZ4_decompress_generic(..., endOnInputSize, decode_full_block, noDict, ...)` 收尾。K60 是 1.8 拆分版，函数签名/静态函数与 C16 的 1.9 单文件不同，需要适配。
3. 在 `crypto/lz4.c:81-91` 的 `__lz4_decompress_crypto` 里按 `CONFIG_ARM64 && CONFIG_KERNEL_MODE_NEON` 选择 asm 版本；`crypto/lz4hc.c:82-85` 同理（HC 输出也是标准 LZ4 块）。
4. 可选：`fs/erofs/decompressor.c`、`lib/decompress_unlz4.c` 也接，收益覆盖 EROFS/启动解压。
5. 编译 flags：NEON 汇编/C 需要 `-mgeneral-regs-only` 例外、`-ffreestanding`、`-isystem $(CC -print-file-name=include)`（Crystal 的 `crystal_Makefile:11-15` 是参考）；CFI 用 `__cfi_` 包装/函数指针表。

工作量：**M，约 312 行汇编 + 50–100 行胶水 + 适配/测试**。

格式兼容性：**兼容**。输入仍是标准 LZ4 块，输出字节不变；asm 只是更快的解码路径。

预期收益：

- zram 读路径（swap-in/缺页）解压更快；EROFS 读也受益。
- 压缩率不变。
- 具体提升未量化。C16 提交只说 “improves performance”，没有给数字；需要在 K60 上实测。

风险：

- 汇编正确性（边界、overlap、partial decode、末尾 128 字节回退）；必须做 fuzz/round-trip。
- CFI/LTO：K60 是 `CFI_CLANG=y` + `LTO_CLANG_FULL=y`；间接调用/汇编符号要按 C16 的 CFI 方案处理，否则会被 CFI 拦或 LTO 优化掉。
- **许可证**：`lz4armv8.S`/`lz4accel.c/h` 没有 SPDX/版权行；并入前必须确认来源/许可，或重写。
- K60 的 LZ4 是 1.8 拆分版，asm 的 `dip`/partial 语义与 1.9 wrapper 不完全一致，适配要仔细。

验证方法：

1. 用 KUnit/用户态 harness 对随机、零页、文本、真实 swap 页做 `LZ4_decompress_safe` vs asm 的逐字节对比；覆盖压缩输入 1 B–8 KiB。
2. 对 asm 做随机/畸形输入 fuzz，开 KASAN。
3. zram 读基准：同一批压缩页，比较 generic vs asm 的 4K 随机读吞吐/P99；同时测 EROFS 读。
4. 用 clang 18 + CFI + LTO 编译，确认无 CFI trap、无 LTO 符号丢失。

**结论**：这是“标准 LZ4 可补丁拿到”的最实在的一项，且不改变格式/压缩率；建议先做 PoC，收益 >10% 且稳定再考虑进内核。

### 9.3 P3：LZ4HC 后端注册

**判定：可补丁（配置或注册模块），但不建议作为默认后端。**

K60 的代码其实齐全：

- `crypto/lz4hc.c` 存在，注册 `lz4hc`/`lz4hc-generic` + `lz4hc`/`lz4hc-scomp`（`:108-130`）。
- `crypto/Kconfig:1821-1828` 有 `CONFIG_CRYPTO_LZ4HC`；`crypto/Makefile:154-155` 有 `obj-$(CONFIG_CRYPTO_LZ4HC) += lz4hc.o`。
- `lib/lz4/lz4hc_compress.c` 已编入（运行内核 IKCONFIG `CONFIG_LZ4HC_COMPRESS=y`），`LZ4_compress_HC` 已导出（`:608-614`），`LZ4_decompress_safe` 已导出（`lz4_decompress.c:709`）。
- 缺的只是 `CONFIG_CRYPTO_LZ4HC` 的 crypto 注册层。

两条路：

**A. 重编内核，开 `CONFIG_CRYPTO_LZ4HC=y`**：

- 改配置 + 重编 boot/vendor_dlkm；不需要改代码。
- zram 的 `backends[]` 会自动显示 `lz4hc`（`zcomp.c:23-25`）。
- 工作量：**S（配置）+ 构建/刷机成本**。

**B. 注册-only 模块（不重编内核）**：

- 用 `crypto_register_alg` + `crypto_register_scomp` 注册 `lz4hc`，热路径调已导出的 `LZ4_compress_HC` / `LZ4_decompress_safe`。
- 参考实现：`misaka5202/zram-lkm` 的 `extra/lz4hc/lz4hc_crypto.c`（约 200 行，含 legacy comp + scomp、`__nocfi`、运行时符号解析）。
- 工作量：**M（模块 + KMI/CRC 适配）**；如果 K60 的 `MODVERSIONS` CRC 不匹配，还要处理符号解析/加载限制。
- 社区 README 明确说：vendor 内核通常编了 `CONFIG_LZ4HC_COMPRESS=y`，只裁掉 crypto 注册；这个模块补的就是注册胶水。

格式兼容性：**兼容**。LZ4HC 输出标准 LZ4 块，解压用同一个 `LZ4_decompress_safe`；与现有 lz4 数据可互解。

预期收益：

- 压缩率高于 lz4；具体幅度未实测。
- 压缩 CPU 明显更高；解压不变（HC 只影响压缩端）。
- K60 **公开源码树**的 zram 5.10 没有 recompression/multi-comp（`drivers/block/zram/Kconfig` 只有 ZRAM/ZRAM_WRITEBACK/ZRAM_MEMORY_TRACKING，grep 无 `recomp`）；运行 vendor `zram.ko` 若带 vendor 补丁需另行确认。按公开源码，一旦把 `lz4hc` 设为主压缩器，**所有 swap 写**都走 HC，写延迟会上升；不能只对冷页用 HC。

风险：

- 写延迟/CPU；swap 抖动时可能更明显。
- 模块路径要过 `CONFIG_MODVERSIONS` CRC、模块签名/加载限制；K60 的 `CONFIG_MODULE_SIG` 未开（前序报告），但 CRC 可能不匹配，需实测。
- 重编内核路径会改变 boot image，风险高于模块。

验证方法：

- `cat /sys/block/zram0/comp_algorithm` 确认出现 `lz4hc`；`echo lz4hc` 后 `dmesg` 无错。
- 同一批真实页，比较 lz4 vs lz4hc 的压缩率、写吞吐、4K 读延迟、zram 占用。
- 观察 `same_pages/huge_pages/compr_data_size`，确认没有异常。

**结论**：注册本身是低风险、可回退的；但“把 lz4hc 当默认”是策略问题，不是补丁问题。K60 没有 recompression，建议只作为实验后端，实测写延迟可接受再用。

### 9.4 P4：LZ4HC 等级可调

**判定：可补丁，低风险。**

K60 的 `crypto/lz4hc.c:52-56` 写死：

```c
int out_len = LZ4_compress_HC(src, dst, slen,
    *dlen, LZ4HC_DEFAULT_CLEVEL, ctx);
```

`LZ4HC_DEFAULT_CLEVEL=9`，范围 3–16（`include/linux/lz4.h:71-73`）。

改法：

- 加 `static int lz4hc_level = LZ4HC_DEFAULT_CLEVEL; module_param_named(lz4hc_level, lz4hc_level, int, 0644);`
- 在调用前校验 `LZ4HC_MIN_CLEVEL..LZ4HC_MAX_CLEVEL`，或让 `LZ4HC_init` 夹（`lz4hc_compress.c:368-371` 已把 >16 夹到 16、<=0 夹到 9）。
- 用 `lz4hc_level` 替换常量。
- 工作量：**S，20–30 行**。

格式兼容性：**兼容**；level 只影响压缩端搜索，输出仍是标准 LZ4 块。

预期收益：level 3–16 的压缩率/CPU 曲线；默认 9 是折中。高 level 更慢、更高压缩率；低 level 更快、更低压缩率。

风险：低；level 过高会让 swap 写变慢。运行期改 level 会让前后页的压缩率不一致，但格式不变；如果希望行为稳定，可以设 0444 只读，boot 时定值（misaka 模块就是这么做的）。

验证方法：level 3/6/9/16 的压缩率、写延迟、读延迟；确认解压端不受影响（同一 `LZ4_decompress_safe`）。

**结论**：如果决定用 lz4hc，这个补丁值得一起做；但仍受 P3 的“全量写路径变慢”约束。

### 9.5 P5：字典压缩（标准 LZ4 API 已有，但 zram 没有消费口）

**判定：需改 zram/zcomp，不是纯 LZ4 补丁；可以作为“SDDC-lite”的基础。**

K60 的 LZ4 字典 API 是齐的：

- `LZ4_loadDict` 最大 64 KiB，保存字典指针并建哈希（`lib/lz4/lz4_compress.c:775-810`）。
- `LZ4_compress_fast_continue` 支持外部字典/prefix（`:857-937`）。
- `LZ4_saveDict` 可把字典拷到安全缓冲区（`:836-855`）。
- `LZ4_decompress_safe_usingDict` 支持外部字典解压（`lib/lz4/lz4_decompress.c:679-693`）。

但是 zram 的 crypto comp 接口是**无状态一页进一页出**：

- `zcomp_strm` 没有 stream/dict 字段（`zcomp.h:10-16`）。
- `zcomp_compress` 每次传 `PAGE_SIZE`（`zcomp.c:115-137`）；`crypto_comp_compress` 只调 `coa_compress`，没有历史/参考参数（`crypto/compress.c:10-19`）。
- 解压端 `zcomp_decompress` 只传 src/dst/len（`zcomp.c:139-147`），不知道 reference。

因此要用标准 LZ4 字典，必须：

1. 在 zram slot 里存“这是 delta/alias + 参考 slot id + 原始流大小”的元数据。
2. 保证 reference 流在压缩/解压期间可用（pin 住、或拷到 per-CPU buffer）。
3. 读路径根据 reference 调 `LZ4_decompress_safe_usingDict`，再按需解压。
4. 处理 reference 的 refcount/生命周期、slot 复用 ABA、写回/flatten/reset。
5. 决定候选：exact hash、head/tail sample、或更简单的“同进程/相邻页”启发式。

工作量：**L，约 800–1500 行**（最小 exact alias + dictionary delta + 读路径；不含完整写回/统计）。

格式兼容性：

- 输出是标准 LZ4 块 + 外部字典；解压端必须使用同一个 reference 字节。
- 不是独立可解压的块；丢掉 reference 就无法还原。这一点与 LZ4KD delta 相同。
- 优点是码流仍是标准 LZ4，`LZ4_decompress_safe_usingDict` 是成熟路径，不需要新 codec。

预期收益：

- 对相似页，标准 LZ4 字典可以复用 reference 的子串；理论上能拿到 LZ4KDS 表里相当一部分 delta 收益。
- 标准 LZ4 的 offset 是 16 bit（64 KiB 窗口），比 LZ4KD delta 的 8 KiB 窗口更大；如果允许 reference 链（多个页），理论上可以匹配更远的历史。但 zram 的 per-slot reference 通常只有一页，实际优势取决于设计。
- 具体收益未实测；不能把作者 LZ4KDS 的 +38% 直接套到“标准 LZ4 字典”上。

风险：

- reference 生命周期/ABA：如果 reference slot 被 free/rewrite，delta 读回会错页——这正是 Crystal LZ4KDS 已知问题的同一类风险。
- 写回/flatten：zram 写回必须先把 delta 还原成普通流；否则 backing store 上的对象依赖 resident reference，重启/换出后无法解。
- 内存：reference 流常驻 + 元数据 + 索引。
- 压缩开销：每次 delta 前要 `LZ4_loadDict`（扫描 4 KiB 字典）或维护 per-CPU stream；比普通 lz4 慢。

验证方法：

- KUnit：exact alias、delta、reference 释放、slot 复用、reset、写回/flatten 的 round-trip。
- 故障注入：reference 分配失败、pin 失败、stale snapshot、并发 free/store。
- 真实 swap 样本：zram-bench 方法，测压缩率、写/读吞吐、P99；对比 lz4 和 LZ4KDS 参考数据。
- 长稳：反复 swapoff/swapon、zram reset、内存压力。

**结论**：这是“用标准 LZ4 拿一部分 LZ4KD 收益”的最可行方向，但它是 zram 数据面项目，不是 `crypto/lz4.c` 补丁。若要做，先做最小 exact alias（P6）验证收益，再加 dictionary delta。

### 9.6 P6：精确 alias 去重

**判定：需改 zram；收益有限，不优先。**

做法：

- 写路径对压缩流算 exact hash；命中相同流时，把目标 slot 标为 `ALIAS`，只存 reference slot id，不分配 zsmalloc。
- 读路径 map reference 的流，解压到目标页。
- reference 需要 immutable/refcount：源 slot 被改写时，要么提升为独立 REF 对象，要么禁止 free，直到所有 alias 释放。

工作量：**L，约 500–1000 行**（含 reference 生命周期、reset、写回/flatten）。

收益限制：

- K60 已经用 `page_same_filled` + `ZRAM_SAME` 处理零页/常量页（`zram_drv.c:1352-1357`），这部分收益已经拿到。
- 剩下的 exact alias 只对“非均匀但完全相同”的压缩流有效；Android swap 里这类页有多少，取决于 workload（COW 复制、重复数据结构等），未实测。
- 没有 delta，只有“完全相同”才命中；相似页拿不到收益。

风险：reference 生命周期/ABA；读回错页的风险与 LZ4KDS 同类；写回必须 flatten。

**结论**：如果只想低成本试水，可以先做 exact alias；但它不是 LZ4KD 的主要收益来源，优先级低于 NEON/lz4hc。

### 9.7 P7：完整 SDDC 去重层

**判定：需改 zram 数据面/整体替换 zram；不是 LZ4 补丁；K60 不建议直接移植。**

Crystal 的 SDDC 规模：

- `sddc/crystal_sddc.c` 5,083 行；`crystal_sddc_codec.c` 174 行；KUnit 282 行；LZ4KD codec 约 1,300 行。
- 依赖 Crystal 私有 zram（`CONFIG_ZRAM=n`、`zram.o` 替换）、`zcomp_backend_ops`、ZMS 写回、slot 状态、memcg、pressure。
- Huawei 原版 SDDC 也需要 `sddc.c` + `sddc_utils.c` + `zcomp_ext.c` + crypto delta API 扩展 + zram 改动；它不是 upstream。

K60 要么：

- **整体移植 Crystal Hybridswap**（约 25.7k 行框架 + 5k SDDC + codec + ZMS；25.7k 行引自前序 `oneplus_sm8750_C16优化分析.md` §5.1 M1），替换 vendor zram；工作和风险都是 XL。
- **仿写一个简化 SDDC**（只做 resident REF/ALIAS/DELTA，不做 ZMS 写回/自动策略），仍需 2k–4k 行和完整的并发/生命周期设计。

收益（作者自测，v3.6 README 表）：

| Algorithm | Payload Ratio | Physical Ratio | Write MiB/s | 4K Rand Read MiB/s | 4K Mean / P99 |
|---|---:|---:|---:|---:|---:|
| LZ4 | 1.5715 | 1.5412 | 162.0 | 4985.5 | 5.70 / 9.28 µs |
| ZSTD | 1.9565 | 1.9121 | 28.6 | 1551.7 | 19.57 / 30.85 µs |
| LZ4KDS | **2.1750** | **2.1299** | 124.3 | 4412.2 | 6.53 / 12.22 µs |
| LZO-RLE | 1.5608 | 1.5328 | **168.4** | 4102.9 | 7.07 / 11.97 µs |

按这张表：

- 压缩率：LZ4KDS 2.1750 / LZ4 1.5715 = **+38.4%**。
- 写吞吐：124.3 / 162.0 = **-23.3%**。
- 读吞吐：4412.2 / 4985.5 = **-11.5%**。
- 4K 平均延迟：6.53 / 5.70 = **+14.6%**；P99：12.22 / 9.28 = **+31.7%**。

这是**作者单环境自测**，不是独立复现；表里 LZ4KDS 还带有已知读回问题（v3.6 README 62-64 行明确警告，不建议日常启用）。

风险：

- 已知读回错误页/零页，可能崩应用/system_server；在修复前不能作为日常 swap。
- 4 KiB 页、ARM64 NEON、CFI/LTO、zsmalloc/块层版本差异；K60 5.10 与 Crystal 6.6 差距大。
- reference 生命周期/ABA/写回 flatten 的复杂度高。
- 内存固定开销约 16–20 MiB/4 GiB zram（见 7.5），小内存设备要算账。

**结论**：SDDC 是“换数据面”，不是“补 LZ4”。K60 不应直接移植 Crystal v3.5；如果确实要追求 +38% 压缩率，应作为独立项目立项，先做最小 ref/alias 原型和故障注入，再谈 delta。

### 9.8 P8：移植 LZ4KD 普通 codec（不带 SDDC）

**判定：需换 codec；可以做 crypto 模块，但单独收益不足。**

做法：

- 把 `lz4kd_encode.c`、`lz4kd_decode.c`、private headers、`lz4kd_crypto.c` 编成模块或 built-in，注册 `"lz4kd"`；zram 通过 `crypto_has_comp` 接受它。
- 参考：`misaka5202/zram-lkm` 的 `extra/lz4kd/` 就是这种模块（`lz4kd_crypto.c` + codec + `MODULE_ALIAS_CRYPTO("lz4kd")`）。
- 纯普通模式的 `lz4kd_backend_ops` 下游实现只有 ~50 行胶水（`源码/溯源/downstream_zcomp.c:166-224`），但需要 Crystal 的 zcomp 抽象；用 crypto 注册则不需要改 zram。

工作量：**M，约 1,300 行 codec + 100–200 行注册/构建**。

格式兼容性：

- 输出是 LZ4KD 4 KiB 码流，不是标准 LZ4；只能 `lz4kd_decode`。
- zram 是易失的，不需要跨重启持久化；但 `comp_algorithm` 在 init 后不能改（`zram_drv.c:1030-1035` 返回 `-EBUSY`），要换算法必须 reset zram，旧数据丢弃。
- 模块被 zram 的 crypto tfm 持有引用，正常不会在使用中卸载；不要手动 `rmmod -f`。

预期收益：

- 普通 LZ4KD 相对 LZ4 的收益没有独立公开数据；社区对同家族的 LZ4K 描述是 “better ratio, speed close to LZ4”（`misaka` README 31 行），LZ4KD 是 delta 变体。
- **没有 SDDC 就拿不到 +38% 的主要收益**；普通模式最多是“略好/接近 LZ4”，不值得单独为它换 codec。
- 如果作为 P9 的第一步，先验证 codec 在 K60 上的正确性/速度，是有意义的。

风险：

- 新码流、模块加载/CRC、4 KiB 假设；没有 upstream 支持。
- 不能与标准 LZ4 数据混用；切换算法必须 reset。

**结论**：单独移植普通 LZ4KD 的收益不足；除非已经决定走 P9，否则不建议。

### 9.9 P9：LZ4KD delta + SDDC（完整 LZ4KDS）

**判定：需换 codec + 改 zram 数据面；K60 不可行/不建议。**

需要同时具备：

1. LZ4KD codec（普通 + delta）。
2. crypto delta API 扩展（`CRYPTO_ALG_EXT_PROP_DELTA`、`coa_compress_delta/coa_decompress_delta`）或私有 `zcomp_backend_ops`。
3. zram slot 元数据（REF/ALIAS/DELTA）、reference 生命周期、候选索引、读/写回/flatten。
4. SDDC 的并发/锁序/ABA 保护；KUnit/故障注入。
5. 4 KiB 页、NEON、CFI/LTO 适配。

工作量：**XL**。Crystal v3.5 的 SDDC 5,083 行 + codec 1,300 行 + zram/ZMS 框架；Huawei 原版也要 `sddc.c` + `sddc_utils.c` + `zcomp_ext.c` + crypto API + zram 改动。

收益：作者 LZ4KDS 表 +38.4% 压缩率，代价 -23.3% 写吞吐、-11.5% 读吞吐、+14.6% 平均 4K 延迟；已知读回错误页/零页。

**结论**：在 K60 上直接做完整 LZ4KDS，性价比最低、风险最高；不建议。若未来要做，先解决 Crystal 的读回 bug，并把 SDDC 从 Crystal 框架中解耦。

### 9.10 汇总表

| 项 | 判定 | 改哪里 | 工作量 | 格式兼容 | 预期收益 | 主要风险 |
|---|---|---|---|---|---|---|
| P1 acceleration | 可补丁 | `crypto/lz4.c` | S <20 行 | 兼容 | 降 CPU、降压缩率；默认 1 已最优 | 低 |
| P2 NEON 解压 | 可补丁 | `lib/lz4` + asm + crypto 调用 | M ~350 行 asm + 50–100 行 | 兼容 | 解压更快；比率不变；未量化 | asm/CFI/许可 |
| P3 lz4hc 注册 | 可补丁 | 配置或注册模块 | S/M | 兼容 | 压缩率↑、写 CPU↑ | 写延迟/模块 CRC |
| P4 lz4hc 等级 | 可补丁 | `crypto/lz4hc.c` | S 20–30 行 | 兼容 | 3–16 可调 | 低 |
| P5 字典压缩 | 需改 zram | zcomp/zram + LZ4 dict API | L 800–1500 行 | 标准 LZ4 + ref | 相似页收益，未量化 | ref 生命周期 |
| P6 exact alias | 需改 zram | zram slot/ref | L 500–1000 行 | 无 codec 变化 | 仅非零重复页；零页已处理 | ref 生命周期 |
| P7 完整 SDDC | 需换数据面 | Crystal/Huawei SDDC | XL 5k+ 行 | LZ4KD + SDDC wire | 作者表 +38.4% 比率 | 已知读回 bug |
| P8 LZ4KD 普通 | 需换 codec | codec + crypto 模块 | M ~1.3k 行 | 仅 LZ4KD | 普通模式收益不明 | 新码流/模块 |
| P9 LZ4KD delta+SDDC | 需换 codec+数据面 | codec + crypto 扩展 + zram | XL 6k+ 行 | 仅 LZ4KDS | 同 P7 | 同 P7 |

---

## 十、推荐路径

### 10.1 明确回答：LZ4 打补丁能拿到哪几项

**能拿到：**

1. **NEON 解压**（P2）：不改格式、不改压缩率，只改解压速度；这是最值得做的 PoC。
2. **lz4hc 后端注册**（P3）：配置或注册模块即可；压缩率提升，写 CPU/延迟上升。
3. **lz4hc 等级可调**（P4）：20–30 行；3–16 的压缩率/速度折中。
4. **acceleration 旋钮**（P1）：技术上可加，但默认 1 已是最优压缩率；对容量目标收益为负。

**拿不到（必须换 codec 或改数据面）：**

1. **LZ4KD 的块格式/算法**：24-bit tag、4 KiB 固定块、8 字节哈希、NEON 匹配扩展；这些是 LZ4KD codec 内部，不能通过改 LZ4 参数得到。
2. **LZ4KD delta**：参考流 + 当前流的 8 KiB 窗口；标准 LZ4 没有这个 API，crypto comp 也没有 delta 入口。
3. **SDDC 的 exact alias/相似页 delta**：需要 zram slot 元数据、reference 生命周期、候选索引、读回/写回路径；不是 `crypto/lz4.c` 能做的。
4. **LZ4KDS 的 +38% 压缩率**：作者表里的收益来自 LZ4KD + SDDC 整体，不是 LZ4 的某个编译选项。

### 10.2 按目标的决策树

```text
目标：更快 zram 读 / EROFS 读
  → P2 NEON 解压 PoC（不改格式，先 fuzz + 实测）
  → 收益 >10% 且稳定 → 进内核；否则放弃

目标：更高压缩率，能接受写变慢
  → P3 lz4hc 注册（优先注册-only 模块，可回退）
  → P4 加 level（3–6 起步，9 是内核默认）
  → 实测写延迟/P99；不可接受就回 lz4

目标：接近 LZ4KDS 的压缩率（+38%）
  → 不要指望 LZ4 补丁
  → 立独立项目：标准 LZ4 字典 + SDDC-lite（先 exact alias，再 delta）
  → 或整体评估 Crystal Hybridswap（含已知读回 bug，不建议日常）
  → 不作为本次 LZ4 补丁交付

目标：原样使用 LZ4KD
  → P8 普通模式 crypto 模块，先验证 codec/速度
  → delta/SDDC（P9）暂不做；等读回问题解决
```

### 10.3 不建议做的事

- **不要为了“优化”加 acceleration**：默认 1 是压缩率最好的一档；调大只会用内存换 CPU，zram 场景通常不划算。
- **不要直接把 Crystal v3.5 的 `lz4kd` 当“稳定 LZ4KD”**：v3.5 的 `"lz4kd"` 带 SDDC delta ops，默认配置就是 LZ4KDS 行为；v3.6 已明确警告读回问题。
- **不要把 SDDC 当可插拔模块**：它和 Crystal zram 一体，不能 insmod。
- **不要只移植 LZ4KD 普通模式就期待大幅收益**：主要收益在 SDDC delta/dedup。

### 10.4 对 K60 的具体建议

1. **P0（低风险、可当天做）**：用注册-only 模块加 `lz4hc` + `lz4hc_level`，在同一批真实 swap 页上 A/B；如果写延迟不可接受，回退 lz4。
2. **P1（下一个 PoC）**：移植 `lz4armv8` 解压，先做用户态/KUnit 对拍，再进 zram 读路径；这是唯一“补 LZ4 就能拿到”的明确加速项。
3. **P2（可选）**：如果容量是硬需求，立 SDDC-lite 项目；先用标准 LZ4 字典做 exact alias + delta 原型，验证真实样本的命中率和收益，再决定是否投入 1k+ 行。
4. **不做**：完整 LZ4KDS、LZ4KD delta + SDDC、acceleration 默认调大。

---

## 十一、未验证项与风险

### 11.1 未验证项

1. **未编译、未刷机、未实测**：本文没有在 K60 上跑任何补丁；所有性能数字除作者表外都是未量化。
2. **运行内核配置来自前序报告**：`CONFIG_CRYPTO_LZ4HC` 未开、`CONFIG_LZ4HC_COMPRESS=y`、`CONFIG_MODULE_SIG` 未开等，来自 `lz4等级可行性.md` 的 IKCONFIG/二进制证据；本文未重新解包 boot.img。
3. **公开源码与运行内核不一致**：SUBLEVEL 245 vs 257，Nemo 有未推送本地补丁；`crypto/lz4.c`/`zram` 的实际二进制可能与该树有差异。
4. **LZ4K 4 KiB 与 LZ4KD 普通 4 KiB 的互解**：源码推断“大概率”，未做实际互解测试。
5. **普通 LZ4KD 相对 LZ4 的压缩率/速度**：没有独立公开数据；社区只对 LZ4K 说 “better ratio, speed close to LZ4”。
6. **NEON 解压的实际提升**：C16 提交没有给数字；K60 上未测。
7. **NEON 汇编的许可证/来源**：文件无 SPDX/版权行，未找到上游 commit；不能仅凭仓库推断许可。
8. **K60 模块加载**：`CONFIG_MODVERSIONS=y`，CRC 是否匹配、是否允许未签名模块，未实测；注册-only lz4hc 模块可能因 CRC/符号解析失败。
9. **LZ4KDS 读回 bug 的根因**：只引用作者 README，未复现/定位；推测在 SDDC alias/delta 生命周期，不是 codec。
10. **Crystal SDDC 的内存开销**：按代码常量估算（8 MiB 索引 + 8 MiB mutation_seq/4 GiB），未测 RSS/zsmalloc 实际占用。
11. **OPPO LZ4K 是否派生自华为**：常量/结构相似，但无版权头/commit 说明；只能算旁证。
12. **LZ4K 的 K 含义**：没有官方定义；Kirin 是推断。
13. **华为 LZ4K/LZ4KD 的原始内部 commit**：设备源码包不带 git 历史；openEuler 转发未合入；没有 upstream commit id。

### 11.2 风险排序

| 风险 | 等级 | 说明 |
|---|---|---|
| LZ4KDS 读回错误页/零页 | 高 | 作者自述，可能崩应用/system_server；不建议日常 |
| SDDC reference 生命周期/ABA | 高 | 自研 SDDC-lite 的最大难点；错页风险 |
| NEON 汇编正确性/CFI | 中高 | 边界/partial/overlap；CFI 间接调用 |
| lz4hc 写延迟 | 中 | K60 无 recompression，全量写走 HC |
| 模块 CRC/加载 | 中 | MODVERSIONS/签名未实测 |
| acceleration 压缩率下降 | 低 | 只影响容量，不影响正确性 |
| 许可证（lz4armv8） | 中 | 无 SPDX/版权行；需确认 |

---

## 十二、待批问题

无。本任务为只读分析；若需要进入 PoC/补丁实施（P2/P3/P4 或 SDDC-lite），请另行授权。

---

## 附录 A：证据索引

### A.1 溯源

| 结论 | 证据 |
|---|---|
| LZ4K 华为 2020，作者/日期 | `源码/溯源/hz128_lz4k.h:2-5`；`hz128_lz4k_encode.c:631-640` |
| LZ4K “LZ HUAWEI proprietary codec competing with LZ4” | `hz128_lz4k.h:20-21` |
| LZ4K 4–64 KiB 块 | `hz128_lz4k_private.h:106-116`；`hz128_lz4k_encode.c:468-587` |
| LZ4K 双 BSD/GPL | `hz128_lz4k_encode.c:639` |
| LZ4KD 华为 2022，版本 2022.03.20 | `源码/华为_bengal/lib_lz4kd_lz4kd_encode.c:410-417`；`include_linux_lz4kd.h:1-25` |
| LZ4KD delta API | `include_linux_lz4kd.h:106-161,198-247` |
| 华为 SDDC 2022 | `源码/华为_bengal/drivers_block_zram_sddc_sddc.c:1-4` |
| openEuler LZ4K 转发未合入 | 邮件列表 `NSBG5G3NICK3LDNUG6ATI5ZNHFQZ73OJ`（2023-06-30）；Gitee PR !1273/!1277 |
| Crystal 移植 LZ4KD | commit `a276cf10e7d122d89ef6ac0d44a6057de0b1185d`；`crystal_Kconfig:122-132` |
| LZ4KDS 命名/拆分 | commit `5d6a242c...` README 48-50 |
| LZ4KDS 已知读回问题 | commit `5d6a242c...` README 62-64 |
| v3.5 无 `lz4kds` 字面量 | `grep -rn "lz4kds"` 零命中；`crystal_zcomp.c:21-48,163-170` |
| 下游 `lz4kds`/纯 `lz4kd` 拆分 | `源码/溯源/downstream_zcomp.c:40-42,155-235` |
| OPPO 普通 LZ4K 无 delta | `源码/溯源/oppo_lz4k_compress.c:5-6,224`；`oppo_lz4k.c:87` |

### A.2 格式与 API

| 结论 | 证据 |
|---|---|
| 标准 LZ4 token/offset | `源码/k60/lib/lz4/lz4_decompress.c:126-128,263-266` |
| 标准 LZ4 常量 | `k60/lib/lz4/lz4defs.h:73-77,93-94` |
| LZ4 acceleration 默认 1 | `k60/include/linux/lz4.h:66`；`k60/lib/lz4/lz4_compress.c:511-517` |
| LZ4 字典 API | `k60/lib/lz4/lz4_compress.c:775-810,836-937` |
| LZ4 字典解压 | `k60/lib/lz4/lz4_decompress.c:679-693,709-716` |
| LZ4HC 等级范围 3/9/16 | `k60/include/linux/lz4.h:71-73` |
| LZ4HC 固定 level 9 | `k60/crypto/lz4hc.c:52-56` |
| LZ4KD 普通 4 KiB/tag | `sddc_lz4kd_lz4kd_encode.c:18-21,343-346`；`sddc_lz4kd_lz4kd_encode_private.h:28-49` |
| LZ4KD delta 8 KiB/13-bit | `sddc_lz4kd_lz4kd_encode_delta.c:12-20,203-223` |
| LZ4KD delta 解码 | `sddc_lz4kd_lz4kd_decode.c:242-264` |
| LZ4KD 只能自己解 | `sddc_lz4kd_lz4kd.h:19-26,52-53` |
| LZ4KD NEON 只做 repeat_end | `sddc_lz4kd_lz4kd_neon.c:15-49`；`sddc_lz4kd_lz4kd_encode.c:278-282` |

### A.3 zram/crypto 集成

| 结论 | 证据 |
|---|---|
| K60 crypto 无 delta API | `k60/crypto/compress.c:10-26`；全树 grep `compress_delta/EXT_PROP_DELTA` 零命中 |
| Huawei crypto delta 扩展 | `华为_bengal/crypto_lz4kd.c:64-117`；`drivers_block_zram_sddc_zcomp_ext.c:162-180` |
| K60 zram 无状态 | `k60/drivers/block/zram/zcomp.h:10-16`；`zcomp.c:115-147` |
| K60 zram 写/读 | `zram_drv.c:1362-1364,1281-1293` |
| K60 同值页已特判 | `zram_drv.c:1352-1357,1266-1275` |
| K60 无 recompression | `drivers/block/zram/Kconfig` 只有 ZRAM/ZRAM_WRITEBACK/ZRAM_MEMORY_TRACKING |
| K60 comp_algorithm 接受 crypto comp | `zcomp.c:62-72,96-98`；`zram_drv.c:1014-1040` |
| lz4hc 注册-only 模块先例 | `源码/溯源/extra_lz4hc_lz4hc_crypto.c`；`misaka_readme.md:38-41` |
| LZ4KD 注册模块先例 | `源码/溯源/extra_lz4kd_lz4kd_crypto.c`；`extra_lz4kd_Makefile` |
| NEON 解压接入 | commits `8b9f0ce9df`、`755c7455ae`；`lz4armv8/lz4armv8.S` 312 行；`lib_lz4_lz4.c:3264-3304` |
| lz4armv8 无许可证头 | `grep SPDX/Copyright` 零命中 |

### A.4 SDDC

| 结论 | 证据 |
|---|---|
| 四种表示 | `sddc/DESIGN.md:28-36` |
| delta wire 24 B | `sddc/DESIGN.md:94-113`；`sddc_crystal_sddc.c:98-106` |
| exact alias/delta 转换 | `sddc_crystal_sddc.c:2025-2231` |
| 读回 restore | `sddc_crystal_sddc.c:3178-3252,3337-3377` |
| 索引 2^17×8×4 B | `sddc_crystal_sddc.c:38-40,131-138,2626-2629` |
| mutation_seq 8 B/页 | `sddc_crystal_sddc.c:2622-2625` |
| DESIGN 写 65536（滞后） | `sddc/DESIGN.md:177-178` vs 代码 2^17 |
| SDDC 依赖 Crystal zram | `crystal_Kconfig:4-20,112-132`；`crystal_sddc.c` 全文 |
| KUnit 覆盖 codec | `sddc_crystal_sddc_codec_test.c:54-79,110+` |
| 作者性能表 | `5d6a242c.../README.md:66-71` |

---

## 附录 B：执行命令与关键输出

以下命令均为只读检索/下载，未改任何镜像或现有分析文件。

```bash
# 1. 确认 v3.5 tag
gh api repos/whitewhale0612/android_kernel_common_oneplus_sm8750-C16/git/refs/tags/v3.5
# → cdb8a029f30b8cd4fa56d05af3766f09abeb3a28

# 2. 确认 LZ4KD port commit
gh api repos/whitewhale0612/android_kernel_common_oneplus_sm8750-C16/commits/a276cf10e7
# → "crystal_hybridswap: port LZ4KD compression algorithm"

# 3. 下载 C16 源码（raw，单文件）
curl -sL https://raw.githubusercontent.com/whitewhale0612/android_kernel_common_oneplus_sm8750-C16/cdb8a029.../drivers/crystalfrostwork/crystal_hybridswap/sddc/lz4kd/lz4kd_encode.c
curl -sL .../sddc/lz4kd/lz4kd_encode_delta.c
curl -sL .../sddc/lz4kd/lz4kd_decode.c
curl -sL .../sddc/crystal_sddc.c
curl -sL .../sddc/DESIGN.md

# 4. 下载 K60 源码
curl -sL https://raw.githubusercontent.com/NetizenNemo/android_gki_kernel_5.10_common/android12-5.10/crypto/lz4.c
curl -sL .../lib/lz4/lz4_compress.c
curl -sL .../lib/lz4/lz4_decompress.c
curl -sL .../drivers/block/zram/zcomp.c
curl -sL .../drivers/block/zram/zram_drv.c

# 5. 下载华为原始 LZ4KD（bengal 转存）
curl -sL https://raw.githubusercontent.com/CastorDYvaine/linux-huawei-bengal/65f0725c.../lib/lz4kd/lz4kd_encode.c
curl -sL .../crypto/lz4kd.c
curl -sL .../drivers/block/zram/sddc/sddc.c

# 6. 关键 grep
grep -rn "compress_delta|EXT_PROP_DELTA" 源码/k60/crypto 源码/k60/include
# → 零命中（K60 crypto 无 delta API）
grep -rn "CRYPTO_LZ4HC" 源码/k60/arch/arm64/configs
# → 零命中（配置未开）
grep -rn "lz4kds" 源码/oneplus_sm8750-C16
# → 零命中（v3.5 代码无 LZ4KDS 字面量）

# 7. 行数/规模
wc -l 源码/oneplus_sm8750-C16/sddc_crystal_sddc.c
# → 5083
wc -l 源码/oneplus_sm8750-C16/lz4armv8/lz4armv8.S
# → 312
```

关键输出汇总：

- v3.5 tag = `cdb8a029f30b8cd4fa56d05af3766f09abeb3a28`；LZ4KD port = `a276cf10e7d122d89ef6ac0d44a6057de0b1185d`；LZ4KDS 文档 = `5d6a242c375e656097504b02a2cb613ae090028e`。
- K60 `crypto/lz4.c` 只有 `LZ4_compress_default`；`LZ4_compress_fast` 导出但 crypto 层没用；`LZ4_compress_fast_extState` 是 static。
- K60 `CONFIG_CRYPTO_LZ4=y`，`CONFIG_CRYPTO_LZ4HC` 未开；`CONFIG_LZ4HC_COMPRESS=y`（运行内核），`LZ4_compress_HC` 导出。
- K60 zram `zcomp_strm` 无流状态；`comp_algorithm` 走 `crypto_has_comp`，无白名单。
- K60 crypto 无 `coa_compress_delta`/`CRYPTO_ALG_EXT_PROP_DELTA`；Huawei LZ4KD 有这个扩展。
- LZ4KD 普通 4 KiB、delta 8 KiB 窗口；标准 LZ4 是 token + 2 字节 offset；两者不互通。
- Crystal `sddc_crystal_sddc.c` 5,083 行；索引 2×2^17×8×4 B = 8 MiB。
- v3.6 README：LZ4KDS 比率 2.1750 vs LZ4 1.5715（+38.4%），写 124.3 vs 162.0（-23.3%），读 4412.2 vs 4985.5（-11.5%）；已知读回问题。

---

## 附录 C：一句话记忆

- **LZ4K**：华为 2020 的 “LZ HUAWEI”，4–64 KiB 块的独立 codec。
- **LZ4KD**：华为 2022 的 4 KiB + delta 版；D=delta，不是 dedup/HC/LZ4 分支。
- **LZ4KDS**：Crystal 2026 的命名，= LZ4KD + SDDC；不是第三个 codec，且有已知读回 bug。
- **K60 能补的**：NEON 解压、lz4hc 注册/等级、acceleration 旋钮（不建议）。
- **K60 拿不到的**：LZ4KD 格式/delta、SDDC 去重；必须换 codec 或改 zram。

