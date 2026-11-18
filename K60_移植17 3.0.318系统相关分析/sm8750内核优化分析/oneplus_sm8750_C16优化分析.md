# 一加 13T（SM8750 / C16）定制内核：相对上游的全部改动与 K60 可移植性评估

- 分析对象：`https://github.com/whitewhale0612/android_kernel_common_oneplus_sm8750-C16`
- 分支：`6.6.118-13T`（默认分支已清洗为仅含 README；内核源码实际保留在 tag `v3.5` = `cdb8a029f30b8cd4fa56d05af3766f09abeb3a28`，`v3.6` 仅文档提交）
- 上游基线：Android Common Kernel `android15-6.6` / Linux **6.6.118**（KMI 8，Clang r510928）；OPPO/OnePlus 13T（`PKX110`，项目号 `24821`）ColorOS 16 源码 5 次官方同步（2025-10-30 至 2026-07-21）
- 自定义层：2026-07-22 起至 2026-08-10 的 **330 条提交**
- 评估目标：Redmi K60（mondrian，SM8475，骁龙 8+ Gen 1），运行内核 `5.10.257-android12-9-Kirara-26Y08Alkane-nemo`；公开源码 `NetizenNemo/android_gki_kernel_5.10_common`（android12-5.10，SUBLEVEL=245，无 folio、无 MGLRU、BBRv1）
- 方法：`gh api` / GraphQL 拉取提交历史与目录树，raw 单文件按需读取；逐 hunk 阅读关键 diff；未编译、未刷机、未修改任何现有分析文件
- 分析日期：2026-11-18

---

## 一、一句话结论

**该仓库 = ACK 6.6.118 + OPPO 官方 5 次源码同步 + 330 条自定义提交；自定义层以 Crystal Hybridswap（约 2.57 万行）和 HMBIRD 调度类（约 0.64 万行）为核心，叠加大量 6.9–6.14 上游回移与 VM/调度调参。对 K60（5.10 / SM8475）而言，核心创新几乎全部是 B/C 级（内核版本强绑定或 SoC 绑定），低风险可直接移植的只有少量纯配置、PELT/调度特性开关、f2fs 默认项与 VM 调参；Crystal、HMBIRD、MGLRU 回移、Kcompressd 不建议移植。**

---

## 二、仓库定位与基线

### 2.1 仓库事实（已核实）

| 项目 | 事实 |
|---|---|
| 默认分支 | `6.6.118-13T`，最后 push 2026-08-31 |
| 仓库体积/性质 | 3,411,810 KB（约 3.4 GB），非 fork |
| 默认分支内容 | 3 个提交：`5af0d27`（root，无父，仅 `README.md`/`README_EN.md`）、`f4abb6`、`5d6a242`；**源码被移除，仅留文档** |
| tag | `v1.2`–`v3.6`；`v3.4`/`v3.5` 均指向 `cdb8a029`（最后一个内核树），`v3.6` 指向 `5d6a242`（纯文档） |
| 提交总量 | 从 `cdb8a029` 回溯共 1,243,585 个提交（含 ACK 全历史）；2025-01 以前的提交属于上游 |
| 本次分析树 | `v3.5` = `cdb8a029`（下文所有 `文件:行` 均指该树） |

> 说明：默认分支的 `README.md` 顶部写的是「OnePlus 13T SM8750 Custom Kernel / based on Android Common Kernel 6.6.118」，功能清单也以该文档为准；源码快照在 tag 里。

### 2.2 版本与来源链路

1. **ACK 层**：`Makefile` 中 `VERSION=6/PATCHLEVEL=6/SUBLEVEL=118`，`KCFLAGS += -D__ANDROID_COMMON_KERNEL__`；`build.config.common` 写明 `BRANCH=android15-6.6`、`KMI_GENERATION=8`、Clang `r510928`。gKI 配置 `CONFIG_LOCALVERSION="-4k"`（4 KiB page 构建）。
2. **OPPO 官方层**：5 次 `Synchronize code for OnePlus PKX110_16.0.x(CN01)`：
   - `d9170d714a` 2025-10-30（16.0.0.212，+12,458 / −194，合计 12,652 行，108 文件）
   - `652771024e` 2025-12-26（16.0.2.400）
   - `16fe7f198a` 2026-03-31（16.0.5.701）
   - `bce1edf8b0` 2026-06-05（16.0.7.200）
   - `4d611c32be` 2026-07-21（16.0.9.400，300+ 文件，主要是 ACK 月度更新）
3. **自定义层**：`fda2a6f8`（2026-07-22，恢复被 OPPO「OPENSOURCE REQUEST」删除的 sched_ext/HMBIRD）到 `cdb8a029`（2026-08-10），共 **330 条**。作者署名包括 `brokestar233`、`阿菌•未霜`、`whitewhale0612`、`epicmann24`、`EmanuelCN`、`Oleksandr Natalenko` 等，明显是从多个公开项目（CachyOS、sroeschus/uksm、firelzrd/le9uo、epicmann24/Boeffla）收集并适配的合集。

### 2.3 分支命名含义

- `13T`：OnePlus 13T，项目号 `24821`；README 明确「主要开发与验证设备是 OnePlus 13T（项目代号 24821）」。
- `C16`：**推断**为 ColorOS 16（Android 16）。直接证据是 5 次 vendor 同步的版本串均为 `PKX110_16.0.x(CN01)`，以及 README 平台标记为 Android GKI；仓库本身没有一句「C16 = ColorOS 16」的原文。

### 2.4 官方 OPPO 层（相对 ACK 的官方改动，非本仓库作者原创）

第一次同步（16.0.0.212）是 OPPO 的 vendor 集成，核心是：

| 改动 | 证据 |
|---|---|
| 引入完整 sched_ext（`kernel/sched/ext.c` 3,978 行、`include/linux/sched/ext.h` 647 行、`tools/sched_ext/*`） | `d9170d714a` 文件清单 |
| 引入 `include/linux/sched/hmbird.h`（387 行，仅头文件；HMBIRD 实现不在开源树中） | `d9170d714a` |
| `kernel/sched/core.c` 大量 vendor hook 与 class 切换（+190/−138）、`kernel/sched/sched.h` +117 | `d9170d714a` |
| OPLUS ABI 清单 `android/abi_gki_aarch64_oplus`、binder/mm/sched vendor hook 导出 | `d9170d714a`、`652771024e` |
| EROFS `zmap.c`/`zdata.c` 修正、USB gadget 修正、f2fs `lookup_mode`（casefold 性能） | `d9170d714a`、`652771024e` |
| UFS 错误处理路径修正（`ufshcd_err_handler` 锁顺序） | `652771024e` |

后续同步基本是 ACK 稳定版月度更新（arch、BPF、CFI、KVM 等），没有新增「优化」；因此本报告的重点是 330 条自定义提交。

---

## 三、改动总览

### 3.1 提交分组（330 条）

| 主题 | 条数 | 说明 |
|---|---:|---|
| 内存/压缩（Crystal + OPPO vendor） | 61 | Crystal 相关约 50 条（其中 `crystal_hybridswap` 前缀 45 条）+ vendor hybridswap/osvelte 等 |
| 调度/CPU | 56 | HMBIRD、sched/fair、schedutil、topology |
| 内存/VM | 52 | MGLRU 回移、le9uo、Kcompressd、swap/memcg、页分配 |
| 内存（UKSM/KSM） | 24 | UKSM 引入 + 5 条修复 + KSM rmap 优化 |
| 功耗/PM | 18 | cpuidle、pmdomain、wakelock、freezer、IRQ、RCU |
| IO/文件系统 | 12 | f2fs、block/bio、elevator |
| 网络 | 12 | BBRv3、FQ-CoDel、ECN、TCP |
| 编译/架构/库 | 23 | O3、Oryon-1、ARMv8.2、Polly、thinLTO、string/clear_page |
| 其他/驱动/安全 | 72 | module overlay、of overwriter、selinux、bpf、kprobes、qcom_scm 等 |

### 3.2 新增代码规模（关键文件簇）

| 组件 | 行数 | 位置 |
|---|---:|---|
| Crystal Hybridswap | 25,700 | `drivers/crystalfrostwork/crystal_hybridswap/`（core 3,439；zram_drv 6,176；zms 2,940；memcg 2,683；sddc 5,083） |
| HMBIRD 调度类 | 6,686 | `kernel/sched/hmbird/` + `kernel/sched/hmbird.h` |
| UKSM | 5,931 | `mm/uksm.c`（另含 `lib/sradix-tree.c`、`include/linux/uksm.h`） |
| of overwriter | 1,066 | `drivers/of/overwriter/overwrite_config_loader.c` |
| module overlay | 105 + 内嵌 `.ko` | `kernel/module/module_overlay/`（`modules/qcom-scm.ko` 148,088 B） |
| Boeffla wakelock blocker | 236 | `drivers/base/power/boeffla_wl_blocker.c` |
| 合计新增文件路径 | 约 130 | 以 vendor `4d611c32be` 与 `v3.5` 树对比（树 API 有截断，详见 §8） |

### 3.3 配置差异（`gki_defconfig`，vendor → v3.5）

关键项（`arch/arm64/configs/gki_defconfig`）：

```
13  CONFIG_HMBIRD_SCHED=y            （替换 vendor 的 SCHED_CLASS_EXT/SLIM_SCHED）
140 CONFIG_LRU_GEN=y / ENABLED=y
169 CONFIG_TCP_CONG_BBR=y / 170 CONFIG_DEFAULT_BBR=y
277 CONFIG_NET_SCH_FQ_CODEL=y / 280-281 DEFAULT_FQ_CODEL
340 CONFIG_ZRAM=n
649-652 F2FS + COMPRESSION + UNFAIR_RWSEM
675-676 EROFS + EROFS_FS_PCPU_KTHREAD
801-802 ZRAM_MEMORY_TRACKING/WRITEBACK（与 ZRAM=n 并存，已属死配置）
804-807 LTO_CLANG/THIN、LLVM_POLLY、LD_DEAD_CODE_DATA_ELIMINATION
811-817 CRYSTAL_HYBRIDSWAP + WRITEBACK + SDDC + SDDC_LZ4KD + DEF_COMP="lz4kd"
818-819 SET_SWAPPINESS_IN_KERNEL + SWAPPINESS=200
821+    IP_SET 全套
```

`arch/arm64/configs/defconfig` 另有一份非 GKI 全量配置，`CONFIG_KSM=y`（127 行）、`CONFIG_HMBIRD_SCHED=y`（1591 行）。两份配置并存是后文 §8 的一个未验证点（UKSM 依赖 `KSM=y`，而 `gki_defconfig` 没有写 `CONFIG_KSM=y`）。

### 3.4 官方层第一次同步的 108 个文件分类

| 类别 | 文件数 | 代表文件 |
|---|---:|---|
| sched_ext / HMBIRD 集成 | 14 | `kernel/sched/ext.c`（3,978 行）、`ext.h`、`sched.h`、`core.c`、`Kconfig.preempt`、`include/linux/sched/hmbird.h` |
| tools/sched_ext 示例 | 28 | `tools/sched_ext/*` |
| 配置/构建/文档 | 8 | `arch/arm64/configs/{defconfig,gki_defconfig}`、`BUILD.bazel`、`consolidate*.bzl` |
| mm vendor hooks | 8 | `mm/migrate.c`、`mm/rmap.c`、`include/trace/hooks/mm.h` |
| ABI / vendor hooks | 9 | `android/abi_gki_aarch64*`、`drivers/android/vendor_hooks.c`、`include/trace/hooks/*` |
| 锁/RCU/fork/exit | 概念上 10+ | `kernel/locking/*`、`kernel/fork.c`、`kernel/rcu/update.c` |
| 其他（USB/audio/EROFS/OPPO 驱动） | 约 20 | `drivers/usb/gadget/*`、`sound/usb/*`、`fs/erofs/{zdata,zmap}.c`、`drivers/soc/oplus/storage` |

后续 4 次同步以 ACK 月度更新为主（KVM/CFI/BPF/arch 大量文件），外加 UFS 错误处理、f2fs `lookup_mode`、OPPO ABI 增量；它们不是本仓库作者的「优化」，不逐文件展开。

---

## 四、逐项分析

> 约定：每条给出「证据 → 改了什么 → 宣称/效果 → 实现质量与副作用」。commit 哈希均为短哈希，完整信息可在 `gh api repos/.../commits/<hash>` 复核。

### 4.1 内存与压缩

#### 4.1.1 Crystal Hybridswap（约 50 条相关提交，核心中的核心）

**证据**

- 框架：`drivers/crystalfrostwork/crystal_hybridswap/Kconfig:1-30`，`CONFIG_CRYSTAL_HYBRIDSWAP` 明确 `depends on ZRAM=n`，并 `select ZSMALLOC`、`select EVENTFD`。
- 组件：`core.c`（3,439 行，策略/force swapout/写入目标选择）、`zram_drv.c`（6,176 行，自实现 zram 块设备与 `/sys/block/zramX` ABI）、`zms.c`（2,940 行，ZMS 压缩对象打包写回）、`memcg.c`（2,683 行）、`sddc/crystal_sddc.c`（5,083 行，相似性/差分）。
- 引入提交：`8cf99b4090`（`crystalfrostwork: Add Crystal Hybridswap`，+12,970 行）；`63b5ee5cd1`（私有驱动框架）；`b2fc8d2248`/`e8c064ad90`/`7a11ebb382`（导入 OPPO `hybridswap_zram`/osvelte，但在 GKI 配置下未启用，由 Crystal 承担 zram 角色）。
- 配置：`gki_defconfig:811-817` 打开 Crystal + 写回 + SDDC + LZ4KD，默认算法 `"lz4kd"`。
- 文档：`crystal_hybridswap/README_ZH.md:1-40`、`7. 安全性与限制`（390-405 行）。

**改了什么**

- 用私有 zram 驱动替换标准 `CONFIG_ZRAM`，保留 `/dev/zramX`、`/sys/class/zram-control`、`/sys/block/zramX` 常用 ABI。
- ZMS：把压缩后的对象打包进 4 KiB backing block，多个对象共享一个块；支持受控写回、batch-in、quota、寿命限制、失败退避、预取、per-memcg 策略、eventfd 压力通知。
- SDDC：对相同压缩流用 alias、相似数据用 delta；资源不足/校验失败回退普通压缩；LZ4KD 是私有普通算法，LZ4KD+SDDC 对外称 LZ4KDS。
- 另有 `hybridswap_report`、`sddc_stat`、`zms_stat` 等诊断节点。

**宣称效果**

- README 表：LZ4KDS 压缩比 2.1750（LZ4 1.5715、ZSTD 1.9565），4K 随机读 4,412 MiB/s；作者同时给出 **明确警告**（`README.md:64-66`）：

> `LZ4KDS` 仍存在已知的读回稳定性问题：读回时可能读到错误页或零页，进而导致应用崩溃或 `system_server` 崩溃。因此不建议在日常使用中启用。

**实现质量与副作用**

1. **默认配置正好命中作者警告的算法**：`CONFIG_CRYSTAL_HYBRIDSWAP_SDDC=y` + `SDDC_LZ4KD=y` + 默认 `lz4kd` 即 LZ4KDS（README 自述「LZ4KD + SDDC 已独立成为 LZ4KDS」）。这是本仓库最严重的「自相矛盾」：发布说明说不建议日用，随附 GKI 配置却默认启用。
2. 代码刻意使用 page API（在 `core.c`/`zms.c`/`zram_drv.c`/`sddc/*.c` 中 `grep folio` 为 0），这对 5.10 移植是利好；但仍依赖 6.6 的 `zcomp`、`zsmalloc`、memcg 与块层接口。
3. 取代标准 zram 意味着 ROM 的 `zram.ko`/init 脚本必须走全新路径；Crystal 只承诺用户态 ABI，不承诺内部行为（README 第 7 节：force swapout/swapin 都是 best-effort，不是精确事务）。
4. 这批提交里有大量「先做再拆」的痕迹（引入 ZMS block cache 后又 remove、prefetch 与 batchin 反复解耦），说明数据面仍在快速迭代，缺少长期稳定性证据。

#### 4.1.2 MGLRU 上游回移（15 条 mm/mglru + 6 条 mm/vmscan）

**证据**：`4564635533`…`5a51f21ef8` 一组（`mm/vmscan: refactor MGLRU reclaim helper flow`、`mm/mglru: restructure the reclaim loop`、`mm/mglru: use a smaller batch for reclaim`、`mm/mglru: don't abort scan immediately right after aging`、`mm/vmscan: finalize MGLRU reclaim compatibility` 等）。最终 `mm/vmscan.c` 中可见 `get_lruvec_gen_balance()`、`isolate_result`、`apply_proportional_protection()`、`nr_to_scan` 批量化等（`mm/vmscan.c:4889-5700` 一段）。

**改了什么**：把 6.9–6.14 上游 MGLRU 重构（扫描批大小、脏页写回处理、隔离结果记录、按代际大小计算、比例保护）回移到 6.6，并加上 Android vendor hook（`trace_android_vh_isolate_folio_type`）。

**质量**：属于上游成熟系列的回移，方向可靠；但回移量大、与 6.6 原生 MGLRU 交织，`f713e8daf9`「fix build error」说明合并并非一次成功。**K60 5.10 没有 MGLRU，整组不可直接移植**（C）。

#### 4.1.3 UKSM（24 条）

**证据**：`01a783b115`（引入，+5,931 行 `mm/uksm.c`）、`2f85ac1010`（Android preset）、`8babd880b9`（hash strength 16）、`31fa1b7cdc`（CPU 上限 1%）、`b1a7eeacff`（默认 CPU governor）、`327fb62ce9` 等 5 条泄漏/越界修复；`mm/Kconfig:839-878`（`default y`、`choice` 取代 legacy KSM、governor 4=android、sleep 180,000 ms）；`gki_defconfig:808-809` 只给了 governor/sleep 两个值。

**改了什么**：用 UKSM 替换 KSM 策略，全系统匿名页扫描、富区检测、thrash 规避、零页合并；sysfs 调参；默认 `uksm_run=1`（`mm/uksm.c:676`）。

**质量与副作用**：

- 源码仍保留大量 `struct page` API，但也有 81 处 `folio`，属于「6.6 适配版」，不是原始老 UKSM。
- 默认常开会在后台消耗 CPU 做全系统扫描；作者用 Android governor + 180 s sleep 抑制，但 K60 的 8+ Gen 1 与 SM8750 的 CPU 拓扑/能效不同，默认值不能照搬。
- `gki_defconfig` 未设 `CONFIG_KSM=y`，而 UKSM `depends on KSM`；若实际用 `build.config.gki` 的 `DEFCONFIG=gki_defconfig` 构建，UKSM 可能根本没编进去（见 §8）。

#### 4.1.4 le9uo（working-set protection）

**证据**：`768e5977bc`（+321 行，`Documentation/admin-guide/sysctl/vm.rst`、`kernel/sysctl.c`、`mm/Kconfig`、`mm/vmscan.c`）；`mm/Kconfig:525-590` 默认 `ANON_MIN_RATIO=1`、`CLEAN_LOW_RATIO=15`、`CLEAN_MIN_RATIO=4`；`mm/vmscan.c:213-216` 全局开关与比例，`3474-3560` 的 `prepare_workingset_protection()`；`kernel/sysctl.c:2234-2265` 暴露 `vm.workingset_protection`、`vm.anon_min_ratio`、`vm.clean_low_ratio`、`vm.clean_min_ratio`；`mm/mm_init.c:2865` 启动横幅「le9 Unofficial (le9uo) 1.14a by Masahito Suzuki」。

**改了什么**：按节点总内存的百分比，对匿名页与 clean file page 做硬/软保护；在 `shrink_folio_list()` 中直接 `keep_locked`，在 `get_scan_count()` 中强制扫描另一类，并同时改 MGLRU 的 `isolate_folios()`/`get_initial_type_to_scan()`。

**质量**：算法小、语义清楚，是「防抖动」而不是「提速」；但硬保护比例设高会导致无法回收、提前 OOM（Kconfig help 自己写了）。默认 1/15/4 较温和。K60 若移植需把 folio 改回 page，并同时适配非 MGLRU 路径（B）。

#### 4.1.5 Kcompressd-Unofficial

**证据**：`45351b5297`（`include/linux/kcompress.h`、`mm/page_io.c` +161、`mm/vmscan.c` +141、`kernel/sysctl.c`、`mm/mm_init.c`）；最终代码 `mm/page_io.c:188-370`（`do_swapout()`、`kcompressd_store()`、`kcompressd()`），`mm/vmscan.c:8463-8570`（初始化/清理），`kernel/sysctl.c:2050` 默认 `vm.kcompressd=24`。

**改了什么**：仅 kswapd 在 `swap_writepage()` 时把匿名 folio 放入每节点 FIFO，由 `kcompressd` 线程异步执行 zswap/swap 写；FIFO 满时同步写最老 folio；线程带 `PF_MEMALLOC|PF_KSWAPD`。

**质量与副作用**：

- 依赖 6.6 的 `zswap_store(folio)`、`folio`、`scoped_guard`、`mem_cgroup_zswap_writeback_enabled()`；K60 5.10 的 zswap 仍是 frontswap 回调（`zswap_frontswap_store()`），差别是数据面级别，不是改几个函数名。
- 队列深度按「元素数×8 字节」与 `kfifo_len()` 比较，逻辑正确但可读性差；失败/停止路径较完整。
- 只服务 kswapd，直接回收（direct reclaim）仍同步，因此对极端内存压力的改善有限。

#### 4.1.6 swap/memcg 相关回移

| 提交 | 内容 | 证据 |
|---|---|---|
| `c219ba9fbf` | memcg-aware swap 分配：新增 `page_counter_margin()`，`folio_alloc_swap(folio, &error)`、`add_to_swap()` 返回 int，THP swap 失败可用 `-E2BIG` 触发拆分 | `mm/page_counter.c`、`mm/swap_slots.c`、`mm/swap_state.c:177`、`mm/memcontrol.c:7771` |
| `a4bd04bfeb` | 仅匿名页的主动回收：`memory.reclaim` 支持 `swappiness=max`，新增 `MEMCG_RECLAIM_ANON_ONLY`，vmscan 增加 `sc->anon_only` 与 MGLRU 单类型扫描 | `mm/memcontrol.c:6886`、`mm/vmscan.c:132/3229/4908` |
| `f995b9736c` | swap fault 时避免无谓的 LRU drain：在 `do_swap_page()`/`wp_can_reuse_anon_folio()` 先判断 refcount 是否可能复用 | `mm/memory.c`（补丁 hunk） |
| `4dedec23f0` | `folio_add_lru()` 用 `folio_mark_accessed()` 代替 `folio_set_active()` | `mm/swap.c:522` |
| `b10d2a9edf` / `442c529bc7` / `7c5ae7f08d` | swappiness 由内核固定 200，sysctl 只读 0444，移除 memcg swappiness 写接口 | `gki_defconfig:818-819`、`kernel/sysctl.c:2095-2105`、`mm/memcontrol.c`（删除 `mem_cgroup_swappiness_write`） |

**质量/副作用**：这批都是 6.9–6.14 上游系列的忠实回移，思路成熟；但 `swappiness` 只读 + 固定 200 是明显的策略性改动：Android init/厂商脚本若写 `/proc/sys/vm/swappiness` 会失败，cgroup v2 `memory.swappiness` 也不可写。在 K60 上属于「可做但需产品决策」的项。

#### 4.1.7 VM 调参（A 类为主）

| 项 | 最终值 | 证据 | 副作用 |
|---|---|---|---|
| watermark boosting | 关闭（`watermark_boost_factor=0`） | `mm/page_alloc.c:336`（提交 `135396ecfd`） | 减少提前回收，可能增加高水位附近的分配延迟 |
| proactive compaction | 关闭（0） | `mm/compaction.c:1855`（`bcc94e83f6`） | 省 CPU，碎片可能增加 |
| pageblock order（无 THP 时） | `PAGE_ALLOC_COSTLY_ORDER` | `include/linux/pageblock-flags.h:55`（`0276a4313a`） | 仅无 THP 配置生效；K60 有 THP，基本无关 |
| `vfs_cache_pressure` | 100 → 50 | `fs/dcache.c:74`（`ddd11ee6ca`） | 更倾向保留 dentry/inode，内存紧张时回收更慢 |
| `ratelimit_pages` | 32 → 256 | `mm/page-writeback.c:68`（`53948ba184`） | 脏页节流检查变稀，突发写更猛 |
| user/admin reserve | 128 MB/8 MB → 0 | `mm/util.c:832-833`（`45566d282a`/`15933c9cff`） | 用户可吃满内存；紧急分配余量消失 |
| zsmalloc 整页拷贝 | `memcpy` → `copy_page` | `mm/zsmalloc.c:1844`（`4aa6bb8a27`） | 无 |
| zswap 状态导出 | 新增 `zswap_is_enabled()` | `mm/zswap.c:153`（`45351b5297`） | 无 |
| list_lru 读不加锁 | `list_lru_count_one()` 直接读计数 | `mm/list_lru.c`（`2bd90831f7`） | 计数可能瞬时不准，可接受 |
| page_alloc 释放时清 `page->private` | `page->private = 0` | `mm/page_alloc.c:1282`（`9c2935fd5e`） | 修复潜在脏标志泄漏 |
| pageblock 合并时统一 migrate type | 新增 `change_pageblock_range()` 调用 | `mm/page_alloc.c:875/998`（`c056d0fcfa`） | 代码缩进/大括号明显被改乱，语义需复核 |

---

### 4.2 调度与 CPU

#### 4.2.1 HMBIRD 调度类（OPLUS 私有）

**证据**

- 构建：`kernel/Kconfig.preempt:136` `config HMBIRD_SCHED`（帮助文本仍写 sched_ext/BPF，属复制未改）；`kernel/sched/build_policy.c:59-64` 在 `#ifdef CONFIG_HMBIRD_SCHED` 下直接 `#include` 五个 `.c` 文件（不是独立 Makefile）。
- 主体：`kernel/sched/hmbird/hmbird.c` 4,437 行 + `hmbird_sched_proc.c` 646 行 + `hmbird_util_track.c`、`hmbird_shadow_tick.c`、`hmbird_misc.c`；版权头为 `Copyright (c) 2024 OPlus`。
- 集成：`kernel/sched/core.c:99-102` 引入头文件；`1286-1296` 用 `hmbird_enabled()`/`hmbird_can_stop_tick()` 替换 sched_ext 判断；`6851-6975` 新增 `SM_IDLE=-1` 与 idle 快速路径；`d7509abeb2` 是 SM_IDLE 提交。
- 用户态：`hmbird_sched_proc.c:20` `HMBIRD_PROC_PERMISSION 0666`，在 `/proc/hmbird_sched/` 下创建 `scx_enable`、`partial_ctrl`、`cpuctrl_high/low` 等（439-500 行）；`scx_enable` 默认 0，`hmbird_enabled()` 读 `__hmbird_ops_enabled`（`include/linux/sched/hmbird.h:55-56`）。
- 版本探测依赖 DT：`include/linux/sched/hmbird_version.h:21` `"/soc/oplus,hmbird/version_type"`。

**改了什么**：把 OPLUS 基于 sched_ext 改造的 HMBIRD 调度类以 built-in 方式恢复（`fda2a6f8` revert 了 OPPO 的删除提交），并加入 SM_IDLE 空闲重入快速路径、DSQ/remote pull/timeout/irq_work/fork 异常修复。

**质量与副作用**

1. **默认关闭**：`scx_enable=0`，需要 OPLUS 用户态写 `/proc/hmbird_sched/scx_enable` 才启用；K60 没有该用户态，移植后即使编进去也大概率不生效。
2. **0666 权限**：任何应用都能改调度参数（包括 CPU 配额、misfit 阈值、debug），是明确的安全面扩大。
3. 依赖 `p->android_oem_data1`、6.6 sched_class 扩展（`__dequeue_task`、`for_each_active_class`）与 EEVDF 语义；5.10 CFS 没有这些，移植属于重写而非适配（C）。

#### 4.2.2 EAS / schedutil / overutilized

- `9b6843cbe3`：overutilized 判定从「任一 CPU 超载」改为「超载 CPU 数 > domain span/2」；`kernel/sched/fair.c:10747-10802`（`domain_overutilized_cnt`、`threshold = span_weight >> 1`）。
- `0d082fc396`：EAS 能耗计算从每 CPU O(N) 改为预算 `pd_max_util` 后 O(1) 增量；`kernel/sched/fair.c:7938-8111` 一带。
- `f5f5c39b4d` / `9568cc3db1`：schedutil 性能估计与 iowait boost 重构（`sugov_effective_cpu_perf()`、`sg_cpu->bw_min`），`kernel/sched/cpufreq_schedutil.c:52/88/200-224/315-365`。
- `ffbf9befbe`：`need_freq_update` 只在驱动声明 `CPUFREQ_NEED_UPDATE_LIMITS` 时置位，避免多余调频。

**质量**：这些是 6.6–6.12 上游/Android 的成熟改动，方向是减少误判和抖动；但都建立在 6.6 的 `effective_cpu_util()` 签名（带 min/max 指针）与 EAS 结构上。K60 5.10 的 `effective_cpu_util()` 是旧签名，需要成组适配（B）。此外 overutilized 阈值放宽可能让重载场景更晚触发迁移，需实测。

#### 4.2.3 PELT / 调度特性 / 迁移参数

| 项 | 最终值 | 证据 | 评价 |
|---|---|---|---|
| PELT 半衰期 | 32 ms → 16 ms（表 16 项，`LOAD_AVG_MAX 24130`） | `kernel/sched/sched-pelt.h:10-11`（`3b958cd9ca`） | A 类；响应更快、噪声更大 |
| 迁移成本 | 500 ms → 125 ms | `kernel/sched/fair.c:109`（`3d4ef09748` 先设 0，`cf71aed610` 改为 125000） | A 类；比 0 稳，仍需实测 |
| `TTWU_QUEUE` | true → false | `kernel/sched/features.h:39/46` | A 类；减少 IPI 队列，可能增加 rq 锁竞争 |
| `CACHE_HOT_BUDDY` | true → false | `kernel/sched/features.h:22` | A 类；允许 buddy 迁移，牺牲缓存局部性换负载均衡 |
| `child_runs_first` | 0 → 1 | `kernel/sched/fair.c:107` | A 类；fork 后先跑子进程，Android 通常保持 0，属行为改变 |
| `SCHED_FIFO` → `SCHED_RR` | 所有用户设置 FIFO 被改成 RR | `kernel/sched/core.c`（`a420ac6fd5`，`__setscheduler_params`） | 危险：音频/实时线程的时间片语义被改，不建议 |
| `yield` 放弃剩余 vruntime | 仅 `entity_eligible()` 时 `se->vruntime = se->deadline` | `kernel/sched/fair.c:8717-8730` | 6.6 EEVDF 语义，C 类 |
| fork 双 free 修复 | `copy_process()` 失败路径 | `2cecf92769`、`a8ed1bfb77`、`dd95b36751` | 真实 bugfix，B 类（5.10 路径不同） |
| `topology_span_sane()` 加速 | 多级提前退出 | `470b6101c5`/`88b6ea3c7e`/`450f772abd` | B 类 |
| NUMA 代码编译裁剪 | `IS_ENABLED(CONFIG_NUMA_BALANCING)` | `52cd56d785` | A/B 类 |

#### 4.2.4 SM_IDLE

`d7509abeb2` 在 `__schedule()` 增加 `SM_IDLE=-1`：当 `prev == rq->idle`、`rq->nr_running == 0` 且 `hmbird_idle_fastpath_safe()` 时直接复用 `prev`，跳过 pick_next_task。`kernel/sched/core.c:6851/6956-6975/7150`。这是 6.6 `__schedule(unsigned int)` 与 HMBIRD 状态的组合优化，5.10 的 `schedule()`/`__schedule(bool preempt)` 结构不同，**C 类**。

---

### 4.3 cpuidle / PM / wakelock

| 项 | 证据 | 改了什么 / 评价 |
|---|---|---|
| TEO governor 回移 | `a1f8e41c83`，`drivers/cpuidle/governors/teo.c`（15 个 hunk、+649 行） | 把 6.12+ 的 tick/短 idle/intercept 判定整体回移；B 类，API 差异较小但逻辑大 |
| menu governor | `7acde489a4`，`drivers/cpuidle/governors/menu.c:296-310` | tick 已停且预测 < TICK_NSEC 时改用最近 timer；B 类 |
| cpuidle 拒绝 need_resched | `ff4b57505a` | `cpuidle_enter_state()` 前检查；A 类 |
| pmdomain pending IPI | `fc4777dc61` | genpd 在 CPU 掉电前检查 pending IPI；B 类（5.10 有 genpd） |
| power-efficient workqueue 默认 | `4bd1b3c339`，`gki_defconfig:84` | A 类 |
| wakelock 限额 | `702ce4c1c0`，`gki_defconfig` `PM_WAKELOCKS_LIMIT=10`、GC=y | A 类 |
| Boeffla wakelock blocker | `7dc120105b` + `f64516457a`/`46764e9379`，`drivers/base/power/boeffla_wl_blocker.c` | 通用框架，默认屏蔽表是 OPLUS/SM8750 设备名（`boeffla_wl_blocker.h` 的 `LIST_WL_DEFAULT`）；A 类框架，表必须重写 |
| freezer 超时 | `7e4b854fc2`，`kernel/power/process.c:28/83` | 20 s → 0.5 s，退避上限 2 ms；A 类但会让冻结慢的任务失败、suspend 中止 |
| PM wakeup 过度唤醒 | `320cbfe0d0` | `pm_system_wakeup()` 防抖；A/B 类 |
| alarmtimer | `738b8deab2`/`ed29bc22f4` | 减少唤醒失败/延迟；A 类 |
| IRQ 默认单核 | `f275f4eb9d`/`c222c9d919`，`kernel/irq/irqdesc.c:45`、`kernel/irq/manage.c:268` | 默认 affinity 只放 CPU0、强制单 CPU；**不建议**：K60 是 1+3+4 异构，CPU0 是小核，所有 IRQ 压上去会放大延迟 |
| RCU lazy | `49a310a244`，`gki_defconfig:23-27` | `RCU_LAZY=y`、NOCB 全核、boot delay 20 s；K60 5.10 无 `RCU_LAZY`（C），NOCB 部分可用（A） |
| printk 16 MB | `32369595ad`，`kernel/printk/printk.c:21/1159/1184` | 日志缓冲区强制 16 MB（多占约 16 MB 内存）；A 类，仅诊断收益 |

---

### 4.4 IO 与文件系统

| 项 | 证据 | 改了什么 / 评价 |
|---|---|---|
| f2fs ATGC + GC_MERGE 默认开启 | `f2f2e3a853`，`fs/f2fs/super.c:2223-2224` | K60 5.10 的 f2fs 已有 `F2FS_MOUNT_ATGC`/`GC_MERGE`（`fs/f2fs/f2fs.h:98/100`），**A 类**；ATGC 会增加 GC 开销，需实测 |
| f2fs GC 线程 idle | `e0291b6017`/`7260c34c80`/`cdbbc9dd45`，`fs/f2fs/gc.c:242-244` | GC 线程 `SCHED_IDLE` + `IOPRIO_CLASS_IDLE`；A 类；GC 变慢，空间紧张时可能反噬 |
| f2fs 压缩写回计数修复 | `377229cd58`，`fs/f2fs/compress.c:1482-1500` | `dec_page_count()` 放到最后一次访问 sbi 之后；B 类（5.10 代码不同） |
| f2fs `copy_page`/`clear_page` | `bbbc3be86e`/`2a1be16e7a`，`fs/f2fs/segment.c:2700-2720/4414-4433` | A 类 |
| BFQ 编入 | `gki_defconfig:122` `CONFIG_IOSCHED_BFQ=y` | A 类；但默认调度器改成 none，BFQ 实际未启用 |
| 默认 IO 调度器 none | `1aa44029b9`，`block/elevator.c:572` `return NULL;` | A 类；单队列 UFS 上通常没问题，但失去 mq-deadline 的合并/排序 |
| per-CPU bio cache 默认 | `356e1905bc`，`block/bio.c:506-524` | 让 `bio_alloc` 默认走 percpu cache；B 类（5.10 bio 分配路径不同） |
| passthru bio 用 bioset | `7d43b259fc`，`block/blk-map.c` | B 类 |
| 关闭块层 IO 统计 | `73ecec87e5`，`include/linux/blkdev.h:595` | `QUEUE_FLAG_IO_STAT` 默认不置位；**不建议**：`/proc/diskstats`、iostat、部分 Android 统计会失真 |
| EROFS per-CPU kthread | `gki_defconfig:676` | K60 5.10 已有 `EROFS_FS_PCPU_KTHREAD`（`fs/erofs/Kconfig:79`），**A 类** |
| zsmalloc 整页 copy | 见 4.1.7 | A 类 |
| UFS 错误处理（官方层） | `652771024e`，`drivers/ufs/core/ufshcd.c` | 调整 `ufshcd_err_handler` 的 `eh_in_progress` 加锁顺序；A/B 类，属正确性修复 |

---

### 4.5 网络

#### 4.5.1 BBRv3

**证据**：`2900e73810`（`tcp: bbr3: import BBRv3 congestion control`，作者 Oleksandr Natalenko / CachyOS，cherry-pick 自 `09227e49ed67`）+ `45952959fc`/`d29ab201ef`/`962787f52a`/`98ea59c59e`；`net/ipv4/tcp_bbr.c:74` `#define BBR_VERSION 3`，注册 `"bbr"` 与 `"bbr-reno"` 两种 ops（`tcp_bbr.c:2410-2411`）；配套 `net/ipv4/tcp_input.c` 的 CE 事件、TLP、`tx.in_flight` 调整。

**质量**：CachyOS 的 6.16 BBRv3 回移，保留 Android KMI（固定 104 字节私有区、KABI reserve 指针），是这批提交里质量最高的一项。K60 5.10 只有 BBRv1（`tcp_bbr.c` 中 `.name="bbr"`、无 `BBR_VERSION`），要移植需同时带回 `tcp_rate`/`tcp_input` 的配套改动，属于 B 类偏重（或等社区 5.10 端口）。

#### 4.5.2 其他网络项

| 项 | 证据 | 评价 |
|---|---|---|
| BBR 设为默认 | `19a01ba427`，`gki_defconfig:169-170` | A 类；K60 需先有 BBRv3 才有意义 |
| FQ-CoDel 默认 | `4ad269f531`，`gki_defconfig:277-281` | A 类 |
| 默认 ECN | `f4bec1e781`，`tcp_input.c` | A 类；与部分运营商/老旧 AP 可能不兼容 |
| **强制 TCP_NODELAY** | `adbb40cbe2`，`net/ipv4/tcp.c:3563` | **严重问题**：在 `do_tcp_setsockopt()` 主 switch 前无条件 `optname=TCP_NODELAY;`，导致此后所有 `setsockopt`（拥塞算法、MSS、ULP、MD5、REPAIR 等）都被当成 NODELAY。属于语义破坏，不应移植 |
| ipset | `e359ec8e95`，`gki_defconfig:821+` | A 类 |
| af_unix GC 优化 | `edc0f50779` | B 类（6.x 回移） |
| 网络日志防刷屏 | `cc8b91a6c9` | A 类 |
| TCP input 修复 | `2900e73810` 等 | B 类，随 BBRv3 |

---

### 4.6 编译与工具链

| 项 | 证据 | 评价 |
|---|---|---|
| 全内核 -O3 | `19c6c2d3f1` + `init/Kconfig:1418-1420`（默认 `CC_OPTIMIZE_FOR_PERFORMANCE_O3`） | A 类配置，但风险高：代码膨胀、UB 暴露、编译时间增加；AOSP 默认 O2 是有原因的 |
| `-mcpu=oryon-1` | `4a2c88b188`，`Makefile:858-860`，`init/Kconfig:2062-2064`（`ARCH_ORYON` 默认 y） | **C 类**：Oryon 是 SM8750 的核，K60 是 Cortex-X2/A710/A510，指令选择可能不兼容 |
| ARMv8.2-A | `3595697cc0`，`Makefile`（后被 Oryon 提交覆盖） | B 类：K60 支持 v8.2，但收益有限；且 Oryon 覆盖后该 flag 不再全局生效 |
| LLVM Polly | `32429b4c7d`，`arch/Kconfig:854-860`，`Makefile:862-879`，`gki_defconfig:806` | B 类：需要带 Polly 的 Clang；收益对通用内核很小，编译风险大 |
| thinLTO 全线程 | `389bc8a6f8`，`Makefile:1013` | A 类（只影响编译速度） |
| host 工具 -O3 | `19c6c2d3f1`，`Makefile` host flags | A 类 |
| LTO/CFI | `gki_defconfig:104/804-805` | 与 AOSP 默认一致，A 类 |
| arm64 内存/字符串优化 | `268de5a0e8`/`b4cf8b7fd8`/`59cc4a5faa`/`86cf05c21a`/`bf6e87ee82`/`bd7a3b2231` | B 类：汇编与架构相关，需确认 K60 的 cache line/对齐 |
| `int_sqrt` 3× 加速 | `fd6bcdd4f1`/`a9d67e9136` | A 类 |
| LZ4 NEON 解压 | `755c7455ae`/`8b9f0ce9df`，`lib/decompress_unlz4.c`、`crypto/lz4.c`、`fs/erofs/decompressor.c` | B 类：NEON 汇编可移植，但要验证 EROFS 解压路径 |

---

### 4.7 设备适配与 vendor 机制

#### 4.7.1 module overlay（模块拦截/替换）

**证据**：`33531fd8fb`、`ed19f42e53`、`8fa94e2895`；`kernel/module/module_intercept.c`（83 行）、`overlay_files.h`、`convert_overlay.sh`；`kernel/module/main.c:2946-2971` 在 `elf_validity_cache_copy()` 之后、签名检查之前调用 `should_intercept_module()`，命中的模块被内嵌 zstd 数据替换后重新 `module_sig_check()` 与 `elf_validity_cache_copy()`；内嵌 `modules/qcom-scm.ko` 148 KB。

**质量/风险**：机制本身可用（失败走 `free_copy`，不会 double free），但它让内核可以静默替换用户态传入的任何同名模块，且内嵌 payload 是 SM8750 的 `qcom-scm.ko`（用于钉住 vendor blob 16.0.5.701，防止 ARB 熔断）。对 K60：机制可参考（B），payload 完全无用（C）。

#### 4.7.2 of overwriter（启动期改 DT）

**证据**：`14f14745ec` 及后续 22 条；`drivers/of/overwriter/overwrite_config_loader.c` 1,066 行，`early_initcall(overwrite_config_init)`（1017 行）；直接操作 `devtree_lock`/`parent->child` 删除节点、创建属性；配置目录 `overwrite_configs/{23821,24600,24620,24811,24821}/...` 覆盖充电（PPS/UFCS/温控）、`remove_ddrc`、`remove_dsi_timming` 等。

**质量/风险**：直接改内核 DT 内部结构，依赖 `of_private.h` 的布局；配置是设备专用，改错会直接影响充电/显示。K60 上机制可借鉴（B），配置无意义（C）。

#### 4.7.3 OPPO vendor mm 导入

**证据**：`57c8c7273a`（`vendor: Add vendor kernel modules`）、`b2fc8d2248`（`vendor/mm: Import Hybridswap ZRAM`）、`0cd6701530`（`Import osvelte driver`）、`298f789af2`（`oplus kernel mm feature support`）、`7a11ebb382`/`e8c064ad90`；`vendor/mm/Makefile` 无条件 `obj-y += mm_osvelte/ hybridswap_zram/`，但 `hybridswap_zram/Kconfig` 依赖 `!ZRAM`，GKI 配置里没有 `CONFIG_HYBRIDSWAP_ZRAM=y`（只有 Crystal），因此这套 OPPO 实现实际是「导入但未启用」。

#### 4.7.4 其他设备项

| 项 | 证据 | 评价 |
|---|---|---|
| qcom_scm 钉版本 | `5e1ad19a31` + `module_overlay/modules/qcom-scm.ko` | C 类（SM8750 vendor blob/ARB） |
| get_property_from_cmdline | `5f50801256` | A 类工具函数 |
| sysms_finder 充电状态 | `b225f1ca0f` | C/B（OPPO 充电节点） |
| `ZSTD_DEF_LEVEL 3→9` | `7fc8a7cb04`，`crypto/zstd.c:18` | A 类；压缩更慢、比率更高，K60 的 zram/zswap 若用 zstd 可直接改 |
| zram 默认 LZ4/16 GB | `aca21a5b41`，`drivers/block/zram/*` | A 类但**死配置**（`CONFIG_ZRAM=n`），只在未启用 Crystal 的构建里有效 |
| Droidspace | README 宣称，未找到对应 commit/配置 | 未验证 |

---

### 4.8 其他值得记录的改动

| 项 | 证据 | 评价 |
|---|---|---|
| SELinux 小分配栈化 | `41e84cb982`/`23ece1dbe8`，`security/selinux/hooks.c:1352-1410` | A/B 类，避免 `kmalloc`，正确性需看 `len` 上限 |
| SELinux ebitmap u32 | `e094c0b6f3`，`security/selinux/ss/ebitmap.c` | B 类，类型修正 |
| SELinux 去 audit 依赖 | `3da3e07c7b`/`cab16ec504`/`87e01b0ef7` | B 类，行为变化（审计信息减少） |
| mbcache 加锁重构 | `b8d1dc1b9b`，`fs/mbcache.c`（+156 行） | B 类，减少重复 entry 创建；需压力测试 |
| kernfs 小写栈缓冲 | `d415c63b5b`，`fs/kernfs/file.c:313-370` | A 类 |
| BPF 系列修复 | `e025350fd6`/`387eb30ec0`/`19e42d129a`/`971f30039f`/`c0f2f58129`/`d7edbfc822` | B 类，6.x BPF 内部差异 |
| arm64 optprobes | `0266c6df87`/`74894e41f1`/`0f932149c6` | C 类（5.10 arm64 无 optprobes） |
| MADV_FREE per-VMA | `e38a468625` | C 类（5.10 无 per-VMA lock） |
| HMM/zone_device/memremap/vmalloc | `3423bebe91`/`7c2b13a05d`/`07c1da67c2`/`fd2dbad147`/`10b3484076` | C 类（folio/大页设备内存） |
| rtmutex 修复 | `2e295fbb32` | A/B 类 |
| drm/atomic 修复 | `dff5f5547d` | B 类 |
| workqueue 锁优化 | `9ad9e088cc` | B 类 |
| uid_sys_stats/profiling | `9faf8d24a7`/`078e9798cf`/`6159d15f2f` | A/B 类 |
| videobuf2 唤醒 | `eb2f7eb545` | A 类 |
| proc 高阶页分配 | `015d17815c` | A/B 类 |
| `prctl_set_vma` 去动态分配 | `c7f83b6a2f` | A 类 |

---

### 4.9 覆盖性检查：未发现或仅官方层的项

为避免「只挑看到的说」，把任务要求覆盖但本仓库没有独立改动的项列清楚：

| 要求覆盖的项 | 本仓库情况 | 证据 |
|---|---|---|
| EEVDF | 6.6 原生 EEVDF，自定义层只做三处：`PLACE_LAG` 在 `se->vlag==0` 时跳过、yield 时放弃剩余 vruntime、`__dequeue_task` 允许失败（给 HMBIRD 用） | `fair.c:5239`、`8717-8730`、`core.c:2201-2225` |
| WALT | 没有独立 WALT 实现；HMBIRD 自带 SLIM/WALT 利用率跟踪与 `/proc/hmbird_sched/slim_walt*` | `kernel/sched/hmbird/hmbird_util_track.c`、`hmbird_sched_proc.c:592-646` |
| uclamp | 没有独立调参；只有 `task_fits_cpu()`/`compute_energy()` 等既有路径使用 `uclamp_eff_value()`，数值仍是内核默认 | `fair.c:5121-5125`、`7554-7555` |
| cpufreq 驱动 | 无自定义改动；只有 schedutil 策略层 | `kernel/sched/cpufreq_schedutil.c` |
| thermal | 无 thermal 驱动改动；只有 of overwriter 删除 SuperVOOC 温控限制（设备 DT 配置） | `drivers/of/overwriter/overwrite_configs/*/patch3_vooc_temp.conf` |
| THP | 没有 THP sysctl 调参；只有 mTHP swap 拆分（`add_to_swap()` 返回 `-E2BIG`）与 `MADV_FREE` per-VMA 回移 | `mm/swap_state.c:177`、`e38a468625` |
| KSM | 被 UKSM 的 `choice` 取代（`CONFIG_KSM_LEGACY` 默认 n） | `mm/Kconfig:829-859` |
| zswap | 无独立策略改动；Kcompressd 依赖 `zswap_store()`，Crystal 取代 zram | `mm/page_io.c:188-210` |
| Binder | **未发现任何 Binder 优化**；官方层 `drivers/android/binder.c` 在该次同步中为 0 增 0 删，仅 `include/trace/hooks/binder.h` 有 1 行 hook 变化 | `d9170d714a` 文件清单 |
| PGO / BOLT | **未发现** PGO/BOLT 相关提交或配置 | 330 条提交清单 |
| vendor hooks | 官方层新增/导出 mm、filemap、sched、binder hooks；自定义层的 HMBIRD 直接改 sched_class，不依赖 hook | `d9170d714a`、`652771024e`、`kernel/sched/hmbird/*` |
| netfilter | 无自定义规则/框架改动；只打开 ipset 与 IPv6 NAT 配置 | `gki_defconfig:821-844` |
| UFS | 无性能调参；只有官方层的错误处理锁顺序修复 | `652771024e` |

---

## 五、可移植性评级总表（A/B/C 全覆盖）

> A＝可直接（纯配置、独立子系统或与版本无关的小改）；B＝需适配（6.6 API 差异，需改写并测试）；C＝不可移植/成本不成比例（SoC 绑定或依赖 5.10 不存在的基础设施）。

### 5.1 内存与压缩

| # | 项目 | 关键证据 | 评级 | 理由 |
|---|---|---|---|---|
| M1 | Crystal Hybridswap 框架 | `Kconfig:1-30`、`core.c` 3,439 行、`gki_defconfig:811-817` | B（重） | page API 为主，利于移植；但 25.7k 行、替换 zram、依赖 6.6 zcomp/memcg/块层，且未上游评审 |
| M2 | ZMS 打包写回 | `zms.c` 2,940 行 | B（重） | 属 M1 数据面 |
| M3 | SDDC 相似性压缩 | `sddc/crystal_sddc.c` 5,083 行 | B/C | 依赖 4 KiB page + 私有 LZ4KD；K60 是 4K 页，但 codec 无上游验证 |
| M4 | LZ4KD/LZ4KDS | `a276cf10e7`、`Kconfig` SDDC_LZ4KD | C（风险） | 作者自述读回可能错误页/零页；默认配置却启用 |
| M5 | UKSM | `mm/uksm.c` 5,931 行、`mm/Kconfig:839-878` | B | 5.10 有社区 port；本树混用 folio，需改写 |
| M6 | le9uo | `mm/vmscan.c:213-216/3474-3560`、`mm/Kconfig:525-590` | B | 逻辑独立；需 folio→page 与 MGLRU/非 MGLRU 双路径适配 |
| M7 | Kcompressd | `mm/page_io.c:188-370`、`mm/vmscan.c:8463-8570` | C | 依赖 `zswap_store(folio)`、`scoped_guard`、MGLRU；5.10 是 frontswap |
| M8 | MGLRU 回移 | `4564635533`…`5a51f21ef8` | C | K60 5.10 无 MGLRU（`mm/vmscan.c` 无 `lru_gen`） |
| M9 | memcg-aware swap 分配 | `c219ba9fbf` | C | `folio_alloc_swap`、mTHP、`page_counter_margin` 均非 5.10 |
| M10 | 匿名页主动回收 | `a4bd04bfeb`、`mm/memcontrol.c:6886` | B | `memory.reclaim` 5.10 已有；MGLRU 分支 C，非 MGLRU 可改 |
| M11 | swap fault 减少 LRU drain | `f995b9736c`、`mm/memory.c` | C | 依赖 6.6 folio/refcount 语义 |
| M12 | `add_to_swap()` 返回 `-E2BIG` | `c219ba9fbf`、`mm/swap_state.c:177` | C | mTHP swap 拆分语义 |
| M13 | page_alloc 合并/migrate type/private | `mm/page_alloc.c:875/998/1282` | B | 通用 bugfix，但 5.10 页分配器结构不同；合并 hunk 缩进被改乱，需复核 |
| M14 | 关闭 watermark boosting | `mm/page_alloc.c:336` | A | 纯默认值 |
| M15 | 关闭 proactive compaction | `mm/compaction.c:1855` | A | 纯默认值 |
| M16 | 无 THP 时 pageblock 降为 costly order | `include/linux/pageblock-flags.h:55` | A | 条件编译；K60 有 THP 时无影响 |
| M17 | `vfs_cache_pressure=50` | `fs/dcache.c:74` | A | 纯默认值 |
| M18 | `ratelimit_pages=256` | `mm/page-writeback.c:68` | A | 纯默认值，有副作用 |
| M19 | user/admin reserve=0 | `mm/util.c:832-833` | A | 纯默认值，有 OOM 风险 |
| M20 | swappiness=200 且只读 | `kernel/sysctl.c:2095-2105` | A | 配置+策略；会阻止用户态写入 |
| M21 | zsmalloc copy_page | `mm/zsmalloc.c:1844` | A | 等价替换 |
| M22 | zswap_is_enabled() | `mm/zswap.c:153` | A | 新增导出 |

### 5.2 调度/CPU

| # | 项目 | 关键证据 | 评级 | 理由 |
|---|---|---|---|---|
| S1 | HMBIRD 调度类 | `kernel/sched/hmbird/*` 6.4k 行、`core.c:99-102/1286-1296` | C | 6.6 sched_class/EEVDF + OPLUS DT/用户态；5.10 CFS 无法直接套 |
| S2 | sched_ext 基线 | `kernel/sched/ext.c` 3,978 行 | C | 5.10 无 sched_ext |
| S3 | SM_IDLE 快速路径 | `core.c:6851/6956-6975/7150` | C | 6.6 `__schedule` 结构 |
| S4 | overutilized 阈值 | `fair.c:10747-10802` | B | 6.6 EAS 结构；思路可借 |
| S5 | EAS O(N)→O(1) | `fair.c:7938-8111`（`0d082fc396`） | B | 6.6 `effective_cpu_util` 签名 |
| S6 | schedutil 性能估计重构 | `cpufreq_schedutil.c:200-365`（`f5f5c39b4d`） | B | 6.6 签名差异 |
| S7 | iowait boost 重构 | `cpufreq_schedutil.c:298-365`（`9568cc3db1`） | B | 同上 |
| S8 | PELT 半衰期 16 ms | `sched-pelt.h:10-11` | A | 常量表替换 |
| S9 | migration_cost=125 ms | `fair.c:109` | A | 单常量 |
| S10 | TTWU_QUEUE off | `features.h:39/46` | A | 特性开关 |
| S11 | CACHE_HOT_BUDDY off | `features.h:22` | A | 特性开关 |
| S12 | child_runs_first=1 | `fair.c:107` | A | 行为改变 |
| S13 | SCHED_FIFO→RR | `core.c`（`a420ac6fd5`） | A（不建议） | 破坏 RT 语义 |
| S14 | yield 放弃 vruntime | `fair.c:8717-8730` | C | EEVDF |
| S15 | fork 双 free 修复 | `2cecf92769`/`a8ed1bfb77` | B | 真实 bugfix，需按 5.10 路径改写 |
| S16 | topology_span_sane 加速 | `470b6101c5`/`88b6ea3c7e` | B | 结构体差异 |
| S17 | idle balance 清理 | `64c8066f6c`/`a3eb5311f5`/`352182b3da` | B | 6.6 函数拆分 |
| S18 | asym priority 用容量 | `fair.c:128-131` | B | 依赖 `arch_scale_cpu_capacity`，5.10 有 |
| S19 | NUMA 代码编译裁剪 | `52cd56d785` | A/B | 配置条件 |
| S20 | SCHED_CLUSTER | `gki_defconfig:85` | C | 5.10 无该配置 |
| S21 | RT/deadline 小修 | `dbecaa8bae` 等 | A/B | 通用修复 |

### 5.3 功耗/PM

| # | 项目 | 证据 | 评级 | 理由 |
|---|---|---|---|---|
| P1 | menu governor 改进 | `menu.c:296-310` | B | 5.10 cpuidle API 相近，需小改 |
| P2 | TEO 6.12 回移 | `teo.c` +649 行 | B | 逻辑大但 API 差异小 |
| P3 | need_resched 拒绝 idle | `ff4b57505a` | A | 单点检查 |
| P4 | pmdomain pending IPI | `fc4777dc61` | B | genpd 存在，实现需适配 |
| P5 | power-efficient wq 默认 | `gki_defconfig:84` | A | 配置 |
| P6 | wakelock 限额/GC | `gki_defconfig:78-81` | A | 配置 |
| P7 | Boeffla blocker | `boeffla_wl_blocker.c` | A（框架） | 5.10 有成熟 port；默认表需重写 |
| P8 | freezer 超时 0.5 s | `process.c:28/83` | A | 单常量，有 suspend 失败风险 |
| P9 | alarmtimer/PM wakeup | `738b8deab2`/`320cbfe0d0` | A/B | 通用 |
| P10 | IRQ 单核 | `irqdesc.c:45`/`manage.c:268` | A（不建议） | 异构 SoC 上风险高 |
| P11 | RCU_LAZY | `gki_defconfig:23` | C | 5.10 无该选项 |
| P12 | RCU NOCB 全核 | `gki_defconfig:26` | A | 5.10 支持 NOCB |
| P13 | printk 16 MB | `printk.c:21/1159` | A | 多占 16 MB |

### 5.4 IO/文件系统

| # | 项目 | 证据 | 评级 | 理由 |
|---|---|---|---|---|
| I1 | f2fs ATGC/GC_MERGE | `super.c:2223-2224`；K60 `f2fs.h:98/100` | A | K60 f2fs 已支持 |
| I2 | f2fs GC idle/ioprio | `gc.c:242-244` | A | 通用 |
| I3 | f2fs 压缩写回修复 | `compress.c:1482-1500` | B | 5.10 代码路径不同 |
| I4 | f2fs copy_page/clear_page | `segment.c:2700-2720/4414` | A | 等价替换 |
| I5 | BFQ 编入 | `gki_defconfig:122` | A | 配置 |
| I6 | 默认 none 调度器 | `elevator.c:572` | A | 行为改变 |
| I7 | per-CPU bio cache | `bio.c:506-524` | B | 5.10 分配路径不同 |
| I8 | passthru bioset | `blk-map.c` | B | 同上 |
| I9 | 关闭 IO 统计 | `blkdev.h:595` | A（不建议） | 影响 diskstats/监控 |
| I10 | EROFS per-CPU kthread | `gki_defconfig:676`；K60 `erofs/Kconfig:79` | A | K60 已支持 |
| I11 | EROFS zmap/zdata 修复（官方层） | `652771024e` | A/B | 正确性修复 |
| I12 | UFS 错误处理（官方层） | `ufshcd.c` | A/B | 正确性修复 |

### 5.5 网络

| # | 项目 | 证据 | 评级 | 理由 |
|---|---|---|---|---|
| N1 | BBRv3 | `tcp_bbr.c:74/2410`、`2900e73810` | B（重） | 5.10 是 BBRv1，需带 tcp_rate/input 配套 |
| N2 | BBR 默认 | `gki_defconfig:169-170` | A | 配置 |
| N3 | FQ-CoDel 默认 | `gki_defconfig:277-281` | A | 配置 |
| N4 | 默认 ECN | `f4bec1e781` | A | 配置 |
| N5 | 强制 TCP_NODELAY | `tcp.c:3563` | A（**禁止**） | 破坏所有 setsockopt |
| N6 | BBRv3 TCP 配套 | `tcp_input.c` 15 hunk | B | 随 N1 |
| N7 | ipset | `gki_defconfig:821+` | A | 配置 |
| N8 | af_unix GC | `edc0f50779` | B | 6.x 回移 |
| N9 | 网络日志防刷屏 | `cc8b91a6c9` | A | 通用 |
| N10 | BPF stream parser | `gki_defconfig` | A | 配置 |

### 5.6 编译/架构

| # | 项目 | 证据 | 评级 | 理由 |
|---|---|---|---|---|
| C1 | 全内核 -O3 默认 | `init/Kconfig:1418-1420` | A（风险） | 配置；代码膨胀/UB 风险 |
| C2 | `-mcpu=oryon-1` | `Makefile:858-860`、`init/Kconfig:2062` | C | SM8750 专属 |
| C3 | ARMv8.2-A | `3595697cc0` | B | K60 支持，收益有限 |
| C4 | Polly | `arch/Kconfig:854-860`、`Makefile:862-879` | B | 需 Polly 工具链，收益小 |
| C5 | thinLTO 全线程 | `Makefile:1013` | A | 编译速度 |
| C6 | host -O3 | `Makefile` host flags | A | 编译速度 |
| C7 | LTO/CFI | `gki_defconfig:104/804-805` | A | 与 AOSP 一致 |
| C8 | arm64 内存/字符串汇编 | `268de5a0e8` 等 | B | 架构相关，需验证 |
| C9 | int_sqrt 3× | `fd6bcdd4f1` | A | 数学函数 |
| C10 | LZ4 NEON 解压 | `755c7455ae`/`8b9f0ce9df` | B | 需验证 EROFS/crypto 路径 |

### 5.7 设备/vendor/其他

| # | 项目 | 证据 | 评级 | 理由 |
|---|---|---|---|---|
| V1 | module overlay 机制 | `main.c:2946-2971`、`module_intercept.c` | B | 6.6 module loader 结构；5.10 可仿写 |
| V2 | module overlay payload | `modules/qcom-scm.ko` 148 KB | C | SM8750 vendor blob/ARB |
| V3 | of overwriter 机制 | `overwrite_config_loader.c:1017` | B | 依赖 `of_private.h` 内部结构 |
| V4 | of overwriter 配置 | `overwrite_configs/{23821,24811,24821,...}` | C | OPLUS 设备专用 |
| V5 | vendor hybridswap/osvelte | `vendor/mm/Makefile`、`Kconfig` | B/C | 依赖 OPPO 用户态；且与 Crystal 功能重叠 |
| V6 | qcom_scm 钉版本 | `5e1ad19a31` | C | SM8750 专属 |
| V7 | sysms_finder | `b225f1ca0f` | C/B | OPPO 充电节点 |
| V8 | get_property_from_cmdline | `5f50801256` | A | 通用工具 |
| V9 | zstd 默认等级 9 | `crypto/zstd.c:18` | A | 单常量 |
| V10 | zram 默认 LZ4/16 GB | `aca21a5b41` | A（死配置） | `CONFIG_ZRAM=n` 下不生效 |
| V11 | Droidspace 支持 | README，无对应提交 | 未验证 | 未找到实现证据 |
| O1 | SELinux 小分配栈化 | `hooks.c:1352-1410` | A/B | 通用优化 |
| O2 | SELinux ebitmap u32 | `ebitmap.c` | B | 类型修正 |
| O3 | mbcache 重构 | `mbcache.c` +156 行 | B | 需压力测试 |
| O4 | kernfs 小写栈缓冲 | `file.c:313-370` | A | 通用 |
| O5 | BPF 系列 | 6 条提交 | B | 6.x 内部差异 |
| O6 | arm64 optprobes | 3 条提交 | C | 5.10 无 optprobes |
| O7 | MADV_FREE per-VMA | `e38a468625` | C | 5.10 无 per-VMA lock |
| O8 | HMM/zone_device/memremap | 4 条提交 | C | folio/大页设备内存 |
| O9 | rtmutex 修复 | `2e295fbb32` | A/B | 通用 |
| O10 | drm/atomic 修复 | `dff5f5547d` | B | 通用 |
| O11 | workqueue 锁优化 | `9ad9e088cc` | B | 6.x 结构 |
| O12 | uid_sys_stats/profiling | 3 条提交 | A/B | 通用 |
| O13 | videobuf2 唤醒 | `eb2f7eb545` | A | 通用 |
| O14 | proc 高阶页分配 | `015d17815c` | A/B | 通用 |
| O15 | `prctl_set_vma` 去动态分配 | `c7f83b6a2f` | A | 通用 |

---

## 六、对 K60 的建议

### 6.1 值得移植（按优先级）

**P0：低成本、可当天做 A/B 实验**

1. **调度特性开关**：`TTWU_QUEUE=false`、`CACHE_HOT_BUDDY=false`（`kernel/sched/features.h`）——两行，K60 5.10 同名特性存在（`features.h:33/52`），可直接改并 A/B 对比。
2. **PELT 半衰期 16 ms**（`kernel/sched/sched-pelt.h`）——替换常量表；这会改变所有负载的响应曲线，不是纯收益项，必须单独 A/B。
3. **`migration_cost` 从 500 ms 降到 125 ms**（`fair.c`）——单常量；不要学提交里的 0。
4. **f2fs 默认 ATGC + GC_MERGE**（`fs/f2fs/super.c`），**GC 线程 idle + ioprio idle**（`fs/f2fs/gc.c`）——K60 f2fs 已具备这两个 mount option；注意 ATGC 会增加 GC 开销。
5. **VM 调参**：`vfs_cache_pressure=50`、`watermark_boost_factor=0`、`compaction_proactiveness=0`、`ratelimit_pages=256`、`user/admin_reserve_kbytes=0`（逐项 A/B，不建议一次全上）。
6. **`ZSTD_DEF_LEVEL` 3→9**（若 K60 的 zram 使用 zstd）——单常量，压缩率换 CPU。
7. **Boeffla wakelock blocker**（`drivers/base/power/boeffla_wl_blocker.c`）——可直接移植 5.10 成熟版本；但默认屏蔽表必须按 K60 重写（不要照搬 OPLUS 的 `eventpoll`、`[timerfd]`、`IPA_WS` 等）。
8. **kernfs 栈缓冲 / int_sqrt / clear_page 对齐 / zsmalloc copy_page**——小改动，无行为风险。

**P1：中等成本、收益需实测**

1. **UKSM**：5.10 有社区 port；建议以 5.10 版 UKSM 为基础，而不是直接搬本树的 6.6 版。默认 governor/sleep 需按 K60 调（不要默认 180 s 全系统扫描）。
2. **le9uo**：把 `mm/vmscan.c` 的保护逻辑按 page API 重写，非 MGLRU 路径即可；默认 1/15/4 可先关（`workingset_protection=0`）观察。
3. **BBRv3**：等/找 5.10 端口；直接搬 6.6 版会连带 `tcp_rate`、`tcp_input`、TSO 记账一大片。
4. **cpuidle TEO/menu 更新**：API 差异较小，值得回移；重点在短 idle 与 tick 已停场景。
5. **f2fs 压缩写回计数修复**（`377229cd58`）与 EROFS/UFS 正确性修复——按 5.10 代码适配。
6. **per-CPU bio cache / passthru bioset**：5.10 块层可改，但需 IO 压力测试。

**P2：仅在有明确需求时**

- **Crystal Hybridswap**：如果 K60 目标就是「zram 兼容 + 写回 + 去重」，它是最完整的方案；但 25.7k 行、默认 LZ4KDS 有已知读回 bug、替换标准 zram，移植与验证成本极高。更稳妥的路线是保留 K60 现有 zram/zswap，只移植 ZMS 的「压缩流打包写回」思想。
- **Kcompressd**：需要把 zswap 从 frontswap 回调改成 `zswap_store(folio)` 语义，属于数据面重写，不建议。
- **MGLRU 回移**：5.10 没有 MGLRU；如果要 MGLRU，应该整体升级到 6.1+，而不是把这 21 条补丁搬到 5.10。

### 6.2 不建议移植（看着好但无收益/有害）

| 项 | 原因 |
|---|---|
| HMBIRD | 6.6 sched_class/EEVDF + OPLUS DT/用户态；K60 没有 `scx_enable` 写入方，编进去也默认关闭 |
| `-mcpu=oryon-1` | SM8750 专属核，K60 的 Cortex-X2/A710/A510 不保证兼容 |
| 全内核 -O3 / Polly | 收益缺少量化，代码膨胀与 UB 风险实在；Polly 还依赖特殊 Clang |
| `SCHED_FIFO→SCHED_RR` | 破坏音频/实时线程语义 |
| 强制 `TCP_NODELAY` | 破坏所有 `setsockopt`，是明确 bug |
| IRQ 默认单核 | K60 是 1+3+4 异构，全部 IRQ 压 CPU0 会放大延迟 |
| 关闭块层 IO 统计 | `/proc/diskstats`、iostat、部分 Android 监控失真 |
| 默认 IO 调度器 none | 收益不明确，失去 mq-deadline 的合并/排序 |
| freezer 0.5 s | 冻结慢任务会失败，suspend 可能反复中止；K60 上建议保留 20 s 或折中 |
| qcom_scm 钉版本 / module overlay payload / of overwriter 配置 | SM8750/OPLUS 设备专用 |
| zram 默认 LZ4/16 GB | `CONFIG_ZRAM=n` 下是死配置 |
| printk 16 MB | 只对抓日志有收益，常驻多占 16 MB |

---

## 七、与 memcomp 6.12.23 的关系（一页）

**基线差距**：本仓库是 ACK `android15-6.6` / Linux **6.6.118**（KMI 8）；memcomp RFC v1 的基线是 Linux **6.12.23**（另有 `android16-6.12` 分支，KMI 9）。6.6 与 6.12 之间差 6 个稳定版，memcomp 依赖的 maple tree、per-VMA lock、mTHP、zswap 新 API 在 6.6 上要么没有、要么形态不同；memcomp 的 8 条前置提交只保证 6.12 可跑，不覆盖 6.6。

**功能定位差异**：

| 维度 | Crystal Hybridswap（本仓库） | memcomp（6.12.23） |
|---|---|---|
| 对外形态 | zram 兼容块设备 + `/sys/block/zramX` + 扩展 sysfs/debugfs | 无块设备；PTE 中放 16 字节 token，直接压缩进 zsmalloc |
| 写回 | ZMS 把压缩对象打包进 4 KiB backing block，写块设备 | 可选写回 raw/packed swap slot |
| 去重/相似性 | SDDC（alias + delta）、LZ4KD | 无相似性压缩，只有整页压缩 |
| 用户态 ABI | 标准 zram ABI 优先 | 无稳定 ABI，RFC 阶段 |
| 测试 | 作者自测压缩比/吞吐（README 表），无手机数据 | 965 次 KVM 启动的正式对比；无手机数据 |
| 成熟度 | 已合入定制内核但默认算法有已知读回 bug | RFC v1，未上游 |

**如果未来 K60 换 6.6/6.12**：

- 两者在「匿名页压缩存储」这一层是**替代关系**，不能叠加：Crystal 接管 `/dev/zramX` 与 swap 写回；memcomp 接管 PTE token 与 refault。
- 本仓库的 MGLRU 回移、le9uo、Kcompressd、memcg-aware swap 属于 VM 策略层，与 memcomp 可以共存，但需要重新验证交互（尤其 le9uo 的硬保护与 memcomp 的 workingset feedback）。
- memcomp 的白皮书数据显示「无真实 swap 时单页 refault p99 比 zram+lz4 低 49%」，但它也承认「有真实 swap + lz4 时单页 refault p99 是 zram 的 4.8 倍」；Crystal 的强项是写回与去重。选型应看 K60 的目标：要 zram 兼容/写回选 Crystal 系，要低 refault 延迟且能改 PTE 选 memcomp。
- 现实建议：K60 当前 5.10 两条都上不了；若升级内核，优先 6.12（memcomp 原生基线），而不是 6.6。

---

## 八、未验证项与风险

1. **未编译、未启动、未刷机**：本报告是静态源码分析；所有「效果」均来自提交信息/README/代码推断，没有 K60 或 OnePlus 13T 上的实测数据。
2. **默认分支与 tag 的差异**：默认分支只有 README；分析树取 `v3.5`。若作者在 tag 之外还有未推送修改，本报告看不到。
3. **两份 defconfig 的取舍**：`build.config.gki` 指定 `DEFCONFIG=gki_defconfig`，但 `gki_defconfig` 没有 `CONFIG_KSM=y`，而 UKSM `depends on KSM`；`arch/arm64/configs/defconfig` 有 `CONFIG_KSM=y`。因此 UKSM 在实际发布构建中是否编译进去，未能确认。
4. **Polly 工具链**：`CONFIG_LLVM_POLLY=y` 需要 Clang 编译时带 Polly；AOSP 预编译 Clang 是否包含 Polly 未验证，若不含则构建失败或该配置被丢弃。
5. **LZ4KDS 读回 bug**：README 明确警告，但未给出复现条件/修复版本；无法判断当前 4 KiB 构建的实际触发率。
6. **HMBIRD 默认状态**：`scx_enable` 默认 0，是否被 OPLUS 用户态在开机时写入未验证；K60 上没有该用户态。
7. **树 API 截断**：GitHub `git/trees?recursive=1` 在 73,820 项处截断，新增文件清单可能漏掉排序靠后的路径；本报告用提交文件清单和源码阅读补齐关键项。
8. **部分提交标题截断/乱码**：GraphQL `messageHeadline` 在 80 字符处截断；少数中文提交是 GBK 编码，GitHub 显示为乱码（如「默认采用 none 作为 io 调度器」）。附录保留原样并标注。
9. **K60 运行内核 5.10.257 vs 公开源码 5.10.245**：运行内核领先约 9 个月，可能已包含本报告建议的部分补丁（例如 zstd 等级、f2fs 修复）；移植前应以设备实际源码/配置复核。
10. **性能结论**：Crystal README 的压缩比/吞吐是作者自测；memcomp 的数据是 KVM 客户机；两者都不能直接外推到 K60。

---

## 九、附录：330 条自定义提交清单（按主题分组）

> 说明：以下为 2026-07-22 至 2026-08-10、位于 OPPO 官方同步（`4d611c32be`）之后的全部提交。标题中的「…」是 GitHub 在 80 字符处的截断；少数中文标题为原始 GBK 编码，显示为乱码。

### 内存/压缩（Crystal + OPPO vendor）（61）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `cdb8a029f3` | 2026-08-10 | crystal: add SDDC integrity diagnostics and attribution |
| 2 | `e48ac7a353` | 2026-08-10 | crystal: optimize SDDC reference read locking |
| 3 | `159f3374e6` | 2026-08-09 | crystal_hybridswap: remove ZMS clean cache |
| 4 | `6aba58f283` | 2026-08-07 | crystal_hybridswap: adapt SDDC to ZMS |
| 5 | `8d64a0e7cd` | 2026-08-07 | crystal_hybridswap: port SDDC |
| 6 | `a276cf10e7` | 2026-08-07 | crystal_hybridswap: port LZ4KD compression algorithm |
| 7 | `11c4627b68` | 2026-07-31 | crystal_hybridswap: batch writeback by class |
| 8 | `b91ffb34fd` | 2026-07-22 | crystalfrostwork: Enable private drivers by default |
| 9 | `9d7ba7e5db` | 2026-07-22 | crystal_hybridswap: promote ZMS prefetch from clean cache |
| 10 | `f4820707ff` | 2026-07-22 | crystal_hybridswap: enlarge ZMS clean cache and evict on fullness dow… |
| 11 | `457992cb34` | 2026-07-22 | crystal_hybridswap: limit bd_stat to data-path ZMS I/O |
| 12 | `e4a2021779` | 2026-07-22 | crystal_hybridswap: derive app_uid from memcg tasks |
| 13 | `55a40676c4` | 2026-07-22 | crystal_hybridswap: account quota by ZMS physical writes |
| 14 | `1f4095cbb1` | 2026-07-22 | crystal_hybridswap: cache clean ZMS block data in a bounded LRU |
| 15 | `8cc48f1c95` | 2026-07-22 | crystal_hybridswap: decouple prefetch from batchin and drop UNDER_WB |
| 16 | `63f7092188` | 2026-07-22 | crystal_hybridswap: make ZMS block ref put fully lockless |
| 17 | `7c10b0553d` | 2026-07-22 | crystal_hybridswap: shard ZMS locking, defer writeback, add lockless … |
| 18 | `ef57828b4f` | 2026-07-22 | crystal_hybridswap: release zms->lock during I/O and add cached read … |
| 19 | `988c8e24f5` | 2026-07-22 | crystal_hybridswap: streamline ZMS writeback and reads |
| 20 | `891c943164` | 2026-07-22 | crystal_hybridswap: improve zms block allocation heuristics |
| 21 | `e350e051f3` | 2026-07-22 | crystal_hybridswap: share zms size class helpers |
| 22 | `c947d44980` | 2026-07-22 | crystal_hybridswap: drop under_wb wait stats |
| 23 | `4e3a6f5707` | 2026-07-22 | crystal_hybridswap: add dedicated HIGHPRI workqueue for read path and… |
| 24 | `53eba9c35b` | 2026-07-22 | crystal_hybridswap: expose prefetch and under_wb telemetry and sysfs |
| 25 | `2ece3968ba` | 2026-07-22 | crystal_hybridswap: add prefetch TTL, scoring, and background reclaim |
| 26 | `195ac818c7` | 2026-07-22 | crystal_hybridswap: remove ZMS block cache mechanism |
| 27 | `2962990663` | 2026-07-22 | crystal_hybridswap: expose prefetch and under_wb telemetry and sysfs |
| 28 | `54176d5e1a` | 2026-07-22 | crystal_hybridswap: implement prefetch and under_wb logic in zram driver |
| 29 | `dfb1b54392` | 2026-07-22 | crystal_hybridswap: update ZMS block allocation and background logic |
| 30 | `40c0bcf8be` | 2026-07-22 | crystal_hybridswap: export batchin ZMS telemetry |
| 31 | `b93df3265c` | 2026-07-22 | crystal_hybridswap: batch ZMS-backed zram batchin operations |
| 32 | `1fddf7c48a` | 2026-07-22 | crystal_hybridswap: add batched ZMS load and cache support |
| 33 | `c9b288ccdc` | 2026-07-22 | crystal_hybridswap: avoid large stack targets in pressure scan |
| 34 | `9ca387323d` | 2026-07-22 | crystal_hybridswap: pass auto writeback context to zram |
| 35 | `362abec6cd` | 2026-07-22 | zram: harden ZMS writeback selection and accounting |
| 36 | `87442e8faa` | 2026-07-22 | crystal_hybridswap: allocate ZMS blocks in contiguous runs |
| 37 | `3d8972b7c8` | 2026-07-22 | crystal_hybridswap: skip ZMS writeback during system sleep |
| 38 | `985b389978` | 2026-07-22 | zram: trigger ZMS compact while charging |
| 39 | `2b8719a97e` | 2026-07-22 | crystal_hybridswap: pack ZMS objects across block chains |
| 40 | `fc33e43525` | 2026-07-22 | docs: describe ZMS writeback data plane |
| 41 | `82c7b975bd` | 2026-07-22 | crystal_hybridswap: expose ZMS compressed backing stats |
| 42 | `113eddc4db` | 2026-07-22 | zram: back writeback with ZMS objects |
| 43 | `b44043315a` | 2026-07-22 | crystal_hybridswap: add ZMS packed backing store |
| 44 | `2b15fff492` | 2026-07-22 | zram: batch hybridswap writeback with contiguous backing blocks |
| 45 | `5a4d51a945` | 2026-07-22 | crystal_hybridswap: document ERM avail buffer override |
| 46 | `657638c53c` | 2026-07-22 | crystal_hybridswap: add ERM avail buffer override |
| 47 | `e0542dd8e3` | 2026-07-22 | crystal_hybridswap: add anon percent force shrink |
| 48 | `df246774be` | 2026-07-22 | crystal_hybridswap: cap file force shrink at reserve |
| 49 | `63b5ee5cd1` | 2026-07-22 | drivers: Add crystalfrostwork kernel private drivers framework |
| 50 | `75936399e2` | 2026-07-22 | crystal_hybridswap: stream total_info_per_app output |
| 51 | `968f074b7d` | 2026-07-22 | crystal_hybridswap: writeback: back off on stable failures |
| 52 | `f7ac3393a5` | 2026-07-22 | crystal_hybridswap: force_shrink: remove target cap |
| 53 | `2783a229e5` | 2026-07-22 | crystal_hybridswap: Cache per-memcg zram statistics |
| 54 | `6b671ab249` | 2026-07-22 | crystal_hybridswap: Gate legacy swapd memcg parameters |
| 55 | `8cf99b4090` | 2026-07-22 | crystalfrostwork: Add Crystal Hybridswap |
| 56 | `7a11ebb382` | 2026-07-22 | vendor/mm: hybridswap_zram: Add Hybridswap oneplus sched info support |
| 57 | `e8c064ad90` | 2026-07-22 | vendor/mm: hybridswap_zram: Add Hybridswap GKI modules feature support |
| 58 | `b2fc8d2248` | 2026-07-22 | vendor/mm: Import Hybridswap ZRAM |
| 59 | `0cd6701530` | 2026-07-22 | vendor/mm: Import osvelte driver |
| 60 | `298f789af2` | 2026-07-22 | vendor/mm: Add oplus kernel mm feature support |
| 61 | `aca21a5b41` | 2026-07-22 | zram: Set default compressor to LZ4 and initialize default disksize t… |

### 调度/CPU（56）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `dd95b36751` | 2026-08-08 | sched/fork: restore dedicated copy_process failure cleanup |
| 2 | `02c2f4d8e9` | 2026-07-30 | sched/core: add HMBIRD-safe SM_IDLE fast path |
| 3 | `9e47e29fda` | 2026-07-23 | sched/fair: Skip overutilized checks for idle CPUs |
| 4 | `6c644991d1` | 2026-07-22 | sched/hmbird: tighten timeout and irq_work locking |
| 5 | `d9101352f5` | 2026-07-22 | sched/fair: Small cleanup to update_newidle_cost() |
| 6 | `d0a73906fe` | 2026-07-22 | sched/fair: Small cleanup to sched_balance_newidle() |
| 7 | `dbecaa8bae` | 2026-07-22 | sched/deadline: only set free_cpus for online runqueues |
| 8 | `94ca051b33` | 2026-07-22 | sched/fair: Forfeit vruntime on yield |
| 9 | `fcc3673e8f` | 2026-07-22 | sched/topology: Keep cpu_capacity_orig for KMI |
| 10 | `d3f27db851` | 2026-07-22 | sched/topology: Consolidate and clean up access to a CPU's max comput… |
| 11 | `32b93e62cd` | 2026-07-22 | sched/hmbird: fix is_timeout race in dsq consume path |
| 12 | `cdd027b817` | 2026-07-22 | sched/hmbird: reduce rq lock coupling when pulling remote tasks |
| 13 | `d7509abeb2` | 2026-07-22 | sched/core: Introduce SM_IDLE and an idle re-entry fast-path in __sch… |
| 14 | `ffbf9befbe` | 2026-07-22 | cpufreq: schedutil: Fix superfluous updates caused by need_freq_update |
| 15 | `0e0b7240f4` | 2026-07-22 | kernel: Fix cpufreq times memory leaks |
| 16 | `187512fccd` | 2026-07-22 | sched: fix a problem |
| 17 | `8994772a39` | 2026-07-22 | sched/hmbird: Fix cgroup deadline read OOB access |
| 18 | `e6d5e70043` | 2026-07-22 | sched: apply scheduler cleanup and type fixes |
| 19 | `314b3c1adc` | 2026-07-22 | sched/hmbird: fix scheduler edge cases |
| 20 | `9b6843cbe3` | 2026-07-22 | sched/fair: Relax overutilized detection with threshold mechanism |
| 21 | `0d082fc396` | 2026-07-22 | sched/fair: Optimize EAS energy calculation complexity from O(N) to O… |
| 22 | `9568cc3db1` | 2026-07-22 | sched/cpufreq: Rework iowait boost |
| 23 | `f5f5c39b4d` | 2026-07-22 | sched/cpufreq: Rework schedutil governor performance estimation |
| 24 | `2cecf92769` | 2026-07-22 | sched/fork: fix double-free of signal_struct in copy_process() failur… |
| 25 | `08fdf01059` | 2026-07-22 | sched/hmbird: fix NULL pointer dereference in hmbird_free() after for… |
| 26 | `a8ed1bfb77` | 2026-07-22 | sched/fork: fix double-free on task_struct in copy_process() failure … |
| 27 | `cc14aa5e44` | 2026-07-22 | sched/fair: Do not compute overloaded status unnecessarily during lb |
| 28 | `2e2762bf5b` | 2026-07-22 | sched/fair: Do not compute NUMA Balancing stats unnecessarily during lb |
| 29 | `cf71aed610` | 2026-07-22 | sched/fair: Increase sysctl_sched_migration_cost to 125000UL |
| 30 | `fefb2ca7a7` | 2026-07-22 | sched/fair: Set asym priority equally for all CPUs in a performance d… |
| 31 | `450f772abd` | 2026-07-22 | sched/topology: Refinement to topology_span_sane speedup |
| 32 | `88b6ea3c7e` | 2026-07-22 | sched/topology: improve topology_span_sane speed |
| 33 | `470b6101c5` | 2026-07-22 | sched/topology: Optimize topology_span_sane() |
| 34 | `64c8066f6c` | 2026-07-22 | sched/fair: Simplify the continue_balancing logic in sched_balance_ne… |
| 35 | `a3eb5311f5` | 2026-07-22 | sched/fair: Remove unnecessary goto in update_sd_lb_stats() |
| 36 | `352182b3da` | 2026-07-22 | sched/fair: Simplify the update_sd_pick_busiest() logic |
| 37 | `a420ac6fd5` | 2026-07-22 | sched/core: Use SCHED_RR in place of SCHED_FIFO for all users |
| 38 | `44b4d36b2f` | 2026-07-22 | sched/core: Skip superfluous acquire barrier in ttwu |
| 39 | `16ddbceeb4` | 2026-07-22 | sched: Process new forks before processing their parent |
| 40 | `a12dd7588a` | 2026-07-22 | sched/fair: Check idle_cpu() before need_resched() to detect ilb CPU … |
| 41 | `5321cbe444` | 2026-07-22 | sched: Disable TTWU_QUEUE |
| 42 | `3b958cd9ca` | 2026-07-22 | sched/fair: Reduce PELT half-life from 32 ms to 16 ms |
| 43 | `52cd56d785` | 2026-07-22 | sched/fair: Compile out NUMA code entirely when NUMA is disabled |
| 44 | `3d4ef09748` | 2026-07-22 | sched/fair: Set migration cost to zero to leverage DynamIQ Shared Unit |
| 45 | `2834c16b16` | 2026-07-22 | sched: Disable CACHE_HOT_BUDDY |
| 46 | `91c2eef572` | 2026-07-22 | sched/fair: Don't needlessly migrate a lone task to a higher capacity… |
| 47 | `3b9255bf52` | 2026-07-22 | sched/fair: Remove throughput optimization that keeps tasks on big CPUs |
| 48 | `7c88f82538` | 2026-07-22 | sched/fair: Iterate in ascending CPU order when doing idle load balance |
| 49 | `646e0120bd` | 2026-07-22 | sched/fair: Don't double balance_interval for migrate_misfit |
| 50 | `cd683d3f3d` | 2026-07-22 | sched/fair: Fix initial util_avg calculation |
| 51 | `5c276b95e5` | 2026-07-22 | sched: idle: Optimize the generic idle loop by removing needless memo… |
| 52 | `771259d883` | 2026-07-22 | sched/fair: optimize the PLACE_LAG when se->vlag is zero |
| 53 | `ef8431e56d` | 2026-07-22 | of: overwriter: HMBIRD is now built-in, there's no need to modify it … |
| 54 | `d8cc672b8d` | 2026-07-22 | Remove /soc/oplus,hmbird/version_type/type property before creating |
| 55 | `0691753e87` | 2026-07-22 | sched: Allow sched_class::dequeue_task() to fail |
| 56 | `fda2a6f8a0` | 2026-07-22 | Revert "[BSP.Kernel.III][2/2]{OPENSOURCE REQUEST FOR HMBIRD}" |

### 内存/VM（52）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `9c2935fd5e` | 2026-08-07 | mm/page_alloc: clear page->private in free_pages_prepare() |
| 2 | `5a51f21ef8` | 2026-07-30 | mm/vmscan: finalize MGLRU reclaim compatibility |
| 3 | `f713e8daf9` | 2026-07-30 | mm/vmscan: fix build error |
| 4 | `4564635533` | 2026-07-30 | mm/vmscan: refactor MGLRU reclaim helper flow |
| 5 | `e4367e55d9` | 2026-07-30 | mm/vmscan: unify writeback reclaim statistic and throttling |
| 6 | `0c14b37f0d` | 2026-07-30 | mm/vmscan: remove sc->unqueued_dirty |
| 7 | `5fa035140b` | 2026-07-30 | mm/vmscan: remove sc->file_taken |
| 8 | `5e6af8ae49` | 2026-07-30 | mm/mglru: remove no longer used reclaim argument for folio protection |
| 9 | `e36ef45be9` | 2026-07-30 | mm/mglru: simplify and improve dirty writeback handling |
| 10 | `668d22021b` | 2026-07-30 | mm/mglru: use the common routine for dirty/writeback reactivation |
| 11 | `32abf9f58f` | 2026-07-30 | mm/mglru: remove redundant swap constrained check upon isolation |
| 12 | `fb64cf1853` | 2026-07-30 | mm/mglru: don't abort scan immediately right after aging |
| 13 | `4754f295cb` | 2026-07-30 | mm/mglru: use a smaller batch for reclaim |
| 14 | `d67b143d1c` | 2026-07-30 | mm/mglru: avoid reclaim type fall back when isolation makes no progress |
| 15 | `fae4dd0018` | 2026-07-30 | mm/mglru: scan and count the exact number of folios |
| 16 | `aad3ead27c` | 2026-07-30 | mm/mglru: restructure the reclaim loop |
| 17 | `fa446234fe` | 2026-07-30 | mm/mglru: relocate the LRU scan batch limit to callers |
| 18 | `67624c96b3` | 2026-07-30 | mm/mglru: rename variables related to aging and rotation |
| 19 | `a6f34b0a96` | 2026-07-30 | mm/mglru: consolidate common code for retrieving evictable size |
| 20 | `a4bd04bfeb` | 2026-07-22 | mm: support anonymous-only proactive reclaim |
| 21 | `c219ba9fbf` | 2026-07-22 | mm: improve memcg-aware swap allocation |
| 22 | `b10d2a9edf` | 2026-07-22 | ANDROID: gki_defconfig: set swappiness to 200 |
| 23 | `f995b9736c` | 2026-07-22 | mm: avoid unnecessary LRU drains in swap faults |
| 24 | `4dedec23f0` | 2026-07-22 | mm/mglru: Use folio_mark_accessed to replace folio_set_active in PF |
| 25 | `e0c6392cc7` | 2026-07-22 | mm/mglru: rework refault detection |
| 26 | `28198a7f5e` | 2026-07-22 | mm/mglru: clean up workingset |
| 27 | `fb2102e661` | 2026-07-22 | mm: memcg: add NULL check to obj_cgroup_put() |
| 28 | `c056d0fcfa` | 2026-07-22 | mm/page_alloc: change all pageblocks migrate type on coalescing |
| 29 | `07c1da67c2` | 2026-07-22 | mm/memremap: fix spurious large folio warning for FS-DAX |
| 30 | `fd2dbad147` | 2026-07-22 | mm/vmalloc: move resched point into alloc_vmap_area() |
| 31 | `7c2b13a05d` | 2026-07-22 | mm/zone_device: support large zone device private folios |
| 32 | `3423bebe91` | 2026-07-22 | mm/hmm: populate PFNs from PMD swap entry |
| 33 | `2909366ad1` | 2026-07-22 | mm/page_alloc: make percpu_pagelist_high_fraction reads lock-free |
| 34 | `10b3484076` | 2026-07-22 | mm, page_alloc, thp: prevent reclaim for __GFP_THISNODE THP allocations |
| 35 | `e38a468625` | 2026-07-22 | mm: backport MADV_FREE per-VMA lock downgrade for reduced mmap_lock c… |
| 36 | `67772b7058` | 2026-07-22 | mm: kvmalloc: make kmalloc fast path real fast path |
| 37 | `4aa6bb8a27` | 2026-07-22 | zsmalloc: use copy_page for full page copy |
| 38 | `45566d282a` | 2026-07-22 | mm: Do not reserve memory for users |
| 39 | `15933c9cff` | 2026-07-22 | mm: Do not reserve memory for admins |
| 40 | `2e78331dc6` | 2026-07-22 | mm: reclaim more pages to find free pages in compaction |
| 41 | `d1d844657c` | 2026-07-22 | mm: vmpressure: Don't exclude any allocation types |
| 42 | `0276a4313a` | 2026-07-22 | mm: Lower the non-hugetlbpage pageblock size to reduce scheduling delays |
| 43 | `bcc94e83f6` | 2026-07-22 | mm: Disable proactive compaction by default |
| 44 | `135396ecfd` | 2026-07-22 | mm: Disable watermark boosting by default |
| 45 | `53948ba184` | 2026-07-22 | mm: Increase ratelimit pages value |
| 46 | `2bd90831f7` | 2026-07-22 | mm: Omit RCU read lock in list_lru_count_one() when RCU isn't needed |
| 47 | `442c529bc7` | 2026-07-22 | mm: Allow set swappiness in kernel |
| 48 | `7c5ae7f08d` | 2026-07-22 | mm/memcg: Disallow swappiness write permission |
| 49 | `b4f88e5a01` | 2026-07-22 | mm: optimize working set protection with preset A configuration |
| 50 | `f66d9d74f4` | 2026-07-22 | mm: swap: count successful large folio zswap stores in hugepage zswpo… |
| 51 | `45351b5297` | 2026-07-22 | mm: introduce Kcompressd-Unofficial for asynchronous swapout offloading |
| 52 | `768e5977bc` | 2026-07-22 | mm: introduce le9uo for enhanced memory pressure resilience |

### 功耗/PM（18）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `fc4777dc61` | 2026-07-30 | pmdomain: avoid CPU power-down with pending IPIs |
| 2 | `7acde489a4` | 2026-07-30 | cpuidle: menu: improve stopped-tick idle selection |
| 3 | `a1f8e41c83` | 2026-07-30 | cpuidle: teo: improve tick and idle-state decisions |
| 4 | `7e4b854fc2` | 2026-07-22 | kernel: power: faster deepsleep |
| 5 | `f275f4eb9d` | 2026-07-22 | kernel: Only set one CPU in the default IRQ affinity mask |
| 6 | `c222c9d919` | 2026-07-22 | kernel: Don't allow IRQ affinity masks to have more than one CPU |
| 7 | `55f6de0e62` | 2026-07-22 | irqchip/gic-v3: Remove pr_devel message containing smp_processor_id() |
| 8 | `ed29bc22f4` | 2026-07-22 | alarmtimers: Don't fail on wakeup |
| 9 | `320cbfe0d0` | 2026-07-22 | PM / wakeup: Avoid excessive s2idle wake attempts in pm_system_wakeup() |
| 10 | `738b8deab2` | 2026-07-22 | alarmtimer: Minimize wakeup time |
| 11 | `4bd1b3c339` | 2026-07-22 | workqueue: Queue everything on system's power efficient wq |
| 12 | `f9dc446b07` | 2026-07-22 | PM / freezer: Reduce freeze timeout to 1 second for Android |
| 13 | `1bb5f1d88a` | 2026-07-22 | ANDROID: gki_defconfig: Enable power-efficient workqueue and schedule… |
| 14 | `702ce4c1c0` | 2026-07-22 | ANDROID: gki_defconfig: Adjust wakelock settings |
| 15 | `46764e9379` | 2026-07-22 | boeffla_wl_blocker: Remove charging-related wakelocks from default bl… |
| 16 | `ff4b57505a` | 2026-07-22 | cpuidle: Reject idle entry if need_resched() is true |
| 17 | `f64516457a` | 2026-07-22 | boeffla_wl_blocker: Update default wakelock exclusion list |
| 18 | `7dc120105b` | 2026-07-22 | Boeffla Wakelock blocker |

### 网络（12）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `19a01ba427` | 2026-07-30 | ANDROID: gki_defconfig: Default to BBR congestion control |
| 2 | `98ea59c59e` | 2026-07-30 | tcp: use BIT() for TCP_CONG_WANTS_CE_EVENTS |
| 3 | `962787f52a` | 2026-07-30 | tcp: bbr3: update BBRv3 comments |
| 4 | `d29ab201ef` | 2026-07-30 | tcp: bbr3: silence -Wconstant-logical-operand |
| 5 | `45952959fc` | 2026-07-30 | tcp: bbr3: wrap the initial pacing-rate calculation |
| 6 | `2900e73810` | 2026-07-30 | tcp: bbr3: import BBRv3 congestion control |
| 7 | `edc0f50779` | 2026-07-22 | af_unix: GC cleanup and optimisation. |
| 8 | `72272bb7ff` | 2026-07-22 | net: add add indirect call wrapper in skb_release_head_state() |
| 9 | `adbb40cbe2` | 2026-07-22 | ipv4/tcp: Force applications to use `TCP_NODELAY` to improve network … |
| 10 | `f4bec1e781` | 2026-07-22 | tcp: Enable ECN negotiation by default |
| 11 | `cc8b91a6c9` | 2026-07-22 | net: Prevent useless userpace spam |
| 12 | `4ad269f531` | 2026-07-22 | ANDROID: gki_defconfig: Enable default net scheduler and FQ-CoDel |

### 其他/驱动/安全（72）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `dff5f5547d` | 2026-07-30 | drm/atomic: handle implicit clones for virtual encoders |
| 2 | `2e295fbb32` | 2026-07-26 | locking/rtmutex: Fix proxy lock waiter cleanup |
| 3 | `55c7c7b5db` | 2026-07-22 | [HACK]module: module_overlay: Drop unused embedded modules |
| 4 | `174d71c092` | 2026-07-22 | ANDROID: gki_defconfig: Disable zram |
| 5 | `b225f1ca0f` | 2026-07-22 | sysms_finder: add charging state lookup |
| 6 | `5e1ad19a31` | 2026-07-22 | qcom_scm: pin to vendor blob 16.0.5.701 to stop silent ARB fuse-blowing |
| 7 | `e359ec8e95` | 2026-07-22 | ANDROID: gki_defconfig: Enable ipset support |
| 8 | `37fb9a0348` | 2026-07-22 | kernel: streamline hot-path state access |
| 9 | `e025350fd6` | 2026-07-22 | bpf: Handle return value of ftrace_set_filter_ip in register_fentry |
| 10 | `387eb30ec0` | 2026-07-22 | bpf: Free special fields when update [lru_,]percpu_hash maps |
| 11 | `19e42d129a` | 2026-07-22 | bpf: Fix invalid prog->stats access when update_effective_progs fails |
| 12 | `971f30039f` | 2026-07-22 | bpf: Improve program stats run-time calculation |
| 13 | `c0f2f58129` | 2026-07-22 | bpf: optimize bpf_map_update_elem() for map-in-map types |
| 14 | `1aa44029b9` | 2026-07-22 | 默认采用none作为io调度器 |
| 15 | `015d17815c` | 2026-07-22 | proc: Avoid costly high-order page allocations when reading proc files |
| 16 | `9ad9e088cc` | 2026-07-22 | workqueue: Reduce expensive locks for unbound workqueue |
| 17 | `49a310a244` | 2026-07-22 | Enable RCU lazy |
| 18 | `eb2f7eb545` | 2026-07-22 | media: videobuf2: Perform a synchronized wake for waiting processes |
| 19 | `19c6c2d3f1` | 2026-07-22 | drivers: O3 Build optimizations |
| 20 | `73ecec87e5` | 2026-07-22 | include: blkdev.h: Do not collect I/O statistics |
| 21 | `c7f83b6a2f` | 2026-07-22 | kernel: Eliminate dynamic memory allocation in prctl_set_vma() |
| 22 | `d415c63b5b` | 2026-07-22 | kernfs: Avoid dynamic memory allocation for small write_iter() buffers |
| 23 | `a42a4d1558` | 2026-07-22 | rcu: Make the grace period workers unbound again |
| 24 | `c7bff1cf9b` | 2026-07-22 | drm/bridge: Eliminate dynamic memory allocation for one out bus format |
| 25 | `e094c0b6f3` | 2026-07-22 | selinux: use u32 as bit position type in ebitmap code |
| 26 | `cab16ec504` | 2026-07-22 | selinux: avoid printk_ratelimit() |
| 27 | `87e01b0ef7` | 2026-07-22 | selinux: simplify avc_xperms_audit_required() |
| 28 | `9faf8d24a7` | 2026-07-22 | uid_sys_stats: Remove dependency on the profiling subsystem |
| 29 | `078e9798cf` | 2026-07-22 | profiling: Implement a simple task exit notifier when disabled |
| 30 | `d7edbfc822` | 2026-07-22 | bpf: Avoid allocating small buffers for map keys and values |
| 31 | `41e84cb982` | 2026-07-22 | selinux: Avoid dynamic memory allocation for INITCONTEXTLEN buffers |
| 32 | `6159d15f2f` | 2026-07-22 | uid_sys_stats: Convert uid_lock from a spin lock to rt_mutex |
| 33 | `3da3e07c7b` | 2026-07-22 | selinux: Remove audit dependency |
| 34 | `23ece1dbe8` | 2026-07-22 | selinux: Avoid dynamic memory allocation for temporary scontext buffers |
| 35 | `b8d1dc1b9b` | 2026-07-22 | mbcache: Speed up cache entry creation |
| 36 | `7ba8a2c9dc` | 2026-07-22 | module: blacklist: Add zram-dependent modules to prevent rec reboot o… |
| 37 | `e22686df7f` | 2026-07-22 | module: Allows defining a kernel module blacklist in kernel configura… |
| 38 | `7fc8a7cb04` | 2026-07-22 | crypto/zstd.c: ZSTD_DEF_LEVEL switch to 9 |
| 39 | `57c8c7273a` | 2026-07-22 | vendor: Add vendor kernel modules |
| 40 | `4c8a02ee2b` | 2026-07-22 | Revert "sched/fair: Remove throughput optimization that keeps tasks o… |
| 41 | `ed19f42e53` | 2026-07-22 | [HACK]module: module_overlay: Strip embedded modules to reduce kernel… |
| 42 | `8fa94e2895` | 2026-07-22 | [HACK]module: module_overlay: Compress embedded modules with zstd to … |
| 43 | `33531fd8fb` | 2026-07-22 | [HACK]module: Add module intercept and overlay mechanism |
| 44 | `b2cbcda0c1` | 2026-07-22 | of: overwriter: 整理dts文件 |
| 45 | `2a68c0cbfd` | 2026-07-22 | of： overwriter：尝试解决截止电压不生效的问题 |
| 46 | `f4cbd2d88e` | 2026-07-22 | 添加真我GT7pro，GT7pro竞速版的解容参数 |
| 47 | `b471faf5ce` | 2026-07-22 | drivers: refactor path handling for Make and Bazel compatibility |
| 48 | `76384c6302` | 2026-07-22 | of: overwriter: Sync patch configurations from 23821 to 23893(Oneplus… |
| 49 | `a62384932e` | 2026-07-22 | of: overwriter: Update remove_ddrc configurations |
| 50 | `539378fd5b` | 2026-07-22 | of: overwriter: update special_thanks |
| 51 | `66fd438b8b` | 2026-07-22 | Add files via upload |
| 52 | `7115caece1` | 2026-07-22 | of: overwriter: Add overwrite config disable option |
| 53 | `2764ea5f19` | 2026-07-22 | of: overwriter: Update charging configurations |
| 54 | `6a61d8bb34` | 2026-07-22 | of: overwriter: Append build date and commit ID to common config |
| 55 | `c7705e8b22` | 2026-07-22 | of: overwriter: Sync patch configurations from 23821 to 24811 for cha… |
| 56 | `3e4ce0575f` | 2026-07-22 | of: overwriter: Remove DSI timing config for screen refresh rate options |
| 57 | `5f50801256` | 2026-07-22 | drivers/base: Add get_property_from_cmdline to parse kernel cmdline |
| 58 | `c38d2ef941` | 2026-07-22 | of: overwriter: Update charging configurations for OPLUS protocols |
| 59 | `32369595ad` | 2026-07-22 | printk: Force log buffer size to 16MB for non-early boot |
| 60 | `e076405b43` | 2026-07-22 | of: overwriter: Enhance dts_editer for empty property support and pat… |
| 61 | `f488ed2e10` | 2026-07-22 | of: overwriter: Fix newline handling in convert_configs.sh |
| 62 | `551df67a55` | 2026-07-22 | of: overwriter: Enhance DTS editor with multi-line property editing a… |
| 63 | `259787077c` | 2026-07-22 | of: overwriter: Extend parse_numbers to support 32-bit values |
| 64 | `1c1b1634f6` | 2026-07-22 | of: overwriter: Refactor configuration loading to support grouped con… |
| 65 | `a1e5e8c670` | 2026-07-22 | of: overwriter: Add hex byte array parsing for device tree properties |
| 66 | `79c520726d` | 2026-07-22 | of: overwriter: Fix mixed declarations in patch_device_tree |
| 67 | `15a4a1f573` | 2026-07-22 | of: overwriter: Add README.MD for DTS extraction and modification guide |
| 68 | `ed788b5416` | 2026-07-22 | of: overwriter: Add dts_editer.py: A Tkinter-based DTS file editor |
| 69 | `bd01d8381a` | 2026-07-22 | of: overwriter: Add a Easter egg |
| 70 | `9bd9a62c50` | 2026-07-22 | of: overwriter: Add device tree node and property creation support |
| 71 | `14f14745ec` | 2026-07-22 | drivers: of: add device tree overwriter for charging optimizations |
| 72 | `b8aca79779` | 2026-07-22 | Compress multiple commits into one |

### 编译/架构/库（23）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `dc802409c5` | 2026-07-22 | lib: lz4: Guard MIN and MAX definitions |
| 2 | `4a2c88b188` | 2026-07-22 | Makefile: Optimize for Oryon-1 CPU |
| 3 | `3595697cc0` | 2026-07-22 | Makefile: Optimize for ARMv8.2-a |
| 4 | `40f0b8be92` | 2026-07-22 | arm64/mm: Optimize loop to reduce redundant operations of contpte_pte… |
| 5 | `a9d67e9136` | 2026-07-22 | lib/math: optimize integer square root |
| 6 | `0f932149c6` | 2026-07-22 | arm64/kprobes: Support optimized probes with multiple instruction slots |
| 7 | `74894e41f1` | 2026-07-22 | arm64: kprobes: add support for KPROBES_ON_FTRACE |
| 8 | `0266c6df87` | 2026-07-22 | arm64: kprobes: implement optprobes |
| 9 | `755c7455ae` | 2026-07-22 | lib/decompress_unlz4: Add NEON-optimized LZ4 decompression for ARM64 |
| 10 | `8b9f0ce9df` | 2026-07-22 | lz4: Use ARM64 NEON-optimized decompression where available |
| 11 | `ffbd29f342` | 2026-07-22 | kbuild: Define __ANDROID_COMMON_KERNEL__ flag |
| 12 | `2a1be16e7a` | 2026-07-22 | treewide: Optimize page clearing by replacing memset with clear_page |
| 13 | `9c6de540f9` | 2026-07-22 | arm64: debug: disable self-hosted debug by default |
| 14 | `389bc8a6f8` | 2026-07-22 | Makefile: Use all threads for thinLTO |
| 15 | `fd6bcdd4f1` | 2026-07-22 | int_sqrt: Improve 3x faster integer sqrt. |
| 16 | `bd7a3b2231` | 2026-07-22 | arm64: Align clear_page() to 16 bytes |
| 17 | `bf6e87ee82` | 2026-07-22 | lib/string: Optimized memset |
| 18 | `86cf05c21a` | 2026-07-22 | lib/string: Optimized memmove |
| 19 | `59cc4a5faa` | 2026-07-22 | lib/string: Optimized memcpy |
| 20 | `268de5a0e8` | 2026-07-22 | arm64: lib: Memory utilities optimization |
| 21 | `b4cf8b7fd8` | 2026-07-22 | arm64: lib: Optimize memcmp |
| 22 | `baff273f6c` | 2026-07-22 | of: overwriter: Handle NULL and empty string in create_dt_property |
| 23 | `32429b4c7d` | 2026-07-22 | ANDROID: gki_defconfig: Enable LLVM Polly optimizer for GKI builds |

### IO/文件系统（12）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `377229cd58` | 2026-07-22 | In f2fs_compress_write_end_io(), dec_page_count(sbi, type) can bring |
| 2 | `98457156ea` | 2026-07-22 | fs/fat: remove unnecessary wrapper fat_max_cache() |
| 3 | `356e1905bc` | 2026-07-22 | block: enable per-cpu bio cache by default |
| 4 | `7d43b259fc` | 2026-07-22 | block: use bio_alloc_bioset for passthru IO by default |
| 5 | `e0291b6017` | 2026-07-22 | f2fs: Demote GC thread to idle scheduler class |
| 6 | `7260c34c80` | 2026-07-22 | f2fs: set ioprio of GC kthread to idle |
| 7 | `cdbbc9dd45` | 2026-07-22 | f2fs/gc: Reduce GC thread urgent sleep time to 50ms |
| 8 | `ddd11ee6ca` | 2026-07-22 | fs: Reduce cache pressure |
| 9 | `bbbc3be86e` | 2026-07-22 | f2fs: Use copy_page for full page copy |
| 10 | `a2bb264dc2` | 2026-07-22 | fs: Align file struct to 8 bytes |
| 11 | `64bfcc65a9` | 2026-07-22 | f2fs: reduce timeout for uncongestion |
| 12 | `f2f2e3a853` | 2026-07-22 | f2fs: Enable ATGC and GC_MERGE by default |

### 内存（UKSM/KSM）（24）

| # | commit | 日期 | 提交标题 |
|---|---|---|---|
| 1 | `327fb62ce9` | 2026-07-22 | mm/uksm: fix invalid kfree in uksm_init error path |
| 2 | `70b6f8f306` | 2026-07-22 | mm/uksm: fix page leak in init_zeropage_hash_table |
| 3 | `2916b48575` | 2026-07-22 | mm/uksm: fix page leak in cal_positive_negative_costs |
| 4 | `a0e2f6e913` | 2026-07-22 | mm/uksm: fix buffer leak in cpu_ratios_store |
| 5 | `4c1a9be7ee` | 2026-07-22 | mm/uksm: fix stable tree walk in uksm_check_stable_tree |
| 6 | `67ae20b975` | 2026-07-22 | mm: uksm补充缺少的支持 |
| 7 | `b040514135` | 2026-07-22 | uksm: sync rmap walk optimization and tests |
| 8 | `8903ad805d` | 2026-07-22 | ksm: use linear page index for stable rmap walk |
| 9 | `745bec5115` | 2026-07-22 | ksm: add mremap selftests for ksm_rmap_walk |
| 10 | `a913f090cf` | 2026-07-22 | ksm: Optimize rmap_walk_ksm by passing a suitable address range |
| 11 | `5431a25701` | 2026-07-22 | ksm: add vm_pgoff into ksm_rmap_item |
| 12 | `72ed76fd97` | 2026-07-22 | tools/testing: add rmap walk latency benchmark for KSM, anonymous and… |
| 13 | `1b75a29dd1` | 2026-07-22 | Use copy_page in uksm, zram_drv and kernel/power/swap.c |
| 14 | `2d18aa5182` | 2026-07-22 | mm: uksm: Add fallback allocation for slot_tree_node_alloc |
| 15 | `7b03dbd161` | 2026-07-22 | mm: uksm: Add NULL checks in rung_rm_slot to prevent crashes |
| 16 | `249c14b375` | 2026-07-22 | mm: uksm: Force ignore merge advice |
| 17 | `8babd880b9` | 2026-07-22 | mm: uksm: Set default hash strength to 16 |
| 18 | `afb3dfb0cf` | 2026-07-22 | mm: uksm: Allow set max UKSM sleep time to 60s |
| 19 | `44071c1d44` | 2026-07-22 | mm: uksm: Optimize zero page validation for non-x86 architectures |
| 20 | `2f85ac1010` | 2026-07-22 | mm: uksm: Add android optimized preset |
| 21 | `e8c46fc486` | 2026-07-22 | mm: uksm: Don't hard code MAX time ratio scale |
| 22 | `31fa1b7cdc` | 2026-07-22 | mm: uksm: Allow set max CPU percentage to 1 |
| 23 | `b1a7eeacff` | 2026-07-22 | mm: uksm: Allow set default CPU governor |
| 24 | `01a783b115` | 2026-07-22 | mm: Introduce Ultra Kernel Samepage Merging (UKSM) feature |
