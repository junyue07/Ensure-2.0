# 14B 人工定稿封存及离线重放

[预登记 v1](../../dataset/PLAN-14A.md) 固定 ONNX 11A.1 的 09B NER 和 10B G，均为 seed 42。主路径采用约束解码，未按结果换用原始解码。模型与分词器由 14A 清单锁定。为保持原始文件清单，本工具与测试独立于原 ML 源码及历史比对目录。

## 只读核对

在保有本机材料的项目根目录用 PowerShell 7 执行。代码仓库不包含留出文本、金标、个人进度、逐条预测或权重。

```powershell
.\ml\.venv\Scripts\python.exe -B -X utf8 dataset/seal14.py verify --sha256 491eb70277f521c9e6442cf2cad23fd77bdf84697207e61ee7c14bdeb140cd79
.\ml\.venv\Scripts\python.exe -B -X utf8 ml/holdout14/run.py replay
```

- 原件在 `dataset/runs/holdout-14a/review-14a.json`。封存前用 `seal14.py backup` 在同级 holdout-14b-backup 独占备份并比对原件。14A 的 check 只看复核条件，输出中的“尚未封存”仅适用于原始工具。实际封存以 14B 的 verify 为准。
- 经授权由 `seal14.py seal` 在 `dataset/runs/holdout-14b/` 原子发布 inputs、targets、gold 和 manifest。只使用已确认的最终裁定。再次执行仅验证，冲突即停止。摘要用于核对一致性，不能证明无人篡改。
- 首轮 `run.py run` 已完成。程序先独立验证封存，再创建唯一的 `ml/runs/holdout-14b/`，保留运行环境、工具摘要及首轮输出。预测只接收正文。人工区间仅在主预测文件关闭后供 oracle 对照使用，评分在全部预测落盘后读取金标。无输出或结构异常会中止，禁止丢样或重跑。
- 已有目录不再启动推理。若仅报告生成中断，`run.py report` 可从完整首轮预测补齐缺失报告。缺失 completed 或存在 interruption 时保留现场，检查已写记录，禁止自动续跑。日常用 replay 从磁盘重新计分并逐字节比对汇总、错例和报告。报告在运行目录的 report.md。

## 独立合成留出集结果

60 篇全部人工确认，修改拟标 3 篇、初判后修正 9 篇，两个计数独立。四类状态依次为 13、14、14、15。严格按文本、类别、码点半开区间匹配。联合评价还要求状态一致。

|路径|TP|FP|FN|F1|
|---|---:|---:|---:|---:|
|固定词尾，仅项目|0|6|56|0.00%|
|引号，仅项目|2|6|54|6.25%|
|原始 NER Micro|64|22|17|76.65%|
|约束 NER Micro|63|21|18|76.36%|
|原始 NER + G|26|33|30|45.22%|
|约束 NER + G|25|32|31|44.25%|

人工边界分类正确 34/56，Macro-F1 60.85%。主路径精确定位 39/56，其中 25/39 判断状态正确。双项目整篇全对 3/16。开发集参与过选模，独立合成留出集也不能代表生产数据。没有预置逐记录明文许可，故不计算业务遮蔽和交付指标。

## 离线测试

```powershell
.\ml\.venv\Scripts\python.exe -B -X utf8 -m unittest discover -s dataset
.\ml\.venv\Scripts\python.exe -B -X utf8 -m unittest discover -s ml/tests
.\ml\.venv\Scripts\python.exe -B -X utf8 -m unittest discover -s ml/holdout14
```
