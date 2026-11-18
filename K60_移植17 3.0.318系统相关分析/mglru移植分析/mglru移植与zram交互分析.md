# Redmi K60（5.10.257）MGLRU 移植可行性与 zram 换出决策分析

- 分析日期：2026-11-18
- 目标内核：`D:\下载\Mi\备份\k60\K60_移植17 3.0.318[68F32]\images\boot_Nemo.img`，`5.10.257-android12-9-Kirara-26Y08Alkane-nemo`（clang 18，PGO/BOLT/LTO/MLGO/CFI）
- 源码基线：公开树 `NetizenNemo/android_gki_kernel_5.10_common` 分支 `android12-5.10`（SUBLEVEL=245）；主线 `v6.1/v6.6/v6.12`（git.kernel.org）；Google ACK `aosp-mirror/kernel_common` 分支 `android13-5.10`（page 版 backport）；另核对 OpenWrt 5.15、arter97 5.4、Samsung 5.10.269 三个公开 backport
- 方式：只读分析。源码/补丁/ABI XML/模块 `__versions` 交叉核对；未编译、未刷机、未改任何镜像或系统分区
- 说明：正文中标【源码】的为代码直接事实，标【推断】的为基于代码/类型的推导；未标注处为汇总性结论

---

## 一、一句话结论

**代码层可以移植，但属于「大规模 backport」而不是「直接移植」：以 Google ACK `android13-5.10` 的 page 版实现为骨架，10 个核心补丁 + 9 个修复补丁，约 4.2k 行、31 文件。真正的阻断在设备侧——K60 是 GKI + 预编译 vendor_dlkm，MGLRU 会改变 `struct pglist_data`/`struct mm_struct`，而现有 ABI XML 明确记录 `contig_page_data` 为 5696 B、CRC `0xa714dd23`，`msm_kgsl.ko`、`zsmalloc.ko`（zram 的分配器）、`msm_sysstats.ko` 都按该 CRC 校验，`msm_kgsl.ko`/`frpc-adsprpc.ko` 还按 `find_vma` 的 CRC 校验；不先解决 KMI，模块会以 `disagrees about version of symbol` 拒绝加载（GPU 与 zram 首当其冲）。因此按「保持现有 ROM 模块生态」的目标，落地判定为「不可行」；若允许重建相关模块或重做 MGLRU 的状态布局，则回到第二档，总工作量约 35–65 人日。**

**MGLRU 对 zram 的「积极性」没有单一百分比旋钮**：它由 `vm.swappiness`（本机 100）、swap 余量、分代老化节奏（`should_run_aging`/`try_to_inc_max_seq`）、refault/tier 反馈、kswapd 水位与 `should_abort_scan` 的过换出保护共同决定。`min_ttl_ms` 默认 0；**主线 6.1–6.17 从来没有 `max_ttl_ms`**，任务描述中的该参数不存在。

---

## 二、三档结论与工作量（先给答案）

| 判断对象 | 档位 | 依据 |
|---|---|---|
| 主线原版 MGLRU 直接 `cherry-pick` 到 5.10.257 | **不可行** | 主线代码基于 `struct folio`；5.10.245/257 全树无 `struct folio`（`include/linux/mm_types.h` 无定义），没有可用兼容层 |
| 以 ACK page 版为骨架做 backport | **需大规模 backport（第二档）** | ACK 已有完整 page 版：10 个核心提交、31 文件、+3986/−190；再叠加 9 个修复提交 +133/−103、ABI Fixup +33/−26、两个 Android swap 补丁；试应用显示主体可落、5 个文件需人工合并 |
| 在 K60 现镜像上直接落地（保持 vendor 模块可用） | **不可行（第三档）** | `pglist_data` 5696 B/CRC `0xa714dd23` 被 ABI XML 与 4 个 vendor 模块记录；MGLRU 给 `struct lruvec` 增加约 1.1–1.2 KB 状态，CRC 必变；`CONFIG_MODULE_FORCE_LOAD` 未开，CRC 不匹配即 `-EINVAL`；KGSL 源码不在公开树 |
| 允许重建模块/重做状态布局后落地 | 第二档（高风险） | 需重建 `zsmalloc`（源码在树内，可重建）与 `msm_kgsl`/`frpc-adsprpc`/`msm_sysstats`（需 QTI/Xiaomi vendor 源码），或把 MGLRU 状态移出 `pglist_data`/`mm_struct` 以保 KMI |

**工作量估算（【推断】，按熟悉 5.10 mm 的 1 名内核工程师计）：**

| 阶段 | 人日 |
|---|---|
| 10 个核心补丁 + 9 个修复补丁移植、5 处冲突合并 | 5–8 |
| 26 处 vendor hook / 厂商定制的行为对齐与编译修复 | 3–5 |
| KMI 方案（重建模块或状态外置） | 20–40 |
| 启动/GPU/zram/LMKD/应用场景回归与稳定 | 7–12 |
| **合计** | **35–65 人日**（不含获取 vendor 源码的时间） |

如果接受「关闭 `CONFIG_MODVERSIONS`」这种非常规做法，代码移植本身约 10–15 人日，但会全局失去模块 ABI 校验，且偏移变化可能导致模块静默读写错误，**不建议**。

---

## 三、主线 MGLRU 的最终形态与来历

### 3.1 合入版本与补丁构成

MGLRU 由 Yu Zhao（Google）提交，**v6.1 合入主线**。初始系列 10 个提交（作者日期均为 2022-09-18），总计 **+4022/−76**：

| 提交 | 主题 | 作用 |
|---|---|---|
| `ec1c86b25f4b` | mm: multi-gen LRU: groundwork | 数据结构、`page->flags` 代数位、lruvec 扩展 |
| `ac35a4902374` | mm: multi-gen LRU: minimal implementation | aging/eviction 主循环 |
| `018ee47f1489` | mm: multi-gen LRU: exploit locality in rmap | `lru_gen_look_around()` |
| `bd74fdaea146` | mm: multi-gen LRU: support page table walks | mm_struct 链表 + 页表遍历 |
| `f76c83378851` | mm: multi-gen LRU: optimize multiple memcgs | 多 memcg 的公平性 |
| `354ed5974429` | mm: multi-gen LRU: kill switch | `/sys/kernel/mm/lru_gen/enabled` |
| `1332a809d95a` | mm: multi-gen LRU: thrashing prevention | `min_ttl_ms` |
| `d6c3af7d8a2b` | mm: multi-gen LRU: debugfs interface | `/sys/kernel/debug/lru_gen` |
| `07017acb0601` / `8be976a0937a` | admin guide / design doc | 文档 |

最终形态（v6.12）在 6.1 基础上又经历了几次结构性演进（见 §3.4），但核心不变量未变：**每 lruvec 的 anon/file 各自维护 `min_seq[]`，共享 `max_seq`；页在 `page->flags` 中存 gen+1；老化推进 `max_seq`，回收推进 `min_seq`；类型与 tier 的选择由 refault 统计反馈驱动。**

### 3.2 数据结构与不变量

【源码】`include/linux/mmzone.h`（v6.1 行号）：

- `struct lru_gen_struct`（407 行）：`max_seq`、`min_seq[ANON_AND_FILE]`、`timestamps[MAX_NR_GENS]`、`lists[MAX_NR_GENS][ANON_AND_FILE][MAX_NR_ZONES]`、`nr_pages[][][]`、`avg_refaulted/avg_total[type][tier]`、`protected/evicted/refaulted`、`enabled`。
- `MIN_NR_GENS=2`、`MAX_NR_GENS=4`、`MAX_NR_TIERS=4`（v6.1 `mmzone.h` 约 380–400 行）。
- `LRU_GEN_WIDTH=order_base_2(MAX_NR_GENS+1)=3`，`LRU_REFS_WIDTH=MAX_NR_TIERS-2=2`，共 **5 个 page flag 位**（`kernel/bounds.c:25-30`，生成到 `include/generated/bounds.h`）。
- `struct lruvec`（v6.1 `mmzone.h:508`，`lrugen` 在 `:527`、`mm_state` 在 `:529`）新增 `lrugen` 与 `mm_state`；`pglist_data->__lruvec` 因此变大。
- `struct mm_struct` 新增 `lru_gen { list, memcg, nodes }`（ACK `mm_types.h:620-635`），用于页表遍历的 mm 链表。

### 3.3 关键机制（源码级）

| 机制 | 位置（v6.1） | 判定/行为 |
|---|---|---|
| 新页入代 | `mm_inline.h:220 lru_gen_add_folio()` | `folio_test_active()` → `max_seq`（最年轻）；anon 且不在 swapcache / 脏页回写中 → `min_seq+1`；其余 → `min_seq`（最老） |
| 访问只加 tier | v6.1：`mm/swap.c:478 mark_page_accessed()` → `folio_inc_refs()`（v6.1 `mm/swap.c:432`）；ACK page 版：`mm_swap.c:428-455 page_inc_refs()`；tier 解码在 `mm_inline.h:157 folio_lru_refs()` / ACK `page_lru_refs()` | 依次置 `PG_referenced`、`PG_workingset`、`LRU_REFS_MASK` 位，不移动代数 |
| 页表遍历提升 | `mm_vmscan.c:4589 lru_gen_look_around()`、`3648 folio_update_gen()` | 命中 young PTE 的页直接升到 `max_seq` |
| 老化推进 `max_seq` | `mm_vmscan.c:4311 inc_max_seq()` | 代数为 `MAX_NR_GENS` 时先 `inc_min_seq()` 腾出最老代；`timestamps[next]=jiffies`；`smp_store_release(max_seq+1)` |
| 何时老化 | `mm_vmscan.c:4431 should_run_aging()` | 代差不足（`min_seq[!can_swap]+MIN_NR_GENS > max_seq`）→ 老化；代差已足够（`min_seq[!can_swap]+MIN_NR_GENS < max_seq`，代数超过下限）→ 不老化；年轻页过多（`young*MIN_NR_GENS > total`）或老页过少（`old*(MIN_NR_GENS+2) < total`）→ 老化 |
| 回收推进 `min_seq` | `mm_vmscan.c:4268 try_to_inc_min_seq()` | 最老代所有 zone 链表为空才推进；`can_swap` 时 anon/file 的 `min_seq` 做 min/max 对齐 |
| 回收入口 | `mm_vmscan.c:5163 lru_gen_shrink_lruvec()` → `4979 evict_folios()` | 每次最多 `MAX_LRU_BATCH=4096` 页扫描、`MIN_LRU_BATCH=64` 页隔离 |
| 类型选择 | `mm_vmscan.c:4909 get_type_to_scan()`、`4937 isolate_folios()` | 见 §7.4 |
| 过换出保护 | `mm_vmscan.c:5110 should_abort_scan()` | 直接回收在 `nr_reclaimed >= nr_to_reclaim && need_swapping` 时停止 |
| 工作集保护 | `mm_vmscan.c:4488 age_lruvec()`、`4527 lru_gen_age_node()` | `min_ttl_ms` 内不老化；所有代都年轻于 TTL 且开启 TTL 时触发 OOM |

### 3.4 6.1 → 6.6 → 6.12 的演进口径

| 版本 | 变化 | 对「换出积极性」的影响 |
|---|---|---|
| 6.1 | 每 lruvec 独立回收；`shrink_node → shrink_node_memcgs → shrink_lruvec → lru_gen_shrink_lruvec`；`kswapd_age_node()` 在 `balance_pgdat` 内、`kswapd_shrink_node` 之前调用（`6990`，调用点 `7099`） | 基础行为；memcg 之间无 LRU 轮转，可能反复扫同一个 memcg |
| 6.3/6.4 | 每节点 `lru_gen_folio` 链表；memcg LRU 轮转（`lru_gen_rotate_memcg`，v6.12 `4164`）；移除 aging/eviction fairness safeguard；`lruvec_is_reclaimable()` 取代 `age_lruvec` | 多 memcg 下更公平；aging 触发条件更保守，减少无谓老化 |
| 6.4+ | 根回收 `lru_gen_shrink_node()`（v6.6 `5557`），`shrink_many()` 按 memcg LRU 轮转 | 根回收一次只处理部分 memcg，降低单次延迟 |
| 6.8 | 新增 `CONFIG_LRU_GEN_WALKS_MMU`（`61dd3f246b3a`）与 `ARCH_HAS_HW_PTE_YOUNG`（`71ce1ab54a50`）；nonleaf PMD young 是更早的前置 | 页表遍历可编译期裁剪；arm64 通常只有 leaf PTE AF |
| 6.12 | `MAX_SWAPPINESS=200`/`MIN_SWAPPINESS=0`（`include/linux/swap.h:413-414`）；`sc_swappiness()` 支持 `memory.reclaim` 的 proactive swappiness；`get_swappiness()` 显式检查 `!sc->may_swap`；`isolate_folios()` 在 `!__GFP_IO` 时 file 优先；`lru_gen_shrink_node()` 为根回收入口 | 主动回收可按目标指定 swappiness；无 IO 上下文更偏向 file |
| 2025 | `37a260870f2c mm/mglru: rework type selection`（按各类型所有 tier 的总 refault 选型，gain 2:3）；`68a1436bde00/a73dbc851cbc/b40599930f00` 引入 `SWAPPINESS_ANON_ONLY`（`memory.reclaim swappiness=max` 只回收 anon） | swappiness 语义继续细化；极端值行为与 6.1 不同 |

**对任务中两个前提的更正：**

1. **`max_ttl_ms` 不存在。** 合入 v6.1 的 `1332a809d95a` 只引入 `min_ttl_ms`（补丁正文只有 `min_ttl`，见该提交 diff）；v6.1、v6.6、v6.12、v6.15、v6.17 的 `mm/vmscan.c` 均只有 `lru_gen_min_ttl`。无论早期 RFC 是否讨论过其它 TTL 上界，合入形态没有 `max_ttl_ms`。
2. **`lru_gen_shrink_node` 不是 6.1 的入口。** 6.1 是 `shrink_node → shrink_lruvec → lru_gen_shrink_lruvec`；6.6+ 才有根回收的 `lru_gen_shrink_node`。5.10 ACK backport 沿用 6.1 的 per-lruvec 形态。

---

## 四、5.10.257 依赖面逐项核对

### 4.1 基线说明

公开树 `android12-5.10`（5.10.245）与运行内核 5.10.257 相差 12 个 stable 小版本；运行内核另有未公开的本地补丁（例如 zstd `compression_level` 可调就是公开树没有的）。因此下表的行号以 **5.10.245 公开树**为准，运行内核同位置可能有少量偏移；结论按「同一 5.10 GKI 基线」判断。

### 4.2 逐项表

| 依赖项 | 5.10.245 中的位置 | 存在性/形态 | 与主线的差异 | ACK 5.10 的处理 |
|---|---|---|---|---|
| `struct folio` | `include/linux/mm_types.h` 全文无定义 | **不存在** | 主线 vmscan 全部 folio 化；5.10 是 `struct page` | ACK 把整个 MGLRU 改写成 page 版（`lru_gen_add_page`、`evict_pages`、`scan_pages`），不引入 folio 兼容层 |
| `page->flags` 代数位 | `include/linux/page-flags.h:151 __NR_PAGEFLAGS`；`include/linux/page-flags-layout.h:50-115`；`include/linux/mm.h:1110-1122` | 存在，需新增 `LRU_GEN_WIDTH/LRU_REFS_WIDTH` 位段 | 主线用 `kernel/bounds.c` 生成宽度；5.10 无 | ACK `kernel/bounds.c:25-30` + `page-flags-layout.h` + `mm.h` PGOFF 扩展 |
| 页标志空闲位 | 运行配置：64BIT、SPARSEMEM_VMEMMAP、KASAN_HW_TAGS、无 NUMA、`PG_oem_reserved_1..4`（`page-flags.h:145-149`） | 估算 `NR_PAGEFLAGS≈30`、ZONES_WIDTH=2、KASAN_TAG_WIDTH=8，剩余约 **24 位**；MGLRU 需 5 位 | 5.10.257 的 OEM 位已占 4 位，但仍足够 | 不冲突；移植时需按实际 `__NR_PAGEFLAGS` 复核 |
| `struct lruvec` | `include/linux/mmzone.h:280` | 存在；只有 legacy 字段 | 主线在 lruvec 内嵌 `lrugen/mm_state` | ACK `mmzone.h:384/421/438` 新增；**这是 pgdat 变大的根因** |
| `pglist_data->__lruvec` | `include/linux/mmzone.h:826` | 存在 | 同上 | 同上 |
| `struct mm_struct` 扩展 | `include/linux/mm_types.h:407`，`ANDROID_KABI_RESERVE(1)` 在 602 | 存在；有 1 个 KABI reserve | 主线加 `lru_gen` 子结构 | ACK 在 `ANDROID_KABI_RESERVE(1)` 之前插入 `lru_gen`（`mm_types.h:620-635`），并做 ABI Fixup |
| memcg | `CONFIG_MEMCG=y`；`include/linux/memcontrol.h:491 mem_cgroup_lruvec()` | 存在 | 一致 | ACK 在 `mm/memcontrol.c:5343 mem_cgroup_alloc()` 等位置挂接 |
| swap 路径 | `mm/swap_state.c:217 add_to_swap()`、`mm/page_io.c:199 swap_writepage()`、`254 __swap_writepage()` | 存在 | 一致 | MGLRU 复用 `shrink_page_list()`，不改 swap 核心 |
| workingset/refault | `mm/workingset.c:253 workingset_eviction()`、`282 workingset_refault()`；`mm/memory.c:3741` anon swap-in refault | 存在，但无 MGLRU shadow 编码 | 主线 MGLRU 在 shadow 中打包 min_seq/tier | ACK `mm/workingset.c` +108 行 |
| 页表遍历 | `include/linux/pagewalk.h:95 walk_page_range()`；`include/linux/mmu_notifier.h:68` | 存在 | 主线用 `walk_page_range` 的 mm_walk | ACK `support page table walks` +1171 行 |
| PTE young 清位 | `arch/arm64/include/asm/pgtable.h:822 ptep_test_and_clear_young()`、`852 pmdp_test_and_clear_young()` | 存在 | 主线有 `arch_has_hw_pte_young()` | ACK 在 `arch/arm64/include/asm/pgtable.h:1022` 定义 `#define arch_has_hw_pte_young cpu_has_hw_af` |
| 硬件 AF | `arch/arm64/include/asm/cpufeature.h:805 cpu_has_hw_af()`；运行配置 `CONFIG_ARM64_HW_AFDBM=y` | 存在 | 一致 | 可启用 `LRU_GEN_MM_WALK`（位 0x2） |
| lru 锁 | 5.10 是 `pgdat->lru_lock`；`mm/swap.c:88/211` 等 | 存在；**没有** `relock_page_lruvec`/lruvec lock | 主线 5.10 ACK 也直接用 `pgdat->lru_lock` | ACK `evict_pages()` 用 `spin_lock_irq(&pgdat->lru_lock)`（`mm_vmscan.c:4542`） |
| `mm_struct` 生命周期钩子 | `kernel/fork.c:1411 dup_mm()`、`kernel/exit.c:485 exit_mm()`、`fs/exec.c:978 exec_mmap()`、`kernel/sched/core.c:4021` context switch、`fs/fuse/dev.c:797` | 存在 | 主线用 `lru_gen_add_mm/use_mm` | ACK 在这些位置插入钩子（`lru_gen_init_mm/add_mm/use_mm/migrate_mm`） |
| THP | `CONFIG_TRANSPARENT_HUGEPAGE=y`（MADVISE） | 存在 | 一致 | MGLRU 的 `isolate_page/sort_page` 支持 THP；swap 时按 5.10 逻辑 split |
| `CONFIG_LRU_GEN` | `mm/Kconfig` 无 | **不存在** | 主线有 | ACK `mm/Kconfig:919` 增加 |
| 运行时接口 | `CONFIG_DEBUG_FS=y`、`CONFIG_SYSFS=y` | 存在 | 一致 | ACK 增加 `/sys/kernel/mm/lru_gen/{enabled,min_ttl_ms}`、`/sys/kernel/debug/lru_gen` |
| 厂商 hook | `mm/vmscan.c` 26 处 `trace_android_vh_*` | 存在 | 主线无 | 见 §6.4 |

### 4.3 结论

- **没有不可弥补的基础设施缺口**：5.10 有 page table walk、mmu_notifier、memcg、swap、workingset、PTE young 清位、硬件 AF；缺的是 folio（用 page 版绕过）和 `arch_has_hw_pte_young`（几行代码）。
- **最大硬伤确实是 page vs folio**，但 Google 已经把 5.10 的 page 版写完并在 Android 13 上量产，所以这不是「从零重写」，而是「移植 + 解决冲突」。
- `pgdat->lru_lock` 的旧锁模型反而让 5.10 版比 6.x 简单；但也意味着 5.10 版没有 6.3+ 的 per-node/memcg LRU 优化，长期维护会与主线分叉。

---

## 五、公开 backport 案例（源码级核实）

### 5.1 Google ACK `android13-5.10`（最直接、最完整的 5.10 参考）

- 仓库/分支：`aosp-mirror/kernel_common`，`android13-5.10`（GitHub 镜像；AOSP `kernel/common` 的同源镜像）。
- 形态：**page 版**（`mm/vmscan.c` 中 `lru_gen` 159 处，无 `struct folio`）。下列 `mm_vmscan.c` 行号均按该分支当前 tip（5.10.237）的文件计算；后续修复会带来少量偏移。
- 核心提交（按依赖顺序）：

| 提交 | 主题 | 规模 |
|---|---|---|
| `245ea1de3e20` | BACKPORT: mm/vmscan.c: refactor shrink_node() | +98/−88，1 文件 |
| `278f56801a16` | BACKPORT: mm: multi-gen LRU: groundwork | +424/−14，16 文件 |
| `8455e88fe4da` | BACKPORT: mm: multi-gen LRU: minimal implementation | +1023/−11，8 文件 |
| `fd80133d8ccd` | BACKPORT: mm: multi-gen LRU: exploit locality in rmap | +232/−2，7 文件 |
| `c2869b6c2225` | BACKPORT: mm: multi-gen LRU: support page table walks | +1171/−17，10 文件 |
| `e4ed63728232` | BACKPORT: mm: multi-gen LRU: optimize multiple memcgs | +95/−9，1 文件 |
| `e9983679e722` | BACKPORT: mm: multi-gen LRU: kill switch | +266/−9，6 文件 |
| `3369bf02b2cb` | UPSTREAM: mm: multi-gen LRU: thrashing prevention | +73/−3，2 文件 |
| `86b889811d1d` | BACKPORT: mm: multi-gen LRU: debugfs interface | +402/−10，2 文件 |
| `ee101878a8c8` | UPSTREAM: mm: multi-gen LRU: admin guide | +169/−1，4 文件 |

- **合计：31 个唯一文件，+3986/−190**（按 GitHub API 逐提交聚合）。
- 后续修复（同分支，均已核实）：

| 提交 | 主题 | 规模 | 说明 |
|---|---|---|---|
| `fd1290ee6cce` | ANDROID: GKI: MGLRU ABI Fixup | +33/−26 | 重排 `mm_struct/lru_gen_mm_walk` 字段，保持既有权重布局 |
| `f57b7aab8598` | ANDROID: MGLRU: Don't skip anon reclaim if swap low | −3 | 删掉 `nr_swap_pages < MIN_LRU_BATCH` 检查 |
| `f96eed0e7bf3` | ANDROID: MGLRU: Avoid reactivation of anon pages on swap full | +3 | 仅在 swap 完全为 0 时返回 swappiness 0 |
| `a550d93c939a` | UPSTREAM: fix crash during cgroup migration | +4/−1 | |
| `99c4f0739285` | BACKPORT: retry pages written back while isolated | +37/−11 | |
| `ffffed91822b` | BACKPORT: remove wait_event_killable() | +44/−76 | 修复低优先级卡死 |
| `61d7841115e8` | FROMGIT: Fix per-zone reclaim | +14/−4 | movable zone 下 min_seq 无法推进 |
| `df2ac088e3a6` | FROMGIT: Avoid race in inc_min_seq() | +7/−6 | |
| `40259b07af18` | FROMGIT: fix workingset accounting | +3/−2 | Android LMKD 依赖的 refault 统计 |
| `9b46410e61c2` + `a759d58f447b` | skip CMA pages（两个版本） | +21/−1、+1/−1 | |
| `d6ca4cd3755f` | Fix can_swap in lru_gen_look_around() | +2/−1 | |

- 配置：`mm/Kconfig:919` 增加 `LRU_GEN`、`928` 增加 `LRU_GEN_ENABLED`、`934` 增加 `LRU_GEN_STATS`。分支 tip 的 `arch/arm64/configs/gki_defconfig:130` 只有 `CONFIG_LRU_GEN=y`（默认不开）；`android14-5.15` 是 `136-137` 两行都 y，`android15-6.6` 是 `134-135` 两行都 y。
- 关键实现与主线 6.1 的对应：
  - `get_swappiness()`：`mm_vmscan.c:2716`
  - `should_run_aging()`：`3970`
  - `age_lruvec()`：`4028`
  - `lru_gen_age_node()`：`4067`
  - `lru_gen_look_around()`：`4129`
  - `sort_page()`：`4255`
  - `isolate_page()`：`4324`
  - `scan_pages()`：`4358`
  - `isolate_pages()`：`4483`
  - `evict_pages()`：`4525`
  - `get_nr_to_scan()`：`4626`
  - `should_abort_scan()`：`4656`
  - `lru_gen_shrink_lruvec()`：`4709`
  - `shrink_lruvec()` 接入：`5424/5437`
  - `shrink_node()`：`5673`
  - `kswapd_age_node()`：`6283/6289`
- 已知问题：上表修复提交本身就是 bug 清单；其中 `wait_event_killable` 卡死、per-zone reclaim、workingset 少计（影响 LMKD）、cgroup 迁移崩溃都在 5.10 线上真实出现过。

### 5.2 Samsung 5.10.269 社区移植（最接近 K60 的版本线）

- 仓库/分支：`milxnaq/android_kernel_samsung_s5e9925`，`sixteen`（`Makefile` SUBLEVEL=269）。
- 形态：page 版；`mm/vmscan.c` 中 `lru_gen` 160 处；`mm/Kconfig:1021` 起有 `LRU_GEN`。
- 配置：`arch/arm64/configs/s5e9925_defconfig:989-990` `CONFIG_LRU_GEN=y` / `CONFIG_LRU_GEN_ENABLED=y`；`:1843-1846` `CONFIG_ZRAM=m`、`CONFIG_ZRAM_WRITEBACK=y`、`CONFIG_ZRAM_LRU_WRITEBACK=y`。
- 组成：20 个 subject 含 `multi-gen` 的提交（另有若干 `mglru`/修复提交），基本是 ACK 系列 + 后续修复的重放；另有 2026 年的三个适配修复：
  - `20601cfd688d mm/lru_gen: fix race in isolate_page`：把 `ClearPageLRU()` 改为 `TestClearPageLRU()`，避免双线程隔离同一页导致 double-delete。该 tree 同时 backport 了 lruvec lock；**K60 仍是 `pgdat->lru_lock`，是否复现需在目标树上验证**（同一把锁下隔离是串行的，风险较低，但不能据此断言不存在）。
  - `28f8d8d6658f mm/vmscan: make MGLRU mm walk state per reclaim thread`：`kswapd_threads=2` 时共享 `pgdat->mm_walk` 导致串状态、内核 paging request 崩溃。**K60 的 ROM cmdline 是 `kswapd_per_node=1`**（`vendor_boot.img` 中 `... page_poison=on kswapd_per_node=1 ...`），默认不触发；但 K60 源码支持 `kswapd_per_node>1`，若改 cmdline 就会踩到。
  - `cb0a9666dde7 fixup! mm/lru: replace pgdat lru_lock with lruvec lock`：同样是 lruvec lock 基线的适配。
- 价值：证明 5.10.269 + page 版 + zram writeback 可以量产；也证明 5.10 backport 在厂商定制（多 kswapd、lruvec lock）下还有尾部 bug。

### 5.3 OpenWrt 5.15（生产级、默认开启）

- `openwrt/openwrt` tag `v23.05.0`：`target/linux/generic/config-5.15:3229-3231` 为 `CONFIG_LRU_GEN=y`、`CONFIG_LRU_GEN_ENABLED=y`、`# CONFIG_LRU_GEN_STATS is not set`。
- 补丁：`target/linux/generic/backport-5.15/020-v6.*` 共 **29 个**，包含：
  - `v6.1-01/02`：`arch_has_hw_pte_young`、`ARCH_HAS_NONLEAF_PMD_YOUNG` 前置；
  - `v6.1-03`：refactor `shrink_node()`；
  - `v6.1-04`：revert `mm_inline.h` 的 `__update_lru_size` 折叠；
  - `v6.1-05..15`：MGLRU 主体 + retry + `lru_gen_add_mm` IRQ 修复；
  - `v6.2-16`：cgroup 迁移崩溃修复；
  - `v6.3-19..29`：`vma_has_recency`、`POSIX_FADV_NOREUSE`、per-node 链表、移除 fairness safeguard、`should_run_aging` 重排、`arch_has_hw_pte_young` 简化、避免无效重试。
- 规模约 4.2k 行新增；**默认开启**，是「page 版可以做到生产质量」的最强旁证。其代价是要把 6.3 的结构性重做也一起 backport，工作量大于只移植 6.1 形态。

### 5.4 arter97 OnePlus 5.4（更老的 page 版）

- `arter97/android_kernel_oneplus_sm8350`，`master`，`Makefile` 5.4.249。
- `mm/vmscan.c` 中 `lru_gen` 163 处；`mm/Kconfig:817` 起有 `config LRU_GEN`；根目录 `defconfig:906-907` `CONFIG_LRU_GEN=y` / `CONFIG_LRU_GEN_ENABLED=y`。
- 说明 page 版可以下探到 5.4；但 5.4 与 5.10 的 mm 差异更大，不能直接拿来做 K60 的骨架。

### 5.5 规模与形态汇总

| 案例 | 基线 | 形态 | 改动规模 | 默认启用 | 已知问题 |
|---|---|---|---|---|---|
| Google ACK `android13-5.10` | 5.10.237 | page | 10 核心提交，31 文件，+3986/−190；+9 修复 +133/−103；ABI Fixup +33/−26 | 编译进内核，默认关（`gki_defconfig` 仅 `LRU_GEN=y`） | 见 §5.1 修复表（workingset 少计、per-zone、inc_min_seq 竞态等） |
| milxnaq Samsung `s5e9925` | 5.10.269 | page | 20 个 `multi-gen` 提交 + 若干 `mglru` 修复（量级与 ACK 相当） | `LRU_GEN_ENABLED=y` | 多 kswapd / lruvec lock 下的 isolate 竞态（2026 修复） |
| OpenWrt `v23.05.0` | 5.15 | page | 29 个 patch，约 4.2k 行 | `LRU_GEN_ENABLED=y` | 需连带 backport 6.3 的 per-node/fairness 重做，以及 per-zone reclaim 修复 |
| arter97 OnePlus 9 | 5.4.249 | page | 与 ACK 同级（未逐提交聚合） | `LRU_GEN_ENABLED=y` | 5.4 基线差异更大；有 arm64 编译/isolate 修复 |

### 5.6 已确认不存在/未找到

- **linux-stable 5.10.y / 5.15.y / 5.4.y 均无 MGLRU**：`git.kernel.org/.../stable/linux.git/plain/mm/vmscan.c?h=linux-5.15.y` 等 `lru_gen` 计数为 0，`mm/Kconfig` 无 `LRU_GEN`。feature 不会进 stable。
- **Ubuntu 22.04（5.15）未启用**：Launchpad `debian.master/config/annotations` 无 `LRU_GEN/MGLRU`。
- **Debian 11（5.10）未启用**：`sources.debian.org` 的 `debian/config/config` 无 `CONFIG_LRU_GEN`。
- **Qualcomm `msm-5.10` 公开分支无**：CodeLinaro `KERNEL.PLATFORM.1.0.c27`、`msm-5.10.c4` 的 `mm/vmscan.c` 均 0 处 `lru_gen`。
- **AOSP `android12-5.10` 无**：分支 tip 的 `mm/vmscan.c` 0 处；这正是 K60 的基线。
- **未找到 OnePlusOSS/LineageOS `android_kernel_oneplus_sm8450`（5.10）的源码级 MGLRU 证据**；只有二手讨论，不作为证据。

### 5.7 把 ACK 系列试应用到 5.10.245（hunk 级验证）

方法：从 10 个核心提交的 patch 中提取所有 `+++ b/` 路径，把这 31 个文件从 5.10.245 树复制到骨架目录，按依赖顺序 `patch -p1 --forward --batch`。结果：

- `mm/vmscan.c` 的主体 hunk 全部落地，偏移约 +15～+19 行；
- `include/linux/mmzone.h`、`mm/memcontrol.c`、`kernel/fork.c`、`fs/exec.c`、`mm/memory.c`、`mm/huge_memory.c` 等大多落地；
- **需要人工合并的 5 个文件**：
  1. `include/linux/mm_inline.h`（`page_lru/page_off_lru` 的 5.10 签名与 ACK 基线不同）；
  2. `include/linux/page-flags-layout.h`（5.10.245 没有 ACK 的 `LRU_REFS_WIDTH 0` 脚手架，布局条件也不同）；
  3. `mm/swap.c`（`mark_page_accessed` 附近上下文差异）；
  4. `mm/rmap.c`（`page_referenced_one` 的 PVMW 上下文差异）；
  5. `mm/memcontrol.c`（`mem_cgroup_alloc` 的厂商 hook 位置差异）。
- 说明：部分失败是前序 hunk 未落造成的级联，但仍可判断「这是合并工作，不是重写」。K60 的 vendor 树在 `mm/vmscan.c` 还有 26 处 `trace_android_vh_*`，实际冲突面大于这次干净基线试应用。

---

## 六、K60 落地约束：GKI 与 KMI（本报告的关键阻断项）

### 6.1 只能内置，不能做 vendor 模块

MGLRU 修改的是核心 mm：`mm/vmscan.c`、`include/linux/mmzone.h`、`include/linux/mm_types.h`、`include/linux/page-flags*.h`、`kernel/bounds.c`、`mm/swap.c`、`mm/rmap.c`、`mm/workingset.c`、`mm/memcontrol.c`、页表遍历钩子。它没有 `tristate`，也不存在「vendor_dlkm 模块」形态。必须在 `boot.img` 的 vmlinux 中编译进去。

### 6.2 ABI/KMI 证据链

1. **内核开启 CRC 校验**：IKCONFIG `CONFIG_MODVERSIONS=y`（`config_IKCONFIG.txt:811`），`CONFIG_MODULE_FORCE_LOAD` 未开（`:808`）。
2. **加载器行为**：`kernel/module.c:1311 check_version()` 对每个导入符号比较 `__versions` 中的 CRC；不匹配走 `:1355` 打印 `disagrees about version of symbol`，`:1495` 返回 `-EINVAL`，模块加载失败。
3. **ABI XML 明确记录 pgdat 尺寸与 CRC**：`android/abi_gki_aarch64.xml:7086`：
   ```xml
   <elf-symbol name='contig_page_data' size='5696' type='object-type'
               binding='global-binding' ... crc='0xa714dd23'/>
   ```
   `find_vma` 在 `:2716` 记录 `crc='0x806ab898'`。
4. **vendor 模块记录同样的 CRC**（解析 `__versions` 节）：
   - `zsmalloc.ko`：`contig_page_data=0xa714dd23`，`module_layout=0x7c24b32d`；
   - `msm_kgsl.ko`：`contig_page_data=0xa714dd23`，`find_vma=0x806ab898`，`get_user_pages=0x3efe018`；
   - `msm_sysstats.ko`：`contig_page_data=0xa714dd23`；
   - `frpc-adsprpc.ko`：导入 `find_vma`（以 `struct mm_struct *` 为参数）。
   - `zram.ko` 不直接导入 `contig_page_data`，但导入 `zs_get_total_pages=0xcbe56bc2`，依赖 `zsmalloc.ko`；因此 zram 会被 `zsmalloc` 的 CRC 失败连带拖死。
5. **MGLRU 必然改变这些类型**：
   - `struct lruvec` 在 `include/linux/mmzone.h:280`，`pglist_data` 在 `:826` 内嵌 `struct lruvec __lruvec`；
   - ACK 在 `struct lruvec` 中加入 `struct lru_gen_struct lrugen` + `struct lru_gen_mm_state mm_state`（`mmzone.h:384/421`），按 `MAX_NR_GENS=4`、`ANON_AND_FILE=2`、`MAX_NR_ZONES=3~4`、`MAX_NR_TIERS=4` 估算约 **1.0–1.2 KB**；
   - `ABI XML` 记录 `pglist_data`（`contig_page_data`）为 5696 B；增加 1.2 KB 后尺寸必然变化，CRC 也必然变化【推断，基于 genksyms 对结构体类型的展开规则】。
   - `struct mm_struct` 增加 `lru_gen`（约 32 B），`find_vma/get_task_mm` 等以 `struct mm_struct *` 为参数的导出符号 CRC 会变化【推断】。

**结论**：`contig_page_data` 的尺寸/CRC 被 ABI XML 与 3 个 vendor 模块直接记录，MGLRU 使 `pglist_data` 变大是确定的，因此这 3 个模块的 CRC 冲突是**确定性的**；`find_vma` 被 2 个模块记录，其 CRC 是否随 `mm_struct` 变化需构建后确认（按 genksyms 规则大概率会变）。当前 ROM 能启动，说明这些模块的 CRC 与运行内核一致；一旦内核结构变化，`msm_kgsl.ko`（GPU）和 `zsmalloc.ko`（zram 的分配器）会最先加载失败。`CONFIG_MODULE_FORCE_LOAD` 未开，无法用 `modprobe --force` 绕过。

### 6.3 三条出路

| 方案 | 做法 | 代价/风险 |
|---|---|---|
| A. 重建受影响模块 | `zsmalloc` 可在公开树重建；`msm_kgsl`/`frpc-adsprpc`/`msm_sysstats` 需 QTI/Xiaomi vendor 源码，公开树没有 `drivers/gpu/msm` | 需要与 ROM 完全匹配的 vendor 源码与 clang 18 构建链；闭源/缺失源码时不可行 |
| B. 保持 `pglist_data`/`mm_struct` 布局 | 把 `lrugen/mm_state` 移出 `lruvec`，改为按 lruvec 单独分配 + 指针/索引访问；或塞进现有 KABI 保留位（空间不够） | 需要重写 MGLRU 中所有 `lruvec->lrugen` 访问（数百处），工作量大，且与主线分叉 |
| C. 关闭 `CONFIG_MODVERSIONS` | 让加载器跳过 CRC 校验 | 全局失去 ABI 保护；模块按旧偏移访问新结构会静默越界/读写错位，**不建议** |

### 6.4 与现有 zram/lz4/zstd 方案的冲突面

- **代码层无冲突**：MGLRU 不改 `drivers/block/zram/*`、`crypto/zstd.c`、`crypto/lz4*`；zram 的 `comp_algorithm`、zstd `compression_level`、`disksize`、`mem_limit`、writeback 都照旧。
- **模块加载层有冲突**：`zram.ko → zsmalloc.ko → contig_page_data` 的 CRC 链，见 §6.2。
- **行为层有耦合**：MGLRU 改变 anon/file 回收比例与节奏，zram 看到的写入量、压缩 CPU、`pswpout` 都会变；zstd 等级/算法调优仍然有效，但基线会移动。
- **厂商 hook 失效**：K60 的 `mm/vmscan.c` 有 26 处 `trace_android_vh_*`。其中 `tune_swappiness`（`:2354`）、`tune_scan_type`（`:2429`）、`tune_inactive_ratio`（`:2313`）、`inactive_is_low`（`:2304`）位于 legacy `get_scan_count/shrink_active_list` 路径，MGLRU 启用后不会执行。`page_should_be_protected` 在 `shrink_page_list`（`:1035`）和 `shrink_active_list`（`:2136`）各有一处；`page_trylock` 也有两套（`:1039` 在 `shrink_page_list`，`:2146` 起在 `shrink_active_list`）。MGLRU 复用 `shrink_page_list`，所以 `:1035/:1039` 这套继续生效，`:2136/:2146` 这套随 legacy active 路径失效。若 HyperOS 依赖 `tune_swappiness` 做机型调参，MGLRU 下会静默丢失。

---

## 七、MGLRU 到底怎么决定「往 zram 换出有多积极」

### 7.1 先给结论：没有单一旋钮，是五级反馈的结果

MGLRU 不是「按 swappiness 百分比扫 anon」的模型。anon 页被写进 zram 的量，由以下五级共同决定：

1. **是否有内存压力**（kswapd 水位 / 直接回收）——决定回收是否启动；
2. **代际是否需要老化**（`should_run_aging`）——决定冷页是否被推到最老代；
3. **选 anon 还是 file**（`min_seq` 比较 + swappiness + refault 反馈）——决定 anon 被选中的概率；
4. **每轮隔离/回收多少**（`nr_to_scan = total >> priority`、`MIN/MAX_LRU_BATCH`、`should_abort_scan`）——决定速率；
5. **swap/zram 是否还能接收**（`get_swappiness` 的 swap 余量检查、`add_to_swap`、zram `mem_limit`）——决定最后一公里是否成功。

### 7.2 调用链（以 v6.1 为准；5.10 ACK 同构）

```
kswapd()
 └─ balance_pgdat()                                  mm/vmscan.c:6990
     ├─ kswapd_age_node()                            :6766
     │   └─ lru_gen_age_node()                       :4527
     │       ├─ set_mm_walk(pgdat)
     │       ├─ for each memcg: age_lruvec()          :4488
     │       │   ├─ get_swappiness()                  :3160
     │       │   ├─ should_run_aging()                :4431
     │       │   └─ try_to_inc_max_seq()              :4367 → inc_max_seq():4311
     │       └─ （min_ttl 开启且所有代都年轻）out_of_memory()
     └─ kswapd_shrink_node() → shrink_node()          :6124
         └─ shrink_node_memcgs()                       :6066
             └─ shrink_lruvec()                        :5877
                 └─ lru_gen_shrink_lruvec()            :5163
                     ├─ get_swappiness()                :3160
                     ├─ get_nr_to_scan()                :5080
                     │   └─ should_run_aging()          :4431
                     │       └─ try_to_inc_max_seq()    :4367
                     ├─ evict_folios()                  :4979
                     │   ├─ isolate_folios()            :4937
                     │   │   ├─ get_type_to_scan()      :4909  ← anon/file 选择
                     │   │   └─ scan_folios()           :4814
                     │   │       ├─ sort_folio()        :4714  ← tier 保护/回写等待
                     │   │       └─ isolate_folio()     :4776
                     │   └─ shrink_folio_list()         ← 复用 legacy 回收
                     │       ├─ add_to_swap()           mm/swap_state.c:217
                     │       └─ pageout() → swap_writepage()
                     │           └─ __swap_writepage()  mm/page_io.c:254
                     │               ├─ bdev_write_page() → zram_rw_page()   :305
                     │               └─ submit_bio() → zram_submit_bio()     :326
                     └─ should_abort_scan()             :5110
```

直接回收（`try_to_free_pages`）走同一个 `shrink_node`；区别是直接回收在 `sc->priority == DEF_PRIORITY`（12）时不会主动老化，只有优先级降到 11 以下才在 `get_nr_to_scan()` 里调用 `try_to_inc_max_seq()`（`5080` 附近）。kswapd 每轮 `balance_pgdat` 先老化一次，再回收。

### 7.3 分代：页怎么进最年轻代，`min_seq/max_seq` 怎么走

【源码】`mm_inline.h:220 lru_gen_add_folio()`：

- 页刚 fault 进来时，ACK 5.10 的 `lru_cache_add()` 在 `lru_gen_in_fault()` 且非 `PF_MEMALLOC` 上下文会 `SetPageActive()`（`mm_swap.c:524-527`）；主线 6.1 对应 `folio_add_lru()`（`mm/swap.c:521-528`）里的 `folio_set_active()`。随后 `lru_gen_add_page/folio()` 看到 `PageActive` → 放进 `max_seq`（最年轻代）。
- anon 但不在 swapcache（冷页、暂时不可换出）、或脏页正在回写 → 放进 `min_seq+1`（次老代）。
- 其余干净冷页 → 放进 `min_seq`（最老代）。

页表遍历 `walk_pte_range()` 发现 young PTE → `lru_gen_look_around()` 或批量 `folio_update_gen()` 把页直接提到 `max_seq`（`mm_vmscan.c:3648`）。`mark_page_accessed()` 只增加 refs/tier 位，不移动代。

老化：`inc_max_seq()`（`4311`）在代数达到 `MAX_NR_GENS=4` 时先 `inc_min_seq()` 腾出最老代，然后 `max_seq+1`，并记录 `timestamps[next]=jiffies`。回收：`try_to_inc_min_seq()`（`4268`）只在最老代所有 zone 链表为空时推进 `min_seq`。

**代差什么时候被拉大**：

- `can_swap=0`（`sc->may_swap` 为 0，或 `get_swappiness()` 返回 0）时，`should_run_aging()` 和 `isolate_folios()` 都从 `!can_swap` 开始，只处理 file；anon 的 `min_seq` 不推进，anon 代差可以逐步拉到 `MAX_NR_GENS` 上限。
- anon 页脏、正在回写或被锁时，`sort_folio()` 会把它 `folio_inc_gen()` 到下一代并等待；mapped 且 `sc->may_unmap=0` 时 `isolate_folio()` 直接失败，页留在原代。两种情况都会让最老代无法清空，`min_seq` 推进受阻。
- memcg 低于 `memory.min`/`memory.low` 时 `get_nr_to_scan()` 直接返回 0，整块不回收。

### 7.4 类型选择：swappiness 在 MGLRU 里到底怎么用

【源码】`mm_vmscan.c:4909 get_type_to_scan()`：

```c
int gain[ANON_AND_FILE] = { swappiness, 200 - swappiness };
read_ctrl_pos(lruvec, LRU_GEN_ANON, 0, gain[LRU_GEN_ANON], &sp);
read_ctrl_pos(lruvec, LRU_GEN_FILE, 0, gain[LRU_GEN_FILE], &pv);
type = positive_ctrl_err(&sp, &pv);
```

`gain` 是 refault 成本比较的权重，不是扫描百分比。`positive_ctrl_err()`（`3632`）比较两类的 `refaulted/total`，再乘 gain；`refaulted < MIN_LRU_BATCH` 时直接认为该类可扫。

`isolate_folios()`（`4937`）的快速判定顺序：

```c
if (!swappiness)                          type = LRU_GEN_FILE;      // 0：只回收 file
else if (min_seq[ANON] < min_seq[FILE])   type = LRU_GEN_ANON;      // anon 更老：先 anon
else if (swappiness == 1)                 type = LRU_GEN_FILE;      // 1：file 优先，失败再 anon
else if (swappiness == 200)               type = LRU_GEN_ANON;      // 200：anon 优先
else                                      type = get_type_to_scan(...); // 按 refault 成本比较
```

关键含义：

- **`swappiness=0` 不是「少换 anon」，而是「完全不换 anon」**：`for (i = !swappiness; ...)` 从 file 开始，且 `get_swappiness()` 返回 0 后 `can_swap=0`，`should_run_aging()` 只统计 file，anon 不参与老化/回收。
- **`swappiness=1` 是「file 优先但保留 anon 兜底」**：前提是 anon 的 `min_seq` 不比 file 更老（更老时前面的 `min_seq[ANON] < min_seq[FILE]` 分支优先，仍先 anon）。`sc->may_swap=0` 的全局回收会走这个分支（`5163` 附近），先扫 file；file 扫不动时 `for` 循环会切到 anon。
- **`swappiness=200` 是「anon 优先」**：等价于旧 LRU 的极端值，但 MGLRU 仍会在 anon 代为空时回退到 file。
- **中间值（本机 100）是权重**：`gain={100,100}`，完全由 refault 成本决定先扫谁；如果 anon 的 `min_seq` 更老，则**不看 swappiness 直接先 anon**（`min_seq[ANON] < min_seq[FILE]` 分支）。
- **取值范围与钳制**：`/proc/sys/vm/swappiness` 由 `kernel/sysctl.c:2873-2880` 的 `proc_dointvec_minmax` 限定在 `0..200`（`SYSCTL_ZERO`/`SYSCTL_TWO_HUNDRED`）；debugfs 的 `run_cmd()` 也拒绝 `>200`（`mm_vmscan.c:5689-5691`）。`get_swappiness()` 本身返回 `mem_cgroup_swappiness(memcg)`（root/cgroup2 即全局值），并在 swap 不足时强制返回 0，不做其他钳制。
- `get_swappiness()`（`3160`）在主线的取值：
  ```c
  if (!can_demote(pgdat->node_id, sc) &&
      mem_cgroup_get_nr_swap_pages(memcg) < MIN_LRU_BATCH)  // 64 页 = 256KB
      return 0;
  return mem_cgroup_swappiness(memcg);
  ```
  K60 无 NUMA/无 demotion，所以 **swap 余量小于 256KB 时 MGLRU 直接停止 anon 回收**（这是 6.1 行为）。
- **5.10 ACK 的差异**：ACK 先删掉 `< MIN_LRU_BATCH` 检查（`f57b7aab8598`），再加 `<= 0` 检查（`f96eed0e7bf3`）。最终行为是：**只要 swap 还有 1 页就继续换 anon，直到完全满才停**。这比 6.1 更激进，目的是让 LMKD 在 swap 快满时仍能看到 PSI/回收压力，而不是提前停止导致 file cache 被打爆。代价是 zram 满时更容易出现「隔离→换出失败→重新激活」的抖动（`Avoid reactivation of anon pages on swap full` 的提交信息明确提到）。

### 7.5 refault/tier 反馈

【源码】`mm/workingset.c`：

- 回写/回收时 `workingset_eviction()`（`351`）→ `lru_gen_eviction()`（`220`）把 `min_seq`、refs 打包进 shadow，并 `atomic_long_add(evicted[hist][type][tier])`。
- 换入时 `workingset_refault()`（`385`）→ `lru_gen_refault()`（`247`）校验 shadow 的 memcg/nid/min_seq，匹配则 `atomic_long_add(refaulted[hist][type][tier])`；若在 fault 上下文或 refs 达到上限，还会 `folio_set_workingset()` 并计 `WORKINGSET_RESTORE`。
- `get_tier_idx()`（`4889`）和 `get_type_to_scan()`（`4909`）读取 `avg_refaulted/avg_total`，用 `positive_ctrl_err()` 决定：
  - 某 tier 的 refault 率明显高于第一层 → 该 tier 的页继续保护（`sort_folio()` 里 `tier > tier_idx` 时 `folio_inc_gen()`，`4753`）；
  - anon 的 refault 率相对 file 更高 → 下一轮更偏向 file。

这就是 MGLRU 的「PID 式」反馈：**换出多的类型/tier，如果很快又被换入，下一轮就会被保护；反之会被继续换出**。对 zram 来说，频繁换入的 anon 页会被 tier 保护，减少「换出→立刻换入」的抖动；但首次冷启动或新分配的 anon 没有历史，仍会被换出。

### 7.6 扫描批量与过换出保护

- `should_run_aging()` 里 `*nr_to_scan = total >> sc->priority`（`4431` 附近）；DEF_PRIORITY=12 时是总量的 1/4096，优先级越低扫得越多。
- `scan_folios()` 每轮最多 `MAX_LRU_BATCH=4096` 页（16 MB）；`isolate_folio()` 累计到 `MIN_LRU_BATCH=64` 页（256 KB）就跳出（`4814` 附近），交给 `shrink_folio_list()` 做实际回收。
- `should_abort_scan()`（`5110`）：
  - 直接回收：`max_seq - seq > 1` 时停止（每个 memcg 最多老化一次，保证公平）；
  - **`sc->nr_reclaimed >= sc->nr_to_reclaim && need_swapping` 时停止**——这是明确的「不要过度换出」保护；
  - kswapd：只有所有可回收 zone 都高于 high watermark 才停。
- 因此「MGLRU 多积极」不是由单个参数决定，而是 `nr_to_reclaim`（来自分配阶/水位）、`priority`、`need_swapping` 和 zone 水位共同决定。

### 7.7 anon 页到 zram 的最后一公里

【源码】

1. 5.10 的 `shrink_page_list()`（v6.1 对应 `shrink_folio_list()`）对 `PageAnon && PageSwapBacked` 的页调用 `add_to_swap()`（5.10 `mm/vmscan.c:1297-1331`）；`add_to_swap()` 通过 `get_swap_page()` 分配 swap slot，失败则 `activate_locked`（页被重新激活）。
2. 写回：`pageout()` → `mapping->a_ops->writepage` = `swap_writepage()`（`mm/page_io.c:199`）→ `__swap_writepage()`（`254`）。
3. zram 是块设备且实现了 `rw_page`，`swapon` 时 `mm/swapfile.c:3306` 置 `SWP_SYNCHRONOUS_IO`；于是 `__swap_writepage()` 先走 `bdev_write_page()`（`page_io.c:305`）→ `zram_rw_page()`（vendor `zram_drv.c:1651`）→ `zram_bvec_write()`；失败再走 `submit_bio()`（`page_io.c:326`）→ `zram_submit_bio()`（`1616`）。
4. `zram_bvec_write()` 压缩后写 zsmalloc；若 `zram->limit_pages && alloced_pages > limit_pages`，`__zram_bvec_write()` 返回 `-ENOMEM`（vendor `zram_drv.c:1410`），写回失败，页保持脏/激活，回收会重试——这是 zram `mem_limit` 打满时的抖动来源。K60 启动脚本没有设置 `mem_limit`（默认 0，不限制），所以正常情况下只受 `disksize`（4 GB）限制。
5. swap 满时 `get_swap_page()` 失败，`add_to_swap()` 返回 0，页被重新激活；MGLRU 的 `sort_folio()` 会给它 `folio_inc_gen()`（保护一代），但下一次回收还会再试。ACK 的 `Avoid reactivation...` 补丁就是为了在 swap 完全满时把 `swappiness` 归零，避免这种无意义抖动。

### 7.8 6.1 与 6.6/6.12 的行为差异（对 zram 有意义的部分）

| 行为 | 6.1 | 6.6/6.12 | 对 zram 的影响 |
|---|---|---|---|
| 回收入口 | 每 lruvec `lru_gen_shrink_lruvec` | 根回收 `lru_gen_shrink_node` + memcg LRU 轮转 | 多 memcg 下 6.6+ 更不容易反复打一个 memcg；后台应用多时 zram 写入更均匀 |
| aging 触发 | `should_run_aging` + fairness safeguard | 移除 fairness safeguard，`lruvec_is_reclaimable` 以 TTL 为主 | 6.1 更容易老化，冷 anon 更快进入最老代；6.6+ 更保守 |
| swap 余量检查 | `< 256KB` → swappiness 0 | 6.12 显式 `!sc->may_swap`；其余同 | 6.1 在 zram 快满时提前停；ACK 5.10 改成「满才停」 |
| `!__GFP_IO` | 无特殊处理 | `isolate_folios` 在 `!__GFP_IO` 时 file 优先 | 6.12 在无 IO 上下文更少碰 anon，减少 zram 写入失败 |
| swappiness 上限 | 200（字面量） | 6.12 `MAX_SWAPPINESS=200` + proactive 参数；2025 年补丁增加 `SWAPPINESS_ANON_ONLY` | 6.12 可对 `memory.reclaim` 指定 0–200；5.10 没有 |
| `min_ttl_ms` | 有，默认 0 | 有，默认 0 | 三个版本一致；不开就没有工作集保护 |
| `max_ttl_ms` | 无 | 无 | 任务描述中的该参数不存在 |

### 7.9 K60 当前参数下的行为推演【推断】

设备启动脚本（`vendor/vendor_a/bin/init.kernel.post_boot.sh`）：

- `swappiness=100`（`:134`）；`watermark_scale_factor=1`（`:138`）；`watermark_boost_factor=0`（`:141`）；`min_free_kbytes` 按内存档位 11584/8192/5792/4096（`:160-169`）。
- zram `disksize` = RAM 的 50%，上限 4096 MB（`:46-64`）；`swapon -p 32758`（`:76`）；未设置 `mem_limit`、`backing_dev`/`writeback`。
- `kswapd_per_node=1`（`vendor_boot.img` cmdline）。

因此：

- 8 GB 及以上机型 zram 都是 4 GB（8 GB 恰好 4096 MB，12/16 GB 被 4096 MB 上限截断）；`swappiness=100` 在 MGLRU 中是中性权重，anon/file 谁先扫取决于 `min_seq` 和 refault 成本。
- `watermark_scale_factor=1` 意味着 kswapd 只在接近 min watermark 时醒来，更多依赖直接回收；直接回收在 DEF_PRIORITY 不老化，优先级降低后才老化，**首轮延迟可能比 legacy LRU 高**，但后续有页表遍历的 young 信息，长期抖动更少。
- 4 GB zram 满后（ACK 行为）`swappiness` 归零，anon 停止换出；如果没有 `mem_limit`，zram 会一直用到 4 GB 的 swap 槽位（disksize 是未压缩容量），随后 `get_swap_page()` 失败，进入「激活-重试」循环。这是需要在真机上重点观察的拐点。

---

## 八、可落地的控制手段

### 8.1 参数总表

| 参数 | 路径 | 范围/默认（K60） | 作用点 | 调大/调小的效果 |
|---|---|---|---|---|
| MGLRU 总开关 | `/sys/kernel/mm/lru_gen/enabled` | 0x0–0x7；由 `CONFIG_LRU_GEN_ENABLED` 决定初值 | `lru_gen_change_state()`（`5304`）、static key | 0=回到 legacy active/inactive；1=核心；+2=叶 PTE 批量清 young；+4=非叶 PMD（arm64 通常不可用） |
| 工作集保护 | `/sys/kernel/mm/lru_gen/min_ttl_ms` | 0（默认）–UINT_MAX | `age_lruvec()`（`4488`） | 调大：最近 N ms 的页不老化，换出更保守；过大→OOM |
| swappiness | `/proc/sys/vm/swappiness` | 0–200，K60=100 | `get_swappiness()`（`3160`）、`get_type_to_scan()`（`4909`） | 0=完全不换 anon；1=file 优先；200=anon 优先；中间=refault 权重 |
| zram 容量 | `/sys/block/zram0/disksize` | 4 GB（脚本设置） | swap slot 总数 | 调大：可用 swap 更多，anon 换出更持久；调小：更早满 |
| zram 内存上限 | `/sys/block/zram0/mem_limit` | 0（不限） | `__zram_bvec_write()`（vendor `:1410`） | 设小：压缩内存到上限后写失败，回收抖动；不建议在手机上设 |
| zram 算法 | `/sys/block/zram0/comp_algorithm` | 由内核/脚本决定（lzo-rle/lz4/zstd） | zcomp | 影响压缩率/CPU，不直接改换出策略 |
| zstd 等级 | `/sys/module/zstd/parameters/compression_level` | 1–22，boot_Nemo 默认 1 | zstd 压缩 | 等级高：省内存、费 CPU；不改变 MGLRU 选页 |
| zram 回写 | `/sys/block/zram0/backing_dev`、`writeback`、`idle` | 未配置 | zram 把冷页写到磁盘 | 开启会释放 zram slot，间接让 `get_swappiness` 保持非 0，anon 换出更持久；代价是磁盘 IO |
| kswapd 水位 | `/proc/sys/vm/watermark_scale_factor` | 1（脚本） | kswapd 唤醒 | 调大：更早回收、更多后台换出；调小：更晚、更多直接回收 |
| 最小空闲 | `/proc/sys/vm/min_free_kbytes` | 11584/8192/5792/4096 | 水位基数 | 调大：更早回收；调小：更晚 |
| 水位提升 | `/proc/sys/vm/watermark_boost_factor` | 0 | 碎片化时的额外水位 | 0 表示关闭 boost；手机通常保持 0 |
| cgroup 限制 | `/sys/fs/cgroup/.../memory.max`、`memory.high` | 由系统设置 | memcg 回收 | 收紧某组会触发该组 memcg 回收，MGLRU 按 memcg 处理 |
| 主动回收 | `memory.reclaim` | 6.12+ 支持 swappiness 参数；5.10 不支持 | `run_cmd()`/`run_eviction()` | 5.10 只能用 debugfs `-` 命令 |

### 8.2 三种调法

**A. 让 zram 换出更保守（减少 anon 写入、优先保 anon）：**

```sh
# 1) 保护最近 1 秒的工作集（按需 500–3000）
echo 1000 > /sys/kernel/mm/lru_gen/min_ttl_ms

# 2) 降低 anon 权重（100 → 60 或更低；0 是完全不换 anon，谨慎）
echo 60 > /proc/sys/vm/swappiness

# 3) 让 kswapd 晚一点启动（可选；watermark_scale_factor 最低 1）
echo 1 > /proc/sys/vm/watermark_scale_factor

# 4) 确认 MGLRU 仍开启
cat /sys/kernel/mm/lru_gen/enabled
```

预期：`pgscan_*_anon` 下降、`pswpout` 下降、zram `orig_data_size` 增长变慢；代价是 file cache 更容易被回收，冷启动/相册/视频缓存可能变慢。

**B. 让 zram 换出更积极（更快把冷 anon 压进 zram）：**

```sh
echo 0 > /sys/kernel/mm/lru_gen/min_ttl_ms
echo 200 > /proc/sys/vm/swappiness     # anon 优先
echo 3 > /sys/kernel/mm/lru_gen/enabled # 核心 + 叶 PTE walk（arm64 通常显示 0x3）
echo 50 > /proc/sys/vm/watermark_scale_factor  # 更早唤醒 kswapd（按需 10–100）
```

预期：`pgscan_*_anon`、`pswpout` 上升，zram `orig_data_size` 增长加快；代价是压缩 CPU、换入延迟、zram 更快接近 4 GB、LMKD 可能更早杀进程。

**C. 定向回收（仅 6.12+；5.10 不可用）：**

```sh
echo "1G swappiness=200" > /sys/fs/cgroup/<group>/memory.reclaim
```

5.10 backport 没有 `proactive_swappiness`；只能用 debugfs：

```sh
# 对 memcg_id=1、node 0、从 min_gen 开始回收 10000 页
echo "- 1 0 0 200 10000" > /sys/kernel/debug/lru_gen
```

### 8.3 副作用

- `swappiness=0`：anon 完全不换出，zram 闲置；anon 多的工作负载会直接 OOM 或触发 LMKD。
- `swappiness=200`：file cache 被压制，应用冷启动、相册缩略图、OTA 校验等变慢；zram 更快满。
- `min_ttl_ms` 过大：MGLRU 在所有代都年轻于 TTL 时会主动 `out_of_memory()`（`4527` 的注释与代码），有提前杀进程风险。
- `watermark_scale_factor` 过大：kswapd 更忙，CPU/功耗上升；过小：直接回收增多，分配延迟抖动。
- 关闭 MGLRU（`echo 0`）：回到 legacy，K60 的 `tune_swappiness/tune_scan_type/inactive_ratio` 等 vendor hook 重新生效；但会失去 MGLRU 的 refault 反馈和页表遍历。
- 开启 zram writeback：释放 zram slot，anon 换出更持久，但增加磁盘写放大和延迟。

### 8.4 验证方法

```sh
# 1) 全局扫描/回收
grep -E 'pgscan|pgsteal|pswp|workingset|pgmajfault|allocstall' /proc/vmstat

# 2) zram 压缩/占用（字段顺序：orig_data_size compr_data_size mem_used_total
#    mem_limit mem_used_max same_pages pages_compacted huge_pages）
cat /sys/block/zram0/mm_stat

# 3) MGLRU 状态
cat /sys/kernel/mm/lru_gen/enabled
cat /sys/kernel/mm/lru_gen/min_ttl_ms
cat /sys/kernel/debug/lru_gen        # 每 memcg/node 的各代页数、年龄
cat /sys/kernel/debug/lru_gen_full   # 需 CONFIG_LRU_GEN_STATS=y

# 4) 压力
cat /proc/pressure/memory
```

判读要点：

- **MGLRU 下 `pgscan_*` 统计的是 isolated 页数，不是 legacy 的 scanned 页数**（`scan_folios()` 里 `__count_vm_events(PGSCAN_ANON + type, isolated)`），不要直接和旧基线比绝对值，先看趋势和 `pswpout`。
- `workingset_refault_anon/file` 在 5.10 ACK 未打 `40259b07af18` 之前会少计；如果要做 LMKD 相关判断，必须先打这个修复。
- `zram mm_stat` 的第 4 列是 `mem_limit`（0 表示不限），第 3 列 `mem_used_total` 才是真实压缩内存；判断是否接近 zram 上限看 `disksize` 与 `orig_data_size`/压缩率，而不是 `mem_used_total`。
- 验证「更保守/更积极」时，固定同一应用场景（如连续切换 10 个重应用、相机、游戏），比较 `pswpout` 速率、`workingset_refault_*`、`pgmajfault` 和 zram `orig_data_size` 斜率，至少跑 3 轮。

---

## 九、实施建议（如果一定要做）

1. **先做 KMI 可行性验证，不要先写代码**：在构建机上只加 `CONFIG_LRU_GEN=y` 和空的 `lru_gen` 字段（不改逻辑），对比 `Module.symvers`/ABI XML，确认 `contig_page_data` 的 CRC/尺寸变化，以及 `msm_kgsl.ko` 是否加载失败。这一步 1–2 天，能直接判死或放行。
2. **骨架选 ACK `android13-5.10` 的 10 个核心提交 + 9 个修复 + ABI Fixup + 两个 Android swap 补丁**，不要从主线 folio 版重写；先移植到 5.10.245 干净树，跑通启动和 zram，再合入 K60 vendor 树。
3. **保留 5.10 的 `pgdat->lru_lock` 模型**，不要顺手 backport lruvec lock；否则会引入 milxnaq 遇到的 isolate/multi-kswapd 竞态。
4. **默认 `CONFIG_LRU_GEN=y`、`CONFIG_LRU_GEN_ENABLED=n`**，用 `/sys/kernel/mm/lru_gen/enabled` 做 A/B；确认稳定后再改默认 y。
5. **不要关 `CONFIG_MODVERSIONS`**；如果模块重建不可行，优先考虑状态外置的 KMI 保持方案，或直接放弃。
6. **保留 vendor hook 语义**：至少确认 HyperOS 是否依赖 `tune_swappiness/tune_scan_type/inactive_ratio`；如果依赖，需要在 MGLRU 的 `get_swappiness()/get_type_to_scan()` 里补上等价 hook，否则行为会漂移。

---

## 十、未验证项与风险

1. **未编译、未刷机**：所有 KMI/CRC 结论基于 ABI XML、模块 `__versions` 与类型布局推导；没有实际构建后的 CRC 对比。
2. **运行内核 5.10.257 的完整源码不公开**：公开树是 5.10.245 + 未知本地补丁；`PG_oem_reserved`、zstd 可调等级等已证明存在未推送改动，实际结构可能与公开树有偏移。
3. **KMI 影响范围是下界**：只扫描了 `vendor_dlkm` 中导入 `contig_page_data/find_vma/get_task_mm/mmput` 的模块；其他以 `pglist_data/mm_struct/mem_cgroup` 为参数类型的导出符号可能还有更多受影响模块。
4. **KGSL 源码可得性未验证**：公开树没有 `drivers/gpu/msm`；QTI/Xiaomi 是否提供与 ROM 完全匹配的 vendor 源码、能否用 clang 18 + 相同配置重建 `msm_kgsl.ko`，未验证。
5. **LMKD/PSI 行为未实测**：MGLRU 改变 refault 统计和回收节奏，HyperOS 的 LMKD 参数是否适配未知。
6. **zram 实际压缩率/拐点未实测**：4 GB disksize 是脚本推算（RAM 50%，上限 4096 MB），实际 RAM 版本和 `MemTotal` 未在设备上读取；`use_dedup` 在 K60 的 `zram.ko` 中未找到（脚本会跳过）。
7. **5.10 ACK 的已知 bug 是否全部覆盖**：本报告列出的 9 个修复是公开分支可见的；厂商树可能还有未公开修复。
8. **`max_ttl_ms` 的前提不成立**：如果后续有人拿 RFC/厂商补丁的 `max_ttl_ms` 说事，需注意它不是 v6.1–v6.17 的主线接口。

---

## 附录 A：源码与证据清单（本报告使用）

| 内容 | 位置/URL |
|---|---|
| 5.10.245 全树 | `源码/android_gki_kernel_5.10_common-android12-5.10/`（codeload tarball） |
| 主线 v6.1/v6.6/v6.12 | `源码/mainline/v6.*/mm_vmscan.c`、`include_linux_mmzone.h`、`mm_Kconfig`、`Documentation_...multigen_lru.rst` |
| ACK android13-5.10 | `源码/gki-android13-5.10/`（vmscan/mmzone/mm_inline/workingset/pgtable 等） |
| ACK 补丁原文 | `源码/patches/p_*.patch`（GitHub API `application/vnd.github.patch`） |
| 试应用冲突 | `源码/patch-trial/*.rej`（5 个冲突文件的 reject；完整骨架未保留） |
| ABI XML | `android/abi_gki_aarch64.xml:7086`（`contig_page_data` size=5696, crc=0xa714dd23）、`:2716`（`find_vma` crc=0x806ab898） |
| vendor 模块 | `zstd-cl适配分析/解包/vendor_dlkm/vendor_dlkm_a/lib/modules/{zram,zsmalloc,msm_kgsl,msm_sysstats,frpc-adsprpc}.ko` |
| K60 zram 驱动源码 | `sm8750内核优化分析/素材/k60ref/drivers_block_zram_zram_drv.c` |
| 设备启动脚本 | `zstd-cl适配分析/解包/vendor/vendor_a/bin/init.kernel.post_boot.sh` |
| IKCONFIG | `zstd-cl适配分析/解包/boot_Nemo/config_IKCONFIG.txt` |
| 运行内核 ELF | `源码/boot_Nemo.elf`（vmlinux-to-elf 还原，172,356 符号） |

## 附录 B：关键源码行号速查

| 主题 | 文件:行 |
|---|---|
| 主线 6.1 `get_swappiness` | `mm_vmscan.c:3160` |
| 主线 6.1 `should_run_aging` | `mm_vmscan.c:4431` |
| 主线 6.1 `lru_gen_age_node` | `mm_vmscan.c:4527` |
| 主线 6.1 `get_type_to_scan` | `mm_vmscan.c:4909` |
| 主线 6.1 `isolate_folios` | `mm_vmscan.c:4937` |
| 主线 6.1 `evict_folios` | `mm_vmscan.c:4979` |
| 主线 6.1 `should_abort_scan` | `mm_vmscan.c:5110` |
| 主线 6.1 `lru_gen_shrink_lruvec` | `mm_vmscan.c:5163` |
| 主线 6.1 `shrink_lruvec` 接入 | `mm_vmscan.c:5877/5889` |
| 主线 6.1 `kswapd_age_node` | `mm_vmscan.c:6766/6772` |
| 主线 6.12 `lru_gen_shrink_node` | `mm_vmscan.c:4934` |
| 主线 6.12 `get_swappiness` | `mm_vmscan.c:2644` |
| ACK `get_swappiness` | `mm_vmscan.c:2716` |
| ACK `isolate_pages` | `mm_vmscan.c:4483` |
| ACK `evict_pages` | `mm_vmscan.c:4525` |
| ACK `lru_gen_shrink_lruvec` | `mm_vmscan.c:4709` |
| 5.10 target `struct lruvec` | `include/linux/mmzone.h:280` |
| 5.10 target `pgdat->__lruvec` | `include/linux/mmzone.h:826` |
| 5.10 target `mm_struct` | `include/linux/mm_types.h:407` |
| 5.10 target `shrink_page_list` | `mm/vmscan.c:1129` |
| 5.10 target `add_to_swap` | `mm/swap_state.c:217` |
| 5.10 target `swap_writepage` | `mm/page_io.c:199` |
| 5.10 target `bdev_write_page` | `mm/page_io.c:305` |
| 5.10 target `SWP_SYNCHRONOUS_IO` | `mm/swapfile.c:3306` |
| K60 zram `mm_stat` | `drivers_block_zram_zram_drv.c:1077` |
| K60 zram `mem_limit` 检查 | `drivers_block_zram_zram_drv.c:1410` |
| K60 zram `zram_rw_page` | `drivers_block_zram_zram_drv.c:1651` |
| K60 启动脚本 swappiness | `init.kernel.post_boot.sh:134` |
| K60 启动脚本 zram 容量 | `init.kernel.post_boot.sh:46-64` |
