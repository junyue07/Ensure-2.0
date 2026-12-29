# 教育科研合成文本 · 08D

[离线复核页](review.html) · [第二批 32 条清单](batch-02/review.md) · [第一批 24 条清单](batch-01/review.md) · [标注规范](ANNOTATION.md) · [两批偏差明细](bias.json)

离线工具仅需 Python 3.10+ 标准库。每批 240 条合成候选，单项目 96、双项目 48、其他实体 48、无目标 48。姓名、机构和项目均为虚构组合，偶有重名不指向现实对象。未用生产数据、检测器或模型赋予标签。生成时的 pending 永不被人工决定改写。

两批仅用于训练与开发验证。[分组切分、开发集复核和独立测试集规范](SPLIT.md) 包含本地生成和复核更新命令。开发集未全部确认前不能用于正式评估。

## 本地人工复核

1. 用近期版本 Edge 或 Chrome 直接打开本地 `dataset/review.html`，保留同目录的 `review.js` 和 `batches.js`。点击“选择候选文件”，选择 `batch-02/candidates.jsonl` 或第一批同名文件。页面用原始字节校验 SHA-256，未登记的摘要会被拒绝。索引只含批次、摘要、数量和抽样 ID。
2. 初始均为待复核。已有进度时点击“恢复进度”，选择同一批次的本地 JSON。可切换抽样和完整批次，按状态筛选。先判断原文，再展开实体高亮和披露状态。备注仅供本地使用，请勿输入真实个人信息。
3. 切换文件或关闭前点“导出进度”，确认下载完成。页面仅在内存中记录操作。用不同文件名保留历史版本，将下载的决定文件保存到已忽略的 `dataset/runs/`，不要提交。抽样与全量视图共用同一份决定。
4. 下列命令只读校验，按全量、抽样及抽样外分别汇总，不输出备注。默认检查第一批。第二条仅在实际导出第二批后执行。缺文件或校验失败时退出非零，不影响独立生成。

```powershell
python -B dataset/review.py
python -B dataset/review.py dataset/runs/review-batch-02.json --batch dataset/batch-02
```

`ensure-review-1` 要求 candidates_sha256 与候选文件一致、sample_ids 与复核清单有序一致、decisions 恰好覆盖本批所有 ID。每条有字符串 note 及 pending、ok、revise 之一。遗漏和重复键均报错，复核结果与候选质量判断分开。可用 `python -B dataset/review.py --manifest` 打印登记批次的公开索引，新增批次时需登记相应目录并重新生成索引。

## 第二批复跑与诊断

在仓库根目录执行，生成命令须指定新的空目录。复跑核对时，第二批依赖仓库中的首批文件和试标样本。

```powershell
python -B -m unittest discover -s dataset -v
python -B dataset/build.py check --batch 2
python -B dataset/build.py sample --batch 2
python -B dataset/build.py generate --batch 2 --out dataset/runs/c
python -B dataset/build.py generate --batch 2 --seed 20261230 --out dataset/runs/d
Get-FileHash -Algorithm SHA256 dataset/runs/c/*.jsonl, dataset/runs/d/*.jsonl
python -B -X utf8 dataset/diagnose.py
```

第二批版本 08C.1，ID 前缀为 c，家族和来源使用 b02- 前缀。[独立模板](templates_v2.py) 为每个主题分配 1 个单项目名称和 2 个双项目名称，单项目变体编号轮换。24 个主题与 12 个其他场景共 36 个来源组。每类披露状态各 48 次。抽样包含 3 个完整单项目组、5 个完整双项目组、4 条其他实体、6 条困难负样本。重点检查长名称、跨句指代、双重否定、首次活动、撤回与同值编号。

生成时核对同名项目、分组标识、改写来源、替换实体和普通编号后的模板，以及原文与规范化重复。第二批同时比对第一批和试标集。[查重报告](batch-02/report.json) 保留近似对。字符规则无法保证语义独立，后续分组仍需人工复核。

### 固定词尾诊断

逐位置扫描原文的“计划、工程、课题”，前面足两码点时连同前两个码点预测 PROJECT。逐条样本严格匹配类型和起止位置，保留重叠预测，负样本同样计入 FP。两批用同一实现，真值为候选标注。下表仅诊断构造偏差，不能作为模型实验或实际识别能力的结论。

| 指标 | 第一批 | 第二批 |
| --- | ---: | ---: |
| 不同项目名称 / 项目提及 | 48 / 192 | 72 / 192 |
| 项目名 2–4、5–8、9–16、17–64 码点 | 184、8、0、0 | 48、50、46、48 |
| 非固定词尾项目提及 | 0% | 79.17% |
| 三字及以上姓名提及 | 0% | 71.11% |
| 单项目 PLANNED 不含“首次”和“第一次” | 0 / 24 | 16 / 24 |
| TP / FP / FN | 184 / 17 / 8 | 14 / 60 / 178 |
| Precision / Recall / F1 | 91.54% / 95.83% / 93.64% | 18.92% / 7.29% / 10.53% |

[bias.json](bias.json) 按类型列出提及数、不同名称数、长度频次和重复率（1 减去不同名称数除以提及数）。长度单位为原文码点，词尾分布按最后两个码点统计。关键词按每种状态的含词文本数计，名称中的词也计入。双项目整句对涉及的两种状态各计一次，不能据此推断某个词必然属于其中一个项目。

## 第一批 08B 原始生成与复跑

在仓库根目录执行。前四条命令不会改写已提交的样本。抽样命令在标准输出打印 UTF-8 清单，也可以直接打开已生成的 Markdown。不要把人工决定或备注写回批次，建议把清单另存到忽略的 `dataset/runs/` 下编辑。

```powershell
python --version
python -B -m unittest discover -s dataset -v
python -B dataset/build.py check
python -B dataset/build.py sample
python -B dataset/build.py generate --out dataset/runs/a
python -B dataset/build.py generate --seed 20261229 --out dataset/runs/b
python -B dataset/build.py check --out dataset/runs/a
Get-FileHash -Algorithm SHA256 dataset/runs/a/*.jsonl, dataset/runs/b/*.jsonl
```

生成命令要求新目录或空目录，文件采用排他创建。再次复跑时请换空目录。默认种子为 20261229，影响虚构数字和样本排列。输出为 UTF-8 无 BOM、LF、稳定键序，报告记录两份 JSONL 的 SHA-256。校验会核对数据结构、标签和对照关系，使用记录的种子重建并逐字节比对四份产物。校验通过不代表人工认可语义。

## 文件与计数

- [pilot.jsonl](pilot.jsonl) 仅保留 49 条 v0.2 合成试标样例，固定文件摘要，独立校验和交叉查重。它们不计入 240 条，不带复核记录或示意切分。
- [candidates.jsonl](batch-01/candidates.jsonl) 沿用 id、group、text、entities。只允许原始 `text` 作为未来的文本输入，其他字段和元数据均不能拼接到输入中。只有每次 PROJECT 提及携带 disclosure，不能据此确定权限、业务公开标志或脱敏动作。
- [metadata.jsonl](batch-01/metadata.jsonl) 按 id 一一关联来源 source、来源组 source_id、类别 category、模板家族 family、对照标识 contrast、变体序号 variant、改写来源 rewrite_of、项目映射 project_ids、版本 version、种子 seed 和状态 pending。同一模板变体在不同种子下保留 ID，复核需同时绑定批次摘要。
- [templates.py](templates.py) 维护 24 组单项目模板、24 组双项目模板和 12 组非项目场景。后者每组 4 条含实体、4 条无目标。每项按场景计一次。带类型片段按出现顺序拼接，按原文码点累计区间，普通编号即使与学号同值也不回填。
- 单项目每组覆盖四种状态。双项目每对交换两项目的状态归属，其中一半固定项目次序，另一半固定分句次序。24 个主题各自绑定独立的两个项目，首个项目同时用于两类对照。每个主题 6 条，另有 12 个非项目场景各 8 条，共 36 个来源组。数字对照跨含实体与无实体两类。后续分组应同时检查来源、家族、改写、对照、同名项目和近似文本，禁止直接按行随机切分。

## 质量控制

1. 先核对类型、非空原文切片、升序无重叠、五类实体数量和状态归属，再核对配额、元数据和模板。相邻或重复提及各有自己的区间。共 311 次实体提及，其中项目 192、人名 47、机构 28、学号 23、邮箱 21。
2. 对候选内部和候选与试标之间分别统计原文相等及 NFKC → casefold → 去空白后相等的文本对。规范化只用于比较。重复会阻止生成。对其余文本按规范化字符序列计算标准库 SequenceMatcher 相似度，关闭自动忽略高频字符，取两方向较大值，达到 0.75 时保留两条原文、ID、分数和范围。intentional 只表示同一对照标识，不表示人工已认可。字符近似无法覆盖所有语义改写。
3. 定向分层清单包含 2 组完整单项目、4 对完整双项目及两类各 4 条非项目样本。覆盖首次介绍与首次披露、撤稿、问答、时间转折、相邻实体、重复提及、前导零和同值工单号。此清单用于发现标注问题，不用于估计总体准确率。
