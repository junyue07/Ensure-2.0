# 08B 教育科研合成文本

[离线复核 24 条](batch-01/review.md) · [标注规范 v0.2](ANNOTATION.md) · [统计和近似文本对](batch-01/report.json)

本目录只依赖 Python 3.10+ 标准库。首批 240 条全部为合成待复核候选。姓名、机构和项目均为虚构组合，偶有重名不指向现实对象。学号只用于区分语境和验证格式，邮箱只用示例域。未使用生产数据、检测器输出或模型。没有正式数据切分。

## 本地复跑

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
