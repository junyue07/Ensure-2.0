# 教育科研合成文本

## 14A 独立评测集 · 仅本机

已制作的本机批次可直接双击 `dataset/runs/holdout-14a/review-14a.html`，也可以打开 [review.html](review.html) 点击「独立评测集」。页面内置带摘要校验的候选，不需要选择候选、元数据或划分清单。用 Edge 本地打开，勿打开模板 blind.html。首轮复核请不要先看源文件、拟标或分布报告。

1. 按[标注规范](ANNOTATION.md)拖选原文片段，选类型，项目另选公开状态，逐一添加。没有三类实体时点击「无目标实体」。无法裁定的条目标「待裁定」并写下疑问。
2. 提交初判后对照拟标，初判保留。可撤销片段后重选区间、类型与状态。以当前作答为准，点击「确认当前裁定」。用序号、上下一条或状态筛选继续。修改数按已确认且不同于拟标的篇数计算。不要为了维持配额改判。
3. 关闭或刷新前点「导出进度」，确认下载完成。建议放在本机批次目录，保留上次导出作为备份。恢复时点「恢复进度」，选择最近一次下载的 `review-14a.json`（重名可能带序号）。不要用编辑器重写。进度包含初判、当前作答和备注，不上传、不入库。无后台或自动保存。
4. 在项目根目录用 PowerShell 7 校验。下例假定已将最新下载另存为指定文件。只需反馈确认、待复核、待裁定、修改、能否封存，无需发回备注。

```powershell
Set-Location E:\Ensure\ensure-waf-v2
Start-Process .\dataset\runs\holdout-14a\review-14a.html
# 导出并另存后执行
.\ml\.venv\Scripts\python.exe -B -X utf8 dataset/holdout.py check dataset/runs/holdout-14a/review-14a.json
```

未传进度路径只检查候选初态。退出码 2 表示未满足条件，1 表示拒绝校验，0 仅表示通过准备检查。程序不封存、不预测。后续另行人工封存，须按[预登记方案](PLAN-14A.md)重新验证摘要与授权依据。全量复核后按实际分布统计，不应用拟标配额限制人工判断。

### 本机审计与重放

仅本机保有固定拟稿及清单。先运行 `python -B dataset/holdout_lock.py` 在独立目录锁定版本，再以已有 ML 虚拟环境执行 `dataset/holdout.py build`。两步仅允许创建或逐字节复核现有文件。拟稿每行一篇，〔类型:片段〕提供提及位置，P 为人名，N 为机构，D/U/L/Q 分别表示四种项目状态。用批次和原文摘要前缀排序并生成中性 ID。拆分后由原 checks.check_row 和额外码点、UTF-16、离线分词检查校验。只读取本地 tokenizers 词表及文件校验和。源码、答案、带正文的页面、个人记录、截图与备份不得加入 Git。

freeze.json 记录原批次、复核、切分、模型和部署配置摘要。manifest.json 记录候选及词元检查。isolation.json 给出检查文件、缺失项、相交类型和每篇最接近的旧 ID。沿用原始字面量、NFKC 折叠去空白、实体占位骨架及双向 SequenceMatcher；静态演示文件仅能检查可见字面量、已知名称和近似骨架，另核对文件全文中的候选名称。进度日志只取 13D 及以前。缺失历史不自动放行，动态拼接、未留档和语义同源仍须人工排除。备份不含模型、个人答卷和密钥，恢复到另一机器可独立盲审，完整版本核验需原工程及本地历史材料。

## 08D 训练和开发语料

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
