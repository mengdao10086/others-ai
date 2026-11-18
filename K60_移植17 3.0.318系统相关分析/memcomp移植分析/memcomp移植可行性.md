# K60 上移植 memcomp（Linux 内存压缩新后端）的可行性分析

基于 `boot_Nemo.img` md5 `f125f9948087c7bc0fe3e21e91000935`（kernel md5 `3e52a6eb6e3b57d5ae48378483474d1e`，38,623,744 B）。

- 分析日期：2026-11-18
- 目标内核：`D:\下载\Mi\备份\k60\K60_移植17 3.0.318[68F32]\images\boot_Nemo.img`，版本 `5.10.257-android12-9-Kirara-26Y08Alkane-nemo`，aarch64，基于 GKI android12-5.10 的定制内核
- 目标方案：nakixii `memcomp` RFC v1，基线 Linux 6.12.23（16 个补丁，46,995 insertions，134 个文件）
- 方式：只读分析。拉取 memcomp `memcomp-v1-rfc` tag 的全部补丁与白皮书、lore 全线程 24 封邮件、`nakixii/linux` 的 `memcomp/series-v1` 与 `memcomp/android16-6.12` 元数据、Linux 5.10.257 关键源码；对运行镜像做 kallsyms 还原（`vmlinux-to-elf`，172,357 个符号）。未刷机、未写系统分区、未改任何原始镜像
- 一句话结论：**按原样或产品化移植不可行；只有“删功能 + page 化重写”的研究性裁剪路径，约 82–117 人日，且该系列已被作者撤回、收益与 K60 的 zram 现状不匹配。**

---

## 一、结论档位

| 档位 | 判定 | 依据（详见后文） |
|---|---|---|
| 可直接移植 | **否** | 16 个补丁中只有 1 个（02，46 行）接近可原样应用；其余 7 个必须改写、8 个必须删除。5.10.257 没有 `struct folio`、mTHP、MGLRU、exclusive PTE、UFFDIO_MOVE、`swap_iocb`、zeromap。 |
| 需大规模 backport | **是（有条件，偏不可行端）** | 生产代码新增 15,066 行，预计重写 6,300–8,900 行；标准裁剪方案 82–117 人日；必须放弃 UFFDIO_MOVE、mTHP 大 folio span、MGLRU 写回策略。 |
| 不可行 | **作为原样移植/产品化交付：是** | 上游作者 2026-11-17 明确 “I'll drop this series.”；maintainer 认为 46K LOC 收益不成立；K60 的 zram 与 memcomp 设计互斥；无法做成 vendor_dlkm 模块。 |

> 本文的“可移植”只指技术上的裁剪重写，不指原系列可直接 `git am`。按原样移植的结论是明确的“不可行”。**主档位是“不可行”；“需大规模 backport”只是理论上的裁剪重写选项，不构成可直接移植或产品化可行的结论。**

---

## 二、上游状态：系列已撤回，不能作为可维护路径

### 2.1 lore 线程（24 封，已逐封阅读）

素材：`...\memcomp移植分析\源码\lore\messages\00.txt` ～ `23.txt`。00 为 cover，01–16 为补丁正文，17–23 为回复。

| 编号 | 发件人 | 时间（UTC） | 要点 | 证据 |
|---|---|---|---|---|
| 00 | nakixii | 2026-11-16 11:03 | RFC cover：46,825 insertions、134 files；明确 “proof of concept, not meant for merging”；基线 6.12.23，未移植 swap-table/zpool | `messages/00.txt` |
| 17 | Mike Rapoport | 2026-11-16 11:14 | “This seems to big of a change and the wall of text in your ‘results’ section does not explain clearly why would we want to bother reading this.” | `messages/17.txt:102-103` |
| 18 | Nhat Pham | 2026-11-16 14:13 | 只问 “What's the motivation of this line of work?” | `messages/18.txt` |
| 19 | nakixii | 2026-11-17 16:07 | 承认大部分已被 zswap 与 Nhat 的 virtual swap 覆盖，“doesn't justify a new subsystem of this size”；只保留 slot packing 等后端机制 | `messages/19.txt:11-15` |
| 20 | nakixii | 2026-11-17 16:10 | 动机是 Darwin memory compressor；承认 vswap 已覆盖核心；问 slot packing 放 vswap 还是 zswap writeback | `messages/20.txt` |
| 21 | Kairui Song | 2026-11-17 16:28 | 全面否定：LLM 生成 46K LOC 不可 review、基线太老、缺少 sustained pressure 负载；列出主线已删 zpool、swap table/cluster allocator 去掉 Xarray 层；“So in mainline, the win you measured is no longer there.”；称其为 “poorman's reimplementation of swap”，OOM/cgroup/统计缺失；只认可 patch 1 | `messages/21.txt:10-68` |
| 22 | nakixii | 2026-11-17 19:10 | “Yeah, that was a mistake.”；“I'll drop this series.”；同意 “you didn't bypass swap, you just re-invented it”；确认 patch 1 单独重发 | `messages/22.txt:11-18` |
| 23 | Nhat Pham | 2026-11-17 22:57 | 明确 “compressed writeback would be a good thing to explore”；给出 slot-packing 构想；指出同步机制是难点（不能再用 swap cache + folio lock，需 backend lock 或 zsmalloc 内部锁） | `messages/23.txt:28-66` |

### 2.2 对本任务的含义

1. **memcomp 本身没有后续版本**。作者已撤回，唯一 salvage 是 patch 1（UFFDIO_MOVE 排他性检查），已拆成单独补丁重发（`https://lore.kernel.org/all/20261117191853.1314834-1-nakixii@gmail.com/`）。
2. **maintainer 的核心反对不是“代码写错”，而是“问题已被 zswap/vswap/swap table 覆盖，新增子系统不成立”**。即使把 46K LOC 成功回移到 5.10，也得不到上游维护；对一台长期使用的手机内核，这是额外的维护风险。
3. **作者自己不做手机评测**（白皮书 §3.9：LMKD、应用行为、热/频率不可控，手机数据无法归因）。因此不存在可引用的 K60 或任何手机实测。

---

## 三、memcomp 改了什么

### 3.1 16 个补丁与移植处置

统计自 `patches/v1/` 的 `diff --git` 与新增行；生产/测试/文档分类见 §3.2。

| # | 主题 | 主要文件 | 生产新增行 | 5.10 处置 |
|---|---|---|---:|---|
| 01 | UFFDIO_MOVE 排他性检查 | `mm/userfaultfd.c` | 15 | **删除**：5.10 没有 UFFDIO_MOVE（6.8 才有） |
| 02 | 为内存压缩页增加 swap entry 类型 | `include/linux/swap.h`、`swapops.h`、`memcomp.h` | 46 | **接近原样**：改 `MAX_SWAPFILES` 公式即可 |
| 03 | 匿名页回收压缩（核心） | `mm/memcomp.c`、`mm/memcomp/*.h`、vmscan/memory/rmap/swapfile 等 | 8,705 | **XL 重写**：folio→page、mTHP 删除、exclusive 语义重做 |
| 04 | UFFDIO_MOVE 移动 memcomp entry | `mm/userfaultfd.c` | 77 | **删除**：同 01 |
| 05 | 压缩页计入源 memcg | `mm/memcomp.c`、`storage.h` | 38 | **改写**：5.10 无 `charge_memcg`/`mem_cgroup_swapin_charge_folio` |
| 06 | shmem/tmpfs 页 | `mm/shmem.c`、`cache_*.h` | 595 | **重写**：5.10 shmem 全 page 版 |
| 07 | 冷页写回 swap | `writeback*.h`、`swapfile.c`、`vmscan.c` | 2,942 | **重写**：无 MGLRU、无 `swap_iocb`、无 zeromap |
| 08 | 前台批量异步压缩 | `anon_store.h`、`vmscan.c` | 727 | **部分保留**：acomp 可用；mTHP batch 删除 |
| 09 | 批量 unmap 大 folio | `memcomp_rmap.h`、`rmap.c` | 151 | **删除**：依赖 mTHP/批量 PTE helper |
| 10 | 恢复大 folio 后排队 split | `fault.h` | 4 | **删除**：依赖 mTHP deferred split |
| 11 | 用户驱逐/refault 记账 | `workingset*.h`、memcontrol/workingset/shmem 等 | 915 | **改写**：page 签名 + 5.10 memcg charge |
| 12 | 精确 token 驻留统计 | `mincore.h`、`mincore.c`、`swap_state.c` | 198 | **改写**：5.10 用 `find_get_incore_page` |
| 13 | KUnit 测试 | `mm/memcomp/tests/*` 等 78 文件 | 653（生产钩子）+ 30,215（测试） | **删除/延后**：5.10 无 `KUNIT_STATIC_STUB_REDIRECT` |
| 14 | selftests/mm 测试 | `tools/testing/selftests/mm/*` | 963（测试） | **删除/延后** |
| 15 | 设计文档 | `Documentation/mm/memcomp.rst` | 217（文档） | **删除/延后** |
| 16 | 管理指南 | `Documentation/admin-guide/mm/*`、ABI | 515（文档） | **删除/延后** |

汇总：**1 个接近原样、7 个必须改写、8 个必须删除**。其中 patch 13 的 653 行“生产钩子”分散在生产头文件里，删除测试时要一并清理。

### 3.2 改动面统计（按补丁新增行）

| 类别 | 新增行 | 文件数 | 说明 |
|---|---:|---:|---|
| 既有核心文件 | 1,841 | 23 | 含 `mm/Kconfig`、`mm/Makefile` |
| 新增生产文件 | 13,225 | 38 | `mm/memcomp.c`、`include/linux/memcomp.h`、`mm/memcomp/*.h`、`mm/memcomp_rmap.h` |
| KUnit 测试 | 30,215 | 62 | `mm/memcomp/tests/*` |
| 文档/selftest | 1,714 | 11 | Documentation、MAINTAINERS、tools/testing |
| **合计** | **46,995** | **134** | 与 cover letter 的 46,825 insertions 差异来自统计口径/版本 |

生产可移植面 = 1,841 + 13,225 = **15,066 行**。测试与文档不是移植目标，但 patch 13 嵌入生产代码的测试钩子需要清理。

### 3.3 核心设计（只列与移植相关的部分）

- **Token/PTE 编码**：回收时把匿名页 PTE 替换成 `SWP_MEMCOMP` 类型的 swap entry；token 为 32 位偏移，指向 16 字节 slot（payload 字、引用计数、长度、状态/标志）。slot 按 512 个一簇、8 段、每段 64 槽；通过 XArray 从 token 查 cluster/segment/slot。
- **存储**：payload 用内核 `crypto_alloc_comp()` + zsmalloc 存储；同值页不分配 zsmalloc 对象；全零页走独立 zero token 域，不占 slot。
- **引用**：owner / lookup / resident 三类引用；store 失败要能回滚 PTE 与 rmap。
- **回收接入**：`shrink_folio_list()` 在 unmap 前 reserve token，unmap 后压缩并发布；失败回退普通 swap。
- **shmem**：`shmem_writepage()` 把 page-cache 页换成 token shadow；`shmem_swapin_folio()` 从 token 恢复。
- **swap 回写**：冷 payload 从 RAM 移到真实 swap slot；支持 raw/packed 两种；swapoff 把 payload 收回 pool。
- **memcg**：压缩内存记到源 folio 的 memcg ID；需要 pin 住 memcg identity。
- **workingset/mincore/smaps/HMM/madvise/migrate**：为 token 增加专门分支。

这些设计本身与 5.10 的 zram 是**替代关系**，不是叠加关系（`CONFIG_ZRAM=n`、`!ZSWAP`，见 `README.md:64-66`、`Documentation/admin-guide/mm/memcomp.rst`）。

### 3.4 按子系统的函数/结构清单（任务点名的覆盖面）

| 子系统 | memcomp 触及的关键函数/结构 | 5.10 对应形态 | 首版 |
|---|---|---|---|
| vmscan/回收 | `shrink_folio_list()`、`__remove_mapping()`、`scan_control`、`folio_batch`、`free_unref_folios()`、`mem_cgroup_uncharge_folios()` | `shrink_page_list()`、`pagevec`、`free_unref_page_list()`、`mem_cgroup_uncharge_list()` | folio 5.16；batch 5.17；uncharge_folios 6.12 |
| fault/页表 | `copy_nonpresent_pte()`、`zap_pte_range()`、`do_swap_page()`、`pte_swp_exclusive()`、`pte_swp_clear_exclusive()`、`pte_none_mostly()`、`set_ptes()`、`pte_offset_map_nolock()` | 同名 page 版；无 exclusive/`set_ptes`/`pte_offset_map_nolock` | exclusive/`pte_none_mostly` 5.19；`set_ptes`/`pte_offset_map_nolock` 6.x |
| rmap | `try_to_unmap_one()`、`folio_try_share_anon_rmap_pte()`、`PageAnonExclusive`、`folio_remove_rmap_ptes()` | `try_to_unmap_one(struct page*)`；`do_page_add_anon_rmap(..., int exclusive)` | folio rmap 5.16–6.12；`folio_remove_rmap_ptes` 6.12 |
| folio | `struct folio`、`folio->swap`、`folio_test_large`、`folio_nr_pages`、`folio_alloc()`、`folio_maybe_dma_pinned()` | 无 `struct folio`；`struct page` + `compound_head`；swap entry 在 `page->private` | struct folio 5.16；`folio->swap` 6.5/6.6 |
| vmscan 策略/MGLRU | `lru_gen_enabled()`、`lru_gen_shrink_node()`、`lru_gen_eviction()`、`sc->proactive` | 无 MGLRU；经典 LRU；无 `sc->proactive` | 6.1 |
| shmem | `shmem_writepage()`、`shmem_swapin_folio()`、`shmem_add_to_page_cache()`、`shmem_inode_acct_blocks()`、`shmem_update_stats()` | `shmem_writepage(page)`、`shmem_swapin_page()`、`shmem_add_to_page_cache(page,...)`、`shmem_inode_acct_block()` | folio 5.16；`shmem_swapin_folio` 5.19 |
| swap | `struct swap_info_struct`、`swap_map`、`swap_free_nr()`、`free_swap_and_cache_nr()`、`try_to_unuse()`、`swap_read_folio()`、`struct swap_iocb`、zeromap | `swap_free()`、`free_swap_and_cache()`、`try_to_unuse(type,frontswap,force)`、`swap_readpage(page,bool)`；无 swap_iocb/zeromap | swap_iocb 5.19；swap_read_folio/zeromap 6.12 |
| swap cache | `filemap_get_incore_folio()`、`radix_to_swp_entry()`/`swp_to_radix_entry()` | `find_get_incore_page()`；XArray 容器相同 | folio 版 6.6 |
| memcg | `mem_cgroup_id`、`mem_cgroup_swapin_charge_folio()`、`mem_cgroup_uncharge_folios()`、`charge_memcg()`、`get_mem_cgroup_from_objcg()` | `mem_cgroup_id`/`mem_cgroup_from_id()` 有；`mem_cgroup_charge(page)`、`mem_cgroup_uncharge_list()` | swapin_charge 6.1；uncharge_folios 6.12 |
| THP/mTHP | `folio_test_partially_mapped()`、`deferred_split_folio(folio,bool)`、`mod_mthp_stat()`、`MTHP_STAT_*`、`split_folio_to_list()` | PMD THP 的 `split_huge_page_to_list(page,list)`、`deferred_split_huge_page(page)` | mTHP 6.7；partially_mapped/mod_mthp 6.12 |
| XArray | `xa_load()`、`xa_store()`、`xa_erase()`、`xa_reserve_irq()`、`xa_is_internal()` | 5.10 已有 XArray | 4.20 |
| maple tree / VMA | `vma_lookup()`、`vma_start_read()`、`vma_start_write()`、`FAULT_FLAG_VMA_LOCK` | rbtree + `find_vma()`；`mmap_read_lock()` | vma_lookup 5.15；per-VMA 锁 ≥6.6（采样） |
| userfaultfd | `UFFDIO_MOVE`、`move_pages_pte()`、`vm_normal_folio()` | 无 UFFDIO_MOVE；`vm_normal_page()` | 6.8（采样 v6.12） |
| HMM | `hmm_vma_handle_pte()` | 同名，5.10 有 | 5.10 已有 |
| mincore/smaps | `filemap_get_incore_folio()`、`mincore_page()`、`smaps_pte_entry()` | `find_get_incore_page()`、page 版 smaps | folio 6.6 |
| migrate/madvise/swapoff | `__migrate_folio()`、`migrate_page`、`madvise_free_pte_range()`、`try_to_unuse()`、`memcomp_swapoff()` | `migrate_page()`、逐 PTE madvise、`try_to_unuse()` | page 版 5.10 |
| zsmalloc | `zs_create_pool/zs_malloc/zs_free/zs_map_object/zs_unmap_object/zs_huge_class_size/zs_get_total_pages/zs_compact` | 同名同签名 | 5.10 已有 |
| crypto | `crypto_alloc_comp()`、`crypto_comp_compress/decompress()`、`crypto_alloc_acomp()`、`acomp_request_*` | 同名 API | 5.10 已有 |
| 哈希 | `xxh64()` | `include/linux/xxhash.h:108` | 5.10 已有 |

---

## 四、5.10.257 依赖比对

### 4.1 关键基础设施矩阵

“首次引入”用采样版本验证：v5.10 / v5.15 / v5.16 / v5.17 / v5.18 / v5.19 / v6.1 / v6.6 / v6.12（每版 29 个 mm/header 文件，见 `源码\kernel51\versions\`）。采样只保证“在该版本已存在”，精确 minor 可能更早；已知更精确的（如 UFFDIO_MOVE 6.8、mTHP 统计 6.7）在备注中标出。

| 能力/API | memcomp 用法 | 5.10.257 现状与证据 | 首次引入 |
|---|---|---|---|
| `struct folio` 与 folio API | 40 个 folio API、157 次调用；15 处 `folio->swap` | **ABSENT**：`include/linux/mm_types.h`、`include/linux/mm.h` 中 `struct folio`/`folio_` 命中 0（设备 5.10.245 源码同样为 0）；swap entry 存在 `page->private`（`mm/swap_state.c:159,274`） | 5.16 |
| `folio_test_large`/`folio_nr_pages`/`folio_order`/`folio_size` | 大 folio 判定/大小 | **ABSENT**；5.10 用 `PageTransCompound`、`compound_order`、`thp_size` | 5.16 |
| `folio_batch` | vmscan/异步 batch | **ABSENT**；5.10 用 `struct pagevec` | 5.17 |
| `folio_maybe_dma_pinned` | 回收前 pin 检查 | **ABSENT**；5.10 有 `page_maybe_dma_pinned()`（`include/linux/mm.h:1274`） | 5.18 |
| `PageAnonExclusive` / `pte_swp_exclusive` / `pte_none_mostly` | COW/fork/PTE 独占、mincore | **ABSENT**：`include/linux/page-flags.h`、`include/linux/swapops.h` 无对应符号；5.10 只有 `do_page_add_anon_rmap(..., int exclusive)`（`mm/rmap.c:1111`） | 5.19 |
| `struct swap_iocb` / `swap_read_folio()` | 批量 swap I/O | **ABSENT**：5.10 只有 `swap_readpage(page, bool)`（`mm/page_io.c:324`）、`swap_writepage(page,wbc)`（`:198`） | 5.19 / 6.12 |
| `zswap_load()` / zeromap / `swap_read_folio_zeromap()` | page_io 公共读路径 | **ABSENT**：5.10 page_io 无 zeromap、无 `zswap_load`；零页走 frontswap/swap cache | 6.6 / 6.12 |
| MGLRU（`lru_gen_enabled()` 等） | patch 7/8 的写回触发条件 | **ABSENT**：`mm/vmscan.c`、运行镜像符号均为 0 | 6.1 |
| mTHP（`folio_test_partially_mapped`、`mod_mthp_stat`、`MTHP_STAT_*`、`split_folio_to_list`、`deferred_split_folio`） | patch 9/10 大 folio span | **ABSENT**：5.10 只有 PMD THP 的 `split_huge_page_to_list(page,list)`（`mm/huge_memory.c:2649`）、`deferred_split_huge_page(page)`（`:2785`） | 6.6–6.12（mTHP 6.7） |
| per-VMA 锁（`vma_start_read`、`FAULT_FLAG_VMA_LOCK`、`vma_start_write`） | fault/回收并发 | **ABSENT**：5.10 只有 `mmap_read_lock`；`vma_lookup` 也直到 5.15 才有（5.10 用 `find_vma`） | ≥6.6（采样） |
| UFFDIO_MOVE | patch 1/4 | **ABSENT**：5.10 `mm/userfaultfd.c` 无 `move_pages_pte`/`UFFDIO_MOVE`；`include/uapi/linux/userfaultfd.h` 无该 ioctl | 6.8（采样 v6.12） |
| `mem_cgroup_swapin_charge_folio()` / `mem_cgroup_uncharge_folios()` | 源 memcg 计费 | **ABSENT**：5.10 是 `mem_cgroup_charge(page,mm,gfp)`（`mm/memcontrol.c:6803`）、`mem_cgroup_uncharge_list()`（`:7009`） | 6.1 / 6.12 |
| `mem_cgroup_charge(folio)` | 压缩页计费 | 5.10 是 page 版（`:6803`） | 5.16 |
| `workingset_eviction(folio)` / `workingset_refault(folio)` | 驱逐/refault | 5.10 是 page 版（`mm/workingset.c:253,282`） | 5.18 / 5.16 |
| `folio->swap` | 不可压缩标记/reserved token | **ABSENT**：5.10 无 `struct folio`；匿名页 swap entry 在 `page->private`（`mm/swap_state.c:159,274`） | 6.5/6.6（v6.1 无、v6.6 有） |
| `kmap_local_folio()` | 多页 folio 映射 | **ABSENT**：5.10 只有 `kmap_atomic`（`include/linux/highmem.h:92`） | 6.1 |
| `shrinker_alloc()` | 元数据 shrinker | **ABSENT**：5.10 是 `register_shrinker()`（`include/linux/shrinker.h:92`） | ≥6.6（采样） |
| `set_ptes()` / `get_and_clear_full_ptes()` | 批量 PTE | **ABSENT**：5.10 只有 `set_pte_at`、逐 PTE 循环 | 6.x |
| `vma_alloc_folio()` / `vma_thp_gfp_mask()` | fault 分配 | **ABSENT**：5.10 用 `alloc_page_vma` | 6.x |
| `zs_*`（zsmalloc） | payload 分配/映射 | **兼容**：`include/linux/zsmalloc.h` 与 6.12 使用面一致（`zs_create_pool`、`zs_malloc`、`zs_free`、`zs_map_object`、`zs_unmap_object`、`zs_huge_class_size`、`zs_get_total_pages`、`zs_compact`） | 5.10 已有 |
| `crypto_alloc_comp()` / `crypto_comp_*` / acomp | 同步/异步压缩 | **兼容**：`include/linux/crypto.h:913` 起；`crypto_alloc_acomp`（`include/crypto/acompress.h:105`）、`crypto_register_acomp`（`crypto/acompress.c:150`） | 5.10 已有 |
| XArray | token/cluster 索引 | **兼容**：`xa_*`、`DEFINE_XARRAY_FLAGS`、`xa_is_internal` 均在 5.10 | 5.10 已有 |
| `xxh64()` | 不可压缩内容哈希 | **兼容**：`include/linux/xxhash.h:108` | 5.10 已有 |
| `mem_cgroup_id` / `mem_cgroup_from_id()` | 源 memcg identity | **兼容**：`struct mem_cgroup_id { int id; refcount_t ref; }`（`include/linux/memcontrol.h:61-64`）、`mem_cgroup_from_id()`（`:556`）、`mem_cgroup_id_put_many()`（`mm/memcontrol.c:5198`） | 5.10 已有 |

补充三项任务点名的结构：

- **maple tree**：5.10 的 VMA 仍是 rbtree（`find_vma()`，`include/linux/mm.h:2682`），maple tree 到 6.1 才引入；`vma_lookup()` 直到 5.15 才有。memcomp 不直接用 maple tree（token 索引用 XArray），但它用的 `vma_lookup()`、`vma_start_read()`/`vma_start_write()` 属于 6.x VMA 基础设施；`mmap_read_lock()` 在 5.10 已存在。
- **swap table / swap_ops**：5.10 没有 6.x 的 swap table/`swap_ops` 抽象，仍是 `struct swap_info_struct` + `swap_map` + `cluster_info`（`include/linux/swap.h:240-294`）；memcomp 直接使用 `swap_info_struct`/`swap_map`/`swap_range_free()`，5.10 形态相近。但 memcomp 基线 6.12.23 之后主线已继续改 swap table（作者在 cover 中也承认“未移植 swap-table 和 zpool 变化”），未来 rebase 仍需再适配。
- **swap cache 容器**：5.10 与 6.12 都用 XArray 存 swap cache（`mm/swap_state.c` 的 `swp_to_radix_entry()`/`radix_to_swp_entry()`），这部分兼容；差异在 API 名字（`find_get_incore_page()` vs `filemap_get_incore_folio()`）和 page/folio 返回类型。

### 4.2 逐文件比对（23 个既有文件）

“memcomp 用法”指补丁在 6.12 上的挂接点；“5.10 现状”给 `文件:行` 或 ABSENT；“动作”是裁剪移植所需的最小改动。

| 文件 | memcomp 用法/依赖 | 5.10.257 现状与证据 | 移植动作 | 难度 |
|---|---|---|---|---|
| `mm/vmscan.c` | 改 `shrink_folio_list()`、`__remove_mapping()`；用 `folio_batch`、`can_split_folio`、`split_folio_to_list`、`lru_gen_enabled()`、`gfp_has_io_fs()`、`root_reclaim()`、`sc->proactive`、`workingset_eviction()`、`mem_cgroup_swapout()`、`free_unref_folios()`、`mem_cgroup_uncharge_folios()` | 5.10 是 `shrink_page_list()`（`:1082`）；`__remove_mapping()` 是 `static`（`:864`）；`workingset_eviction(page)`（`mm/workingset.c:253`）；`mem_cgroup_swapout(page)`（`mm/memcontrol.c:7231`）；无 `lru_gen`/`folio_batch`/`proactive`/`gfp_has_io_fs`/`root_reclaim` | page 化；MGLRU 写回改为经典 LRU + kswapd 低/最低水位；删除 mTHP 分支；异步 batch 保留但单页化 | L/XL |
| `mm/memory.c` | `copy_nonpresent_pte()` 加 memcomp entry；`zap_pte_range()` 批量 invalidate；`do_swap_page()` 加 `memcomp_load()`；VMA-lock 重试；`free_swap_and_cache_nr()` | `copy_nonpresent_pte()` `:698`；`zap_pte_range()` `:1229`；`do_swap_page()` `:3354`；无 `pte_swp_exclusive`；无 `free_swap_and_cache_nr`（只有 `free_swap_and_cache`，`mm/swapfile.c:1797`）；无 VMA lock | 去掉 VMA-lock；`_nr` 改为逐 PTE 循环；exclusive 用 slot 标志/mapcount 模拟 | L |
| `mm/rmap.c` | `try_to_unmap_one()` 里 `folio_memcomp_reserved()`、`memcomp_entry_get()`、`memcomp_invalidate()`；`folio_try_share_anon_rmap_pte()`；patch 9 批量 unmap | `try_to_unmap_one(struct page*)` `:1373`；无 `page_swap_entry`（用 `page->private`）；无 `PageAnonExclusive`；无 `folio_try_share_anon_rmap_pte`；无批量 helper | page 化；token 存 `page->private`；独占信息放 slot 标志；删除批量 unmap | L |
| `mm/shmem.c` | `shmem_writepage()` 直接 store cache；`shmem_swapin_folio()` 从 token 恢复；`shmem_add_to_page_cache(folio,...)`、`shmem_alloc_folio()`、`shmem_inode_acct_blocks()`、`shmem_update_stats()` | 5.10 是 `shmem_writepage(page)` `:1364`、`shmem_swapin_page()` `:1698`、`shmem_add_to_page_cache(page,mapping,index,expected,gfp,charge_mm)` `:672`、`shmem_inode_acct_block()` 返回 bool `:216`；无 `shmem_update_stats` | 整段 page 化；保留 vendor hook `trace_android_vh_shmem_alloc_page()`（设备源码 `:1581`）；`acct_block` 布尔语义别写反 | L |
| `mm/swapfile.c` | `swap_free_nr()`/`free_swap_and_cache_nr()` 拦截 memcomp；`try_to_unuse()` 前调 `memcomp_swapoff()`；`swap_range_free()` 清 transport bitmap；`swapon/swapoff` 分配/释放 bitmap | 5.10 是 `swap_free()` `:1378`、`free_swap_and_cache()` `:1797`；`try_to_unuse(type, frontswap, force)` `:2185`；`swap_range_free()` `:710`；`swap_info_struct` `include/linux/swap.h:240-294` 无 zeromap/memcomp_transport；无 `_nr` 版本 | 在 `swap_free`/`free_swap_and_cache` 开头加分支；`try_to_unuse` 改 3 参数；bitmap 挂 `si->memcomp_transport` | M |
| `mm/swap_state.c` | `filemap_get_incore_folio()` 遇 memcomp 返回 `-EEXIST` | 5.10 是 `find_get_incore_page()` `:428`；调用方（`mm/mincore.c:62`、`mm/memcontrol.c`）不检查 `IS_ERR` | 不能在 `find_get_incore_page` 直接返回 `ERR_PTR`；在 mincore 侧先 `xa_load()` 探测 | S/M |
| `mm/page_io.c` | `swap_read_folio_memcomp()`；`swap_read_folio_common()`；`swap_read_folio_zeromap()`、`zswap_load()`、`swap_iocb` | `swap_writepage(page,wbc)` `:198`；`swap_readpage(page,bool)` `:324`；无 `swap_iocb`/zeromap/`zswap_load` | 写 `swap_readpage_memcomp(page, synchronous)`；删除 zeromap/zswap 分支；逐页 `__swap_writepage(page,wbc,end_swap_bio_write)` | L |
| `mm/workingset.c` | 拆出 `workingset_eviction_common()`；新增 `workingset_memcomp_eviction()`；`lru_gen_eviction()` | `workingset_eviction(page,memcg)` `:253`；`workingset_refault(page,shadow)` `:282`；无 MGLRU | 抽 page 版 common；`workingset_memcomp_eviction(page,memcg)` | M |
| `mm/memcontrol.c` | `mem_cgroup_memcomp_id_get_checked()` 用 `folio_memcg()`；`mem_cgroup_memcomp_charge()` 用 `charge_memcg()`、`mem_cgroup_from_id()`、`css_tryget_online()` | `mem_cgroup_charge(page)` `:6803`；`mem_cgroup_swapout(page)` `:7231`；`mem_cgroup_id_put_many()` `:5198`；无 `charge_memcg`/`mem_cgroup_swapin_charge_folio`/`mem_cgroup_uncharge_folios` | 用 5.10 `try_charge()/commit_charge()` 重建 charge helper；`folio_memcg`→`page_memcg`；`get_mem_cgroup_from_objcg`→`obj_cgroup_memcg`+`css_tryget_online` | M |
| `mm/huge_memory.c` | patch 9/10：`split_huge_page_to_list_to_order()`、`deferred_split_folio(folio,bool)`、`folio_test_partially_mapped()`、`mod_mthp_stat()`；split 拒绝 | 5.10 是 `split_huge_page_to_list(page,list)` `:2649`、`can_split_huge_page(page,&pins)` `:2616`、`deferred_split_huge_page(page)` `:2785`；无 mTHP 统计/partially_mapped | 删除 patch 9/10；若保留大 folio，需自行维护 partially-mapped（XL） | M/XL |
| `mm/migrate.c` | `__migrate_folio()` 中调 `memcomp_migrate_folio(dst,src)`/rollback；`folio_expected_refs()` | 5.10 是 `migrate_page()` `:703`、`migrate_page_move_mapping()` `:403`；`migrate_page_states()`（`:612`）会清 `page->private`（`:657-658`） | 挂到 `migrate_page()`，在 `migrate_page_states()` 清 private 之前搬运 token/mark | M |
| `mm/madvise.c` | `madvise_free_pte_range()` 加 memcomp branch；`memcomp_pte_batch()`、`clear_not_present_full_ptes()` | 5.10 `madvise_free_pte_range()` `:571`；无批量 helper | 逐 PTE：`nr_swap--`、`memcomp_invalidate()`、`pte_clear_not_present_full()` | S |
| `mm/mincore.c` | `mincore_memcomp_page()`/`mincore_memcomp_pte()`；`filemap_get_incore_folio()`、`pte_none_mostly()` | 5.10 `mincore_page()` `:51`、`find_get_incore_page()` `:62`；无 `pte_none_mostly` | page 化；先探测 memcomp shadow；按 PTE 锁重试 | M |
| `mm/userfaultfd.c` | patch 1/4：`UFFDIO_MOVE`、`move_pages_pte()`、`vm_normal_folio()`、`PageAnonExclusive` | 5.10 无 `move_pages_pte`/`UFFDIO_MOVE`；`vm_normal_page()` `mm/memory.c:594` | 整体删除 patch 1/4；如业务需要，需单独回移 6.8 UFFD move（XL） | S/XL |
| `mm/hmm.c` | `hmm_vma_handle_pte()` 遇 memcomp 走 fault | `is_migration_entry()` `:275` | 加 3 行 `is_memcomp_entry()` 分支 | S |
| `fs/proc/task_mmu.c` | `smaps_pte_entry()` 统计 memcomp 的 swap/swap_pss/swap_shared | `smaps_pte_entry()` `:499` | 在 swap 分支前加 memcomp 统计；PSS 算法照抄 | S |
| `include/linux/swap.h` | `SWP_MEMCOMP`/`SWP_MEMCOMP_NUM`；`MAX_SWAPFILES` 减去它；`struct swap_info_struct` 加 `memcomp_transport`；`workingset_memcomp_eviction()` | 5.10 `MAX_SWAPFILES` 公式 `:94-96` 无 `SWP_PTE_MARKER_NUM`；`swap_info_struct` `:240-294` 无 zeromap/memcomp_transport；无 `page_swap_entry` | 改公式；加字段/helper；`page_swap_entry` 本地实现为 `{.val=page_private(page)}` | M |
| `include/linux/swapops.h` | `is_memcomp_entry()`/`make_memcomp_entry()` | 5.10 `swp_type/swp_offset/swp_entry/non_swap_entry` 齐全（`:51/60/370`） | 直接加 type 判断与构造宏 | S |
| `include/linux/memcontrol.h` | `mem_cgroup_memcomp_*` 声明；`mem_cgroup_swapin_charge_folio()` | 5.10 `mem_cgroup_id` `:61-64`、`mem_cgroup_from_id()` `:556`；`mem_cgroup_charge(page)` `:445` | 加声明；参数 folio→page | S |
| `mm/internal.h` | `folio->swap` 标记、`folio_size()`、`kmap_local_folio()`、`deferred_split_folio_remapped()` | 5.10 无 folio；无 `kmap_local_folio`；无 `deferred_split_folio_remapped` | 标记改 `page->private`；删除 mTHP remap 逻辑 | M |
| `mm/swap.h` | `swap_read_folio_memcomp()` 声明 | 5.10 无 `swap_read_folio`/`swap_iocb` | 改为 `swap_readpage_memcomp(page,bool)` | S |
| `mm/Kconfig` | 新增 `MEMCOMP` bool，`depends on MMU && 64BIT && CRYPTO && SWAP && ZRAM=n && !ZSWAP`，`select ZSMALLOC/CRYPTO_ACOMP/XXHASH` | 5.10 有 `ZSMALLOC` tristate（`mm/Kconfig:699`）、压缩 crypto、`XXHASH`；设备 IKCONFIG 中 `ZSMALLOC/ZRAM/ZSWAP/ZPOOL` 均未内建 | 依赖可满足，但 `select ZSMALLOC` 会与 vendor `zsmalloc.ko` 冲突（§6.2） | S |
| `mm/Makefile` | `obj-$(CONFIG_MEMCOMP) += memcomp.o` | 5.10 可直接加 | 加一行 | S |

> 覆盖面说明：上表是 23 个既有文件的逐项比对；38 个新增生产文件的完整清单见附录 A.2，其 API 使用面见 §4.3；62 个 KUnit 测试与 11 个文档/selftest 文件见附录 A.3/A.4，它们不构成新的内核 API 依赖，但 patch 13 嵌在生产头文件里的测试钩子需要在裁剪时清理。

### 4.3 新文件 API 使用面

生产新文件（38 个，13,225 行）的调用统计（去注释、按 `name(` 计）：

| 类别 | 调用点/去重符号 | 结论 |
|---|---:|---|
| `memcomp_*` | 878 / 421 | memcomp 自定义 |
| `mc16_*` | 711 / 243 | memcomp 自定义（slot/record/FIFO/owner/format 内部） |
| `folio_*` / `page_swap_entry` | 170 / 46 | 内核 API 157 次/40 个；自定义 folio 12 次/5 个 |
| `swp_*` / `swap_*` | 40 / 13 | 2 个自定义（`swap_memcomp_transport_*`、`swap_read_folio_memcomp`） |
| memcg | 16 / 13 | ID/ref 基础 5.10 有；charge 路径要重建 |
| `zs_*` | 20 / 9 | **5.10 兼容** |
| crypto/acomp | 22 / 16 | **5.10 兼容** |
| XArray | 42 / 14 | **5.10 兼容** |
| PTE helper | 71 / 23 | 大部分 5.10 有；`pte_swp_exclusive`、`set_ptes`、`pte_advance_pfn` 等缺失 |
| mTHP | 5 / 4 | 5.10 无 |

最常用的 folio API（去重，调用点）：`folio_nr_pages` 19、`folio_test_locked` 17、`folio_put` 15、`folio_unlock` 11、`folio_test_large` 8、`folio_page` 8、`folio_mapped` 7、`folio_test_anon` 6、`folio_maybe_dma_pinned` 6、`folio_mapping` 5。完整清单见 `源码\extracted\mm__memcomp*.diff`（`folio_*`/`page_*` 调用点）与 §4.1 的分类。

结论：**memcomp 的存储层（zsmalloc/crypto/XArray/xxhash）在 5.10 基本可复用；真正的工作量在 folio/page 层、PTE/rmap 独占语义、shmem 与 swap I/O。**

### 4.4 运行镜像佐证

方法：`vmlinux-to-elf` 从 raw `kernel` 还原 `boot_Nemo.elf`，pyelftools 读 `.symtab`（172,357 条，唯一 172,186）。正对照证明检索有效。

| 检索词 | 命中 | 说明 |
|---|---:|---|
| `folio`（大小写不敏感） | 0 | 运行内核无 folio 层 |
| `lru_gen` / `lrugen` | 0 / 0 | 无 MGLRU |
| `mthp` | 0 | 无 mTHP |
| `zeromap` | 0 | `swap_info_struct` 无 zeromap |
| `PageAnonExclusive` / `anon_exclusive` | 0 / 0 | 无 exclusive PTE 基础设施 |
| `pte_swp_exclusive` / `swp_exclusive` | 0 / 0 | 同上 |
| `swap_iocb` | 0 | 无批量 swap I/O |
| `swap_read_folio` | 0 | 无 folio 读路径 |
| `deferred_split_folio` | 0 | 只有 page 版 |
| `deferred_split_huge_page` | 1 | 正对照：`mm/huge_memory.c:2785` |
| `swap_readpage` | 1 | 正对照：`mm/page_io.c:324` |
| `swap_writepage` | 4 | 正对照 |
| `split_huge_page` | 11 | 正对照（含 `split_huge_page_to_list`、`can_split_huge_page`） |
| `memcomp` / `zsmalloc` / `zs_malloc` | 0 / 0 / 0 | 内核无 memcomp，也无内置 zsmalloc（与 IKCONFIG `# CONFIG_ZSMALLOC is not set` 吻合） |

结论：运行镜像确实是彻底的 5.10 page 基内核；0 命中不是脚本失效（正对照均命中）。

### 4.5 哪些部分实际可复用

| 模块 | 可复用性 | 原因 |
|---|---|---|
| zsmalloc 分配/映射 | 高 | 5.10 的 `zs_*` 签名与 memcomp 使用面一致 |
| crypto comp/acomp、xxhash | 高 | 5.10 已有同步 comp 与 acomp API；`xxh64` 存在 |
| XArray | 高 | token/cluster 索引可原样使用 |
| swap entry 类型保留 | 高 | 5.10 有 swap type 编码，只需改 `MAX_SWAPFILES` 公式 |
| memcg ID/ref | 中 | `mem_cgroup_id`/`mem_cgroup_from_id` 存在；charge helper 要重建 |
| 存储/slot 状态机 | 中 | 逻辑可保留，但所有 folio 访问要 page 化 |
| 回收/fault/rmap/shmem/swap I/O | 低 | 全部是 6.x folio/mTHP/swap 架构的挂接点，必须重写 |
| mTHP/UFFDIO_MOVE/MGLRU 写回 | 无 | 5.10 没有对应基础设施，只能删除或另立回移工程 |

---

## 五、工作量与三档结论

### 5.1 重写模块与 LOC

预计重写 **6,300–8,900 行**（占 15,066 行生产代码的 42%–59%），不含测试。以下 LOC 与人日均为工程估算（推断），不是实测；分解：

| 文件/模块 | 新增行 | 预计重写 LOC | 难度 | 依据 |
|---|---:|---:|---|---|
| `mm/memcomp.c` | 6,215 | 3,000–3,800 | XL | 核心状态机可保留；folio/swap/PTE/memcg 胶水全改 |
| `mm/memcomp/*.h` + `mm/memcomp_rmap.h` | 6,527 | 1,800–2,600 | L/XL | 40 个 folio API、71 个 PTE 调用、15 处 `folio->swap` |
| `include/linux/memcomp.h` | 483 | 100–150 | S/M | 公开 API 基本不变 |
| `mm/vmscan.c` | 654 | 350–500 | L | page 化 + 经典 LRU 写回触发 + 异步 batch |
| `mm/memory.c` | 41 | 120–200 | L | do_swap_page/copy/zap 的 exclusive/VMA-lock/批量差异 |
| `mm/rmap.c` | 37 | 150–250 | L | `page_swap_entry`、独占语义、批量 unmap 删除 |
| `mm/shmem.c` | 295 | 220–320 | L | 5.10 shmem 全 page 版 |
| `mm/swapfile.c` | 49 | 80–140 | M | `swap_free`/`free_swap_and_cache`/`try_to_unuse` 形态 |
| `mm/swap_state.c` | 5 | 10–20 | S | `find_get_incore_page` 适配 |
| `mm/page_io.c` | 42 | 80–130 | L | 无 `swap_iocb`/zeromap/`zswap_load` |
| `mm/workingset.c` | 32 | 50–90 | M | page 签名 + 删除 MGLRU |
| `mm/memcontrol.c` | 99 | 80–130 | M | 重建 charge helper / objcg 转换 |
| `mm/huge_memory.c` | 44 | 20–60（删除 mTHP） | M | 保留大 folio 则 +250–400，XL |
| `mm/migrate.c` | 10 | 40–80 | M | 挂到 `migrate_page()`，搬运 private |
| `mm/madvise.c` | 9 | 30–60 | S | 单 PTE 分支 |
| `mm/mincore.c` | 124 | 100–150 | M | `find_get_incore_page` + `pte_none_mostly` |
| `mm/userfaultfd.c` | 92 | 0–10（删除） | S | 回移 UFFDIO_MOVE 则 300–500，XL |
| `mm/hmm.c` | 3 | 2–5 | S | 两行判断 |
| `fs/proc/task_mmu.c` | 20 | 15–30 | S | 统计分支 |
| 头文件（swap.h/swapops.h/memcontrol.h/internal.h/swap.h） | 205 | 80–150 | M/S | 常量、声明、helper |
| `mm/Kconfig` + `mm/Makefile` | 80 | 5–10 | S | 加 `MEMCOMP` 配置与 `obj-y`；注意 `select ZSMALLOC` 冲突 |

### 5.2 人日分解（标准裁剪方案）

前提：单页化（`MEMCOMP_MAX_COMPRESS_PAGES=1`）；删除 patch 1/4/9/10；删除 KUnit/selftests/文档；写回改为 5.10 同步/逐页 I/O；保留基本 memcg/mincore/smaps；MGLRU 写回改为经典 LRU 水位触发。

| 块 | 人日 | 评级 | 依据 |
|---|---:|---|---|
| folio→page 机械转换（新文件/头文件） | 14–18 | XL | 40 个 folio API、157 次调用、15 处 `folio->swap`；逐个复核锁/refcount 语义 |
| vmscan 回收集成 | 8–12 | L | `shrink_page_list` 是核心热路径；经典 LRU 写回触发重写；async/defer 重排 |
| fault/load 路径 | 5–7 | L | 无 VMA lock、无 exclusive PTE、`vma_alloc_folio`/`set_ptes`/`folio_add_*_rmap` 全不同 |
| rmap/unmap 路径 | 5–7 | L | `page_swap_entry`、`PageAnonExclusive`、`folio_try_share_anon_rmap_pte` 缺失 |
| shmem 集成 | 5–7 | L | 5.10 shmem 全 page 版；6 参数 `shmem_add_to_page_cache`；vendor hook 保留 |
| swap 写回/传输 | 6–9 | L | 无 `swap_iocb`/plug、无 zeromap/`zswap_load` |
| memcg charge/ID | 3–4 | M | ID/ref 已有；`charge_memcg`/`swapin_charge_folio` 重建 |
| workingset/refault | 2–3 | M | page 签名 + 删除 MGLRU |
| mincore/smaps/hmm/madvise | 4–6 | M/S | mincore 的 `get_swap_device()` 报错路径要绕开 |
| swapoff walk + transport bitmap | 3–4 | M | `try_to_unuse` 3 参数；bitmap 生命周期 |
| mTHP/large-span 删除 | 2–3 | M | 删除为主，但 span 状态机要收干净 |
| UFFDIO_MOVE 删除 | 1 | S | patch 1/4 整体删除 |
| 测试（KUnit/selftest） | 4–8 | M/L | 27.8k 测试行；5.10 无 `KUNIT_STATIC_STUB_REDIRECT` |
| 集成/回归/压测/race | 12–18 | XL | 核心 MM 并发、swapoff、fork/COW、migration、shrink 竞态 |
| 未知项缓冲（vendor 5.10、arch、未核实 API） | 5–8 | L | 设备 vendor hook 需逐点核对 |
| **合计** | **82–117** | | |

区间说明：

- **60–75 人日（精简）**：再砍测试（-4~8）、写回（-6~9）、mincore/smaps/workingset（-8~12）、异步压缩；只保留匿名单页存储/回读 + 基本回收 + memcg。
- **82–117 人日（推荐标准）**：单页化 + page 化 + 基本写回 + memcg + mincore + 部分测试；不含 mTHP 大 folio、UFFDIO_MOVE、MGLRU 专用策略。
- **>130 人日（全功能）**：保留 2–16 页 mTHP span（+10~15）、回移 UFFDIO_MOVE（+20~30）、完整 KUnit（+5~10），或全量回移 folio 层（+20~30）。

### 5.3 三档判定

- **可直接移植：否。** 16 个补丁只有 02 接近原样；5.10 缺少 folio/mTHP/MGLRU/exclusive PTE/UFFDIO_MOVE/`swap_iocb`/zeromap。
- **需大规模 backport：是（有条件）。** 按 §5.2 的裁剪方案，82–117 人日；必须放弃 UFFDIO_MOVE、mTHP 大 folio span、MGLRU 写回；这不是“应用补丁”，是 page 化重写。
- **不可行：作为原样移植/产品化交付，是。** 上游已撤回；K60 的 zram 与 memcomp 互斥；无法做成 vendor 模块；收益/风险不匹配。

---

## 六、逐项回答任务问题

### 6.1 官方 Android 16 ACK 移植分支（`memcomp/android16-6.12`）能否用于本机 5.10？

**不能。**

- 分支 `Makefile` 为 `VERSION=6 PATCHLEVEL=12 SUBLEVEL=23`，即 **6.12.23**；设备是 5.10.257。证据：`gh api repos/nakixii/linux/contents/Makefile?ref=memcomp/android16-6.12`。
- 分支结构：9 个前置 backport + 16 个 memcomp 补丁 + 2 个 ANDROID 补丁（README 表格与 commit 列表一致）。
- 两个 ANDROID 补丁：
  - `6e8d15c3e4b1` “ANDROID: mm: memcomp: keep the vendor hooks on the new reclaim paths”：`fs/proc/task_mmu.c` 加 `mss->swap_shared`，`mm/shmem.c` 加 `trace_android_vh_shmem_mod_swapped()`。该 trace hook 在本机运行镜像中**不存在**（运行符号只有 `android_vh_init_swap_info_struct` 等）。
  - `713abbe0490a` “ANDROID: GKI: enable memcomp in gki_defconfig”：把 `CONFIG_ZRAM=m`、`CONFIG_ZRAM_BACKEND_LZ4/LZO` 删掉，改为 `CONFIG_MEMCOMP=y`、`# CONFIG_ZRAM is not set`。这是 6.12 GKI 的 defconfig，不是 5.10 的回移。
- KMI 代际不同：6.12 使用 `gki/aarch64/abi.stg` 等 6.12 代际产物；5.10 使用 `android/abi_gki_aarch64` 文本符号清单；6.12 模块的 `module_layout`/符号 CRC 与 5.10 不同，不能加载到 5.10 内核。
- 因此，ACK 分支只能作为“6.12 上如何接 Android vendor hook”的参考，**不能作为本机 5.10 的移植基座**。

### 6.2 GKI/KMI 约束下，核心 MM 改动能否做成 vendor 模块？

**不能。证据链如下。**

1. **它不是模块代码**：`CONFIG_MEMCOMP` 是 `bool`，`mm/Makefile` 用 `obj-$(CONFIG_MEMCOMP) += memcomp.o`；`mm/memcomp.c` 中没有 `EXPORT_SYMBOL`/`MODULE_LICENSE`。证据：`源码\extracted\mm__Kconfig.diff`、`mm__Makefile.diff`。
2. **它挂接 static/非导出核心函数**：
   - `__remove_mapping()` 是 `static int`（`mm/vmscan.c:864`）；
   - `try_to_unmap_one()` 是 `static bool`（`mm/rmap.c:1373`）；
   - `copy_nonpresent_pte()`、`zap_pte_range()`、`do_swap_page()` 是 `mm/memory.c` 内部（`:698`、`:1229`、`:3354`）；
   - `shmem_writepage()`/`shmem_swapin_page()`/`shmem_add_to_page_cache()` 是 `mm/shmem.c` 内部（`:1364`、`:1698`、`:672`，最后一个是 static）。
3. **它调用非导出符号**：`try_to_unmap_flush()`（`mm/rmap.c:598`，无 EXPORT）、`swap_free()`（`mm/swapfile.c:1378`，无 EXPORT）、`swap_duplicate()`（`:3548`，无 EXPORT）、`__swap_count()`（`:1513`，无 EXPORT）、`swap_readpage()`（`mm/page_io.c:324`，无 EXPORT）、`__swap_writepage()`（`:253`，无 EXPORT）、`mem_cgroup_swapout()`（`mm/memcontrol.c:7231`，无 EXPORT）、`workingset_eviction()`（`mm/workingset.c:253`，无 EXPORT）。
4. **它改变核心结构/常量**：`struct swap_info_struct` 加 `memcomp_transport`（`include/linux/swap.h` 补丁）、`MAX_SWAPFILES` 减 `SWP_MEMCOMP_NUM`、保留一个 swap entry type。vendor 模块无法改核心结构，也不能在内核启动前安装 PTE 编码。
5. **即便用 kprobe 绕过，也不可行**：回收/缺页/rmap 路径需要替换 static 函数的行为、在 PTE 上安装 token、参与 folio 锁/引用计数；kprobe 只能在函数入口/返回点旁路，无法安全替换整套状态机，且 GKI 不允许新增非 KMI 符号/改核心 ABI。

**对 vendor_dlkm 与 KMI 的兼容影响：**

- 本机 `vendor_dlkm` 的 `zram.ko` 与 `zsmalloc.ko` 都是 `vermagic=5.10.160-gki-gf555d54c041a SMP preempt mod_unload modversions aarch64`，`zram` 的 `depends=zsmalloc`，`module_layout` CRC 均为 `0x7c24b32d`（本次直接解析模块 `__versions` 实测；旧 zstd-cl 报告的 `0x2db3247c` 未能复现，可能是提取偏移/字段不同。无论取哪个值，zstd_cl.ko 的 `0x60801db3` 都不匹配，旧结论不变）。
- 5.10 的 `same_magic()` 在模块带 CRC 时**忽略 vermagic 第一段（内核 release）**，只比较 `SMP preempt mod_unload modversions aarch64`；`check_modstruct_version()` 与逐符号 `check_version()` 仍校验 CRC。证据：`kernel/module.c:1333-1381`、`:3255-3275`。
- 开 `CONFIG_MEMCOMP=y` 会 `select ZSMALLOC`（5.10 `mm/Kconfig:699` 是 tristate，bool select 后为 y），内核内置 zsmalloc 导出 `zs_*`；vendor `zsmalloc.ko` 再导出同名符号，装载时 `verify_exported_symbols()` 报 “exports duplicate symbol” 并返回 `-ENOEXEC`（`kernel/module.c:2323-2329`）。`zram.ko` 的 `depends=zsmalloc` 因此无法满足，zram 不可用。
- 改 `struct swap_info_struct`/`MAX_SWAPFILES` 可能改变导出符号 CRC（如 `add_swap_extent`、`get_swap_device` 的原型含该结构）；GKI ABI 校验会将其判为 KMI break。现有 zram/zsmalloc 模块不引用这些 swap 内部符号，所以“碰巧能加载”不等于 KMI 兼容。
- 结论：**memcomp 只能作为 vmlinux 内建 MM 功能，不能作为 vendor_dlkm 模块；上它必然动 GKI 核心配置/结构，和本机 vendor_dlkm 的 zram/zsmalloc 供应链冲突。**

### 6.3 本机（zram + 可能已启用 swap）能否兑现文中收益？

**设备现状（证据）：**

- `vendor/vendor_a/bin/init.kernel.post_boot.sh`：`configure_zram_parameters()` 取 RAM 的 50%，上限 4096 MB；`mkswap /dev/block/zram0`；`swapon /dev/block/zram0 -p 32758`；`echo 100 > /proc/sys/vm/swappiness`（`:33-76`、`:132-134`）。
- 8 GB 及以上机型逻辑 zram 均为 4 GB（50% 超过 4 GB 时封顶）。zram 表约 `4GB/4KB × 16B = 16 MiB`（`struct zram_table_entry` 为 16 B，`drivers/block/zram/zram_drv.h:60-69`；若开 `ZRAM_MEMORY_TRACKING` 则更多）。
- IKCONFIG：`CONFIG_SWAP=y`、`CONFIG_MEMCG=y`、`CONFIG_MEMCG_SWAP=y`、`CONFIG_SHMEM=y`、`CONFIG_TRANSPARENT_HUGEPAGE=y`；`CONFIG_ZPOOL`/`CONFIG_ZSMALLOC` 未内建（`# ... is not set`），`CONFIG_ZRAM`/`CONFIG_ZSWAP`/`CONFIG_LRU_GEN` 无定义；`CONFIG_MODVERSIONS=y`、`CONFIG_MODULE_FORCE_LOAD` 未开、`CONFIG_MODULE_SIG` 未开。
- zram/zsmalloc 由 `vendor_dlkm` 的 `modules.load` 第 2/95 行加载（`zsmalloc.ko`、`zram.ko`）。

**收益判断：**

1. **memcomp 与 zram/zswap 互斥**（`README.md:64-66`、Kconfig `ZRAM=n && !ZSWAP`）。K60 要上 memcomp，必须替换掉 zram，而不是叠加。替换后 `/proc/swaps` 为空、`/sys/block/zram0` 不存在，Android LMKD 的 free-swap 信号消失；这是行为/稳定性风险，不只是性能问题。
2. **可兑现的只有“无 real swap”模式的尾延迟**。K60 默认没有磁盘 swap，对应白皮书的 no-swap 组：单页 refault p99 10.7 vs 20.7 µs（lz4，低 49%）、22.0 vs 27.3 µs（zstd，低 19%）；512 MiB 匿名压力下 p99 比 zram lz4 低 37%；completed-switch p99 zstd 比 zram 低 33–36%。证据：`whitepaper/memcomp-whitepaper.md:28-34,719-756`。
3. **p50 基本不变、内存反而多 5–8%**：白皮书明确 W1 窗口 memcomp 比 zram 多 5–8%（`whitepaper:803-810`），绝对值 1.05–1.55 MiB/64 MiB。对 8 GB 机型，这部分开销可能直接转化为更多 LMKD kill。
4. **写回收益在本机基本不可兑现**：readback p50 11.9 vs 105.5/114.0 µs、写盘量少 70–76% 需要 real swap（`whitepaper:33-34,777`）；K60 没有磁盘 swap。若为了补回 4 GB 逻辑容量而加 UFS swap 文件，则进入 memcomp 的不利区间：
   - 带 real swap 时单页 refault p99 为 zram lz4 的 **4.8×**、zram/zswap zstd 的 **1.5×/1.48×**（`whitepaper:37,952`）；
   - 顺序 refault 比 zswap 慢 **30–31%**（无 swap readahead）；
   - 单页 pageout p99 比 zswap 慢 **35–38%**；
   - KVM 的 swap 后端是 `cache=unsafe`，真机 UFS 只会更差（`whitepaper:477-478`）。
5. **作者自己不做手机评测**：LMKD、应用行为、热/频率不可控，手机差异无法归因（`whitepaper:826-839`）。因此“K60 上能兑现多少”没有实测，只有 KVM 相对数据。
6. **mainline 参照**：Kairui Song 在 lore 中给出 7.4-rc1 复测：p50/均值与 memcomp 接近，p99 仅快 26–33%（他的口径），并指出 swap table/cluster allocator/zpool removal 已把 memcomp 想绕过的层去掉（`messages/21.txt:28-66`）。这是 maintainer 邮件中的测量，不是第三方独立复现；但它说明“6.12 基线上的 2× 优势”在 mainline 已大幅缩水。

**结论：** 在 K60 上，memcomp 能兑现的是“无 swap 模式下的 p99 尾延迟改善”，代价是替换 zram、丢掉 4 GB 级逻辑 swap 与 LMKD 信号、内存 +5–8%、以及一套 5.10 上未经验证的重写代码。**收益/风险不成立**；若加 real swap 追求容量，反而触发 1.5×/4.8× 的 refault 退化。

### 6.4 有无折中路径？

| 路径 | 可行性 | 说明 |
|---|---|---|
| 只借鉴 token 思路，在 5.10 上做小改动 | **低** | token/PTE 编码就是 memcomp 的核心，必须改 `do_swap_page`/`try_to_unmap`/vmscan/shmem 等核心路径；没有“小改动”形态。可借鉴的“压缩回写/打包”需要 swap 层改造，5.10 没有对应基础设施。 |
| 利用现有 zram 参数 | **高，立即可做** | 保持 zram；调 `comp_algorithm`（lz4/zstd/lzo-rle）、`disksize`、`swappiness`；boot_Nemo 还有可写的 `/sys/module/zstd/parameters/compression_level`（前序报告实测，默认 1，范围 1–22），可在重建 zram 前设置。这是零内核改动的路径。 |
| 等 kernel 升级 | **中，长期** | 升级到 6.12+ / android16-6.12 后，ACK 分支可构建；但 memcomp 已撤回，不建议等它。更值得跟踪的是 swap table/cluster allocator（6.15–7.1 已落地）、zram compressed writeback（7.0 已落地，按 slot）、vswap + zswap compressed writeback（未合并）。 |
| 在 zram 上做打包回写 | **中，需内核工作** | Nhat 在 `messages/23.txt` 建议的 slot packing/compressed writeback 是更小的方向；但它需要 swap cache/锁语义改造，且上游 zram 7.0 已占“压缩回写”大方向。对 5.10 仍需回移。 |
| 直接移植 memcomp | **不建议** | 见 §5、§6.2、§6.3。 |

**建议：** K60 保持 zram，优先用现有 zstd level/算法/disksize/swappiness 调优；不在 5.10 上投入 memcomp 的 82–117 人日重写。若未来内核升级到 6.12+，再评估 vswap/zram compressed writeback，而不是 memcomp 本体。

---

## 七、未验证项与风险

### 7.1 未验证项

1. **未做 K60 真机 A/B**：未刷机、未写分区；所有收益数字来自作者 KVM 客机，不是 K60。
2. **未实际编译 memcomp**：没有在 6.12 或 5.10 上构建；`mm/memcomp.c` 的 5.10 改写只是工作量估算，不是已编译代码。
3. **未运行 KUnit/selftests/e2e**：5.10 没有 `KUNIT_STATIC_STUB_REDIRECT`，测试层需重写或禁用；本报告未验证任何运行时正确性。
4. **未逐行核对 5.10.245 与 5.10.257 的 12 个 sublevel 差异**：设备公开源码是 5.10.245，运行镜像是 5.10.257；本报告用 5.10.257 上游做 API 基线，用运行镜像符号做佐证，但没有 diff 全部 12 个 sublevel。
5. **未读 vendor zram.ko 源码**：只做了 ELF `__versions`/`.modinfo`/符号/字符串分析；vendor 的 `ZRAM_MEMORY_TRACKING`、dedup 配置未知，zram 表实际大小可能不是 16 MiB。
6. **KMI/CRC 风险是推断**：没有构建 memcomp 内核，也没有跑 GKI ABI 校验；“`add_swap_extent`/`get_swap_device` CRC 会变”是结构体成员变化推导，未实测。
7. **部分 API 首版是采样值**：版本矩阵只采样 9 个版本；UFFDIO_MOVE 实际 6.8（采样 v6.12）、mTHP 统计 6.7（采样 v6.12）等精确 minor 以“≥6.6/6.12”表述，未逐 tag 验证。
8. **未验证 Android LMKD 的具体 free-swap 依赖**：LMKD 行为变化是设计推断；未读本 ROM 的 LMKD 配置/源码。
9. **未验证 mainline 7.4-rc1 数字**：Kairui 的复测只在邮件中，未独立复现。
10. **未验证 ACK 分支 KMI 代际数字**：只用 `abi.stg`/Makefile/commit 证据判断 6.12 代际，没有拿 6.12 模块到 5.10 上实测。

### 7.2 主要风险排序

1. **无 folio 层**：工程量最大；机械替换之外，还要复核 refcount/锁语义。
2. **无 exclusive PTE/PageAnonExclusive**：正确性风险最高；COW/fork/restore 的独占语义必须重新设计。
3. **无 mTHP**：功能缩水；大 folio span 必须放弃，否则 XL。
4. **无 UFFDIO_MOVE**：功能缺失；回移是独立 XL 工程。
5. **无 MGLRU**：写回触发要重写，否则写回不工作。
6. **无 swap_iocb/zeromap/zswap_load**：写回性能下降；I/O 路径要重写。
7. **设备 vendor hook**：必须保留 `trace_android_vh_*`（如 `trace_android_vh_shmem_alloc_page`、`trace_android_vh_tune_swappiness`），否则与厂商行为不一致。
8. **memcomp 与 zram/zswap 互斥**：5.10 上 zram 是主路径；需在 Kconfig/sysfs/启动参数上明确禁止，且要改 ROM 的 zram 初始化脚本。
9. **KUnit 测试层**：27.8k 测试行不能直接编译；建议先删测试保生产。
10. **上游已撤回**：没有后续修复；任何 5.10 重写都要自己维护。

---

## 八、证据索引与复现

### 8.1 本地证据路径

| 内容 | 绝对路径 |
|---|---|
| memcomp RFC 仓库（tag `memcomp-v1-rfc`） | `D:\下载\Claude Code\杂项\K60_移植17 3.0.318系统相关分析\memcomp移植分析\源码\memcomp-rfc\memcomp-memcomp-v1-rfc\` |
| 16 个补丁 + cover | 上述目录 `patches\v1\` |
| 白皮书 / 评估表 / README | 上述目录 `whitepaper\memcomp-whitepaper.md`、`whitepaper\evaluation-tables.md`、`README.md` |
| lore 全线程 24 封 | `...\memcomp移植分析\源码\lore\messages\00.txt` ～ `23.txt` |
| 按文件拆分的 diff | `...\memcomp移植分析\源码\extracted\` |
| 5.10.257 上游源码 | `...\memcomp移植分析\源码\kernel51\upstream\` |
| 设备 5.10.245 公开源码 | `...\memcomp移植分析\源码\kernel51\device\` |
| 版本矩阵（9 个 tag） | `...\memcomp移植分析\源码\kernel51\versions\` |
| 运行镜像还原 ELF | `...\memcomp移植分析\源码\kernel51\runtime\boot_Nemo.elf` |

### 8.2 关键命令

```sh
# 1) 拉取 memcomp RFC（github.com:443 不通，用 codeload）
curl -sSL -o memcomp.tar.gz \
  https://codeload.github.com/nakixii/memcomp/tar.gz/memcomp-v1-rfc
tar -xzf memcomp.tar.gz

# 2) 拉取 lore 全线程（HTML 被 Anubis 拦，t.atom 可用）
curl -sSL -A "Mozilla/5.0" -o thread.atom \
  https://lore.kernel.org/all/20261116110122.309748-1-nakixii@gmail.com/t.atom

# 3) 5.10.257 关键源码（raw.githubusercontent.com 可能 429，加 Authorization）
curl -sSL -H "Authorization: token $(gh auth token)" \
  -o mm/vmscan.c \
  https://raw.githubusercontent.com/gregkh/linux/v5.10.257/mm/vmscan.c

# 4) 运行镜像 kallsyms 还原
vmlinux-to-elf boot_Nemo/kernel boot_Nemo.elf
python -I - <<'PY'
from elftools.elf.elffile import ELFFile
e=ELFFile(open('boot_Nemo.elf','rb')); s=e.get_section_by_name('.symtab')
names=[x.name for x in s.iter_symbols() if x.name]
for p in ['folio','lru_gen','mthp','zeromap','swap_iocb','swap_read_folio']:
    print(p, sum(p in n.lower() for n in names))
PY

# 5) vendor 模块 __versions / vermagic
python -I - <<'PY'
from elftools.elf.elffile import ELFFile
import struct
for p in ['zram.ko','zsmalloc.ko']:
    e=ELFFile(open(p,'rb')); d=e.get_section_by_name('__versions').data()
    print(p, hex(struct.unpack_from('<Q',d,0)[0]), d[8:64].split(b'\0')[0])
PY
```

### 8.3 外部链接

- memcomp README：`https://github.com/nakixii/memcomp/blob/memcomp-v1-rfc/README.md`
- 白皮书：`https://github.com/nakixii/memcomp/blob/memcomp-v1-rfc/whitepaper/memcomp-whitepaper.md`
- RFC cover：`https://lore.kernel.org/all/20261116110122.309748-1-nakixii@gmail.com/`
- Mike Rapoport：`https://lore.kernel.org/all/avrliOfBi326au6B@kernel.org/`
- Nhat Pham（首问）：`https://lore.kernel.org/all/CAKEwX=M64ZmMLBRiAQ6FiiP8f=jkA4m=HM8rgQo-cir2SENPnw@mail.gmail.com/`
- Kairui Song：`https://lore.kernel.org/all/CAMgjq7B=F7grQqhUP1wGPG5uYHL44QNS023Lg4Zw0ycQEr_C0A@mail.gmail.com/`
- 作者撤回：`https://lore.kernel.org/all/20261117191004.1289281-1-nakixii@gmail.com/`
- Nhat Pham（compressed writeback）：`https://lore.kernel.org/all/CAKEwX=O3qkG0pt3qVsRTDDfP9sC2AuG2c-t3Xaudquw0xKwa4g@mail.gmail.com/`
- 拆分后的 UFFDIO_MOVE 修复：`https://lore.kernel.org/all/20261117191853.1314834-1-nakixii@gmail.com/`
- 主线 swap table / zpool / zram compressed writeback 的 commit 证据（由子任务检索，未逐行通读源码）：`0ff67f990bd4`、`1b7e90020eb7`、`8578e0c00dcf`、`2ccd9fecd916`、`d3852f9692b8`、`0d6af9bcf383`、`d38fab605c66`、`4c1d61389e8e`；统一前缀 `https://github.com/torvalds/linux/commit/<sha>`。

---

## 附录 A：memcomp 触及的全部 134 个文件

### A.1 既有核心文件（23）

```
fs/proc/task_mmu.c
include/linux/memcontrol.h
include/linux/swap.h
include/linux/swapops.h
mm/Kconfig
mm/Makefile
mm/hmm.c
mm/huge_memory.c
mm/internal.h
mm/madvise.c
mm/memcontrol.c
mm/memory.c
mm/migrate.c
mm/mincore.c
mm/page_io.c
mm/rmap.c
mm/shmem.c
mm/swap.h
mm/swap_state.c
mm/swapfile.c
mm/userfaultfd.c
mm/vmscan.c
mm/workingset.c
```

### A.2 新增生产文件（38）

```
include/linux/memcomp.h
mm/memcomp.c
mm/memcomp/access.h
mm/memcomp/anon_folio.h
mm/memcomp/anon_store.h
mm/memcomp/api.h
mm/memcomp/cache_folio.h
mm/memcomp/cache_store.h
mm/memcomp/consumers.h
mm/memcomp/defrag.h
mm/memcomp/drain.h
mm/memcomp/fault.h
mm/memcomp/fault_alloc.h
mm/memcomp/fifo.h
mm/memcomp/folio.h
mm/memcomp/format.h
mm/memcomp/lifetime.h
mm/memcomp/load.h
mm/memcomp/migrate.h
mm/memcomp/mincore.h
mm/memcomp/owner.h
mm/memcomp/payload.h
mm/memcomp/query.h
mm/memcomp/refs.h
mm/memcomp/resident.h
mm/memcomp/scan.h
mm/memcomp/span.h
mm/memcomp/storage.h
mm/memcomp/swapoff.h
mm/memcomp/swapoff_walk.h
mm/memcomp/workingset_load.h
mm/memcomp/workingset_store.h
mm/memcomp/writeback.h
mm/memcomp/writeback_batch.h
mm/memcomp/zero.h
mm/memcomp/zero_convert.h
mm/memcomp/zero_load.h
mm/memcomp_rmap.h
```

### A.3 KUnit 测试（62）

```
mm/memcomp/tests/.kunitconfig
mm/memcomp/tests/access_test.h
mm/memcomp/tests/aging_test.h
mm/memcomp/tests/anon_store_test.h
mm/memcomp/tests/async_test.h
mm/memcomp/tests/budget_packed_test.h
mm/memcomp/tests/budget_swapped_test.h
mm/memcomp/tests/budget_test.h
mm/memcomp/tests/cache_folio_test.h
mm/memcomp/tests/cache_reserve_test.h
mm/memcomp/tests/cache_store_test.h
mm/memcomp/tests/cache_xarray_race_test.h
mm/memcomp/tests/codec_scope_test.h
mm/memcomp/tests/consumers_test.h
mm/memcomp/tests/core_test.h
mm/memcomp/tests/defrag_test.h
mm/memcomp/tests/drain_test.h
mm/memcomp/tests/enospc_test.h
mm/memcomp/tests/fault_alloc_test.h
mm/memcomp/tests/fault_test.h
mm/memcomp/tests/folio_test.h
mm/memcomp/tests/format_test.h
mm/memcomp/tests/late_async_test.h
mm/memcomp/tests/load_test.h
mm/memcomp/tests/migrate_test.h
mm/memcomp/tests/mincore_test.h
mm/memcomp/tests/owner_test.h
mm/memcomp/tests/payload_test.h
mm/memcomp/tests/public_api_test.h
mm/memcomp/tests/public_driver_test.h
mm/memcomp/tests/query_test.h
mm/memcomp/tests/refs_test.h
mm/memcomp/tests/replacement_test.h
mm/memcomp/tests/resident_test.h
mm/memcomp/tests/rollback_test.h
mm/memcomp/tests/scan_test.h
mm/memcomp/tests/shared_test.h
mm/memcomp/tests/shmem_retry_test.h
mm/memcomp/tests/shmem_zero_fault_test.h
mm/memcomp/tests/span_test.h
mm/memcomp/tests/storage_fixture.h
mm/memcomp/tests/storage_test.h
mm/memcomp/tests/store_transaction_test.h
mm/memcomp/tests/suite.h
mm/memcomp/tests/swapoff_test.h
mm/memcomp/tests/swapoff_walk_test.h
mm/memcomp/tests/swapoff_yield_test.h
mm/memcomp/tests/test_api.h
mm/memcomp/tests/transport_reclaim_test.h
mm/memcomp/tests/transport_test.h
mm/memcomp/tests/workingset_load_test.h
mm/memcomp/tests/workingset_mthp_error_test.h
mm/memcomp/tests/workingset_storage_test.h
mm/memcomp/tests/workingset_store_test.h
mm/memcomp/tests/writeback_batch_test.h
mm/memcomp/tests/writeback_test.h
mm/memcomp/tests/zero_callers_test.h
mm/memcomp/tests/zero_carrier_test.h
mm/memcomp/tests/zero_convert_test.h
mm/memcomp/tests/zero_hint_test.h
mm/memcomp/tests/zero_load_test.h
mm/memcomp/tests/zero_test.h
```

### A.4 文档 / selftest（11）

```
Documentation/ABI/testing/sysfs-kernel-mm-memcomp
Documentation/admin-guide/kernel-parameters.txt
Documentation/admin-guide/mm/index.rst
Documentation/admin-guide/mm/memcomp.rst
Documentation/mm/index.rst
Documentation/mm/memcomp.rst
MAINTAINERS
tools/testing/selftests/mm/Makefile
tools/testing/selftests/mm/config
tools/testing/selftests/mm/hmm-tests.c
tools/testing/selftests/mm/memcomp.c
```

---

## 附录 B：一句话回答清单

| 问题 | 答案 |
|---|---|
| 原样移植？ | 不可行；16 个补丁只有 02 接近可应用。 |
| 裁剪 backport？ | 技术上可以，但需 82–117 人日、重写 6.3k–8.9k 行，并放弃 UFFDIO_MOVE/mTHP/MGLRU 写回。 |
| ACK android16-6.12 可用？ | 不能；它是 6.12.23，KMI 代际不同，且 gki_defconfig 把 zram 删掉。 |
| 能做 vendor 模块？ | 不能；bool 内建、改 static/非导出核心函数、改 `swap_info_struct`。 |
| K60 收益？ | 无 swap 模式 p99 改善 19–49%，p50 不变，内存 +5–8%；替换 zram、丢 LMKD swap 信号；加 real swap 则 1.5×/4.8× refault 退化。 |
| 折中？ | 保持 zram，调 zstd level/算法/disksize/swappiness；等 6.12+ 看 vswap/zram compressed writeback，不移植 memcomp。 |
