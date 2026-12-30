# 中文 BERT 本地实验

## 11A ONNX 部署准备

固定 09B 第 4 轮 NER 和 10B G 第 5 轮，种子均为 42。依赖 10C 的本地参考摘要。仓库根目录执行以下命令。已生成部署目录时跳过首次导出，直接执行检查。所有命令使用原有虚拟环境。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -I -m pip --isolated --require-virtualenv install --only-binary=:all: --index-url https://pypi.org/simple -c ml/requirements.txt -r ml/requirements-onnx.txt
& $py -I -m pip check
& $py -B -X utf8 ml/scripts/export_onnx.py
& $py -B -X utf8 ml/scripts/export_onnx.py --check
& $py -B -X utf8 ml/scripts/validate_onnx.py
& $py -B -X utf8 ml/scripts/java_fixtures.py
& $py -B -X utf8 ml/scripts/benchmark_onnx.py
& $py -B -X utf8 -m unittest discover -s ml/tests
python -B -X utf8 -m unittest discover -s dataset
```

- [部署与跨语言约定](onnx-deployment.md)说明输入输出、区间和外部解码。首次导出在临时目录完成检查，再发布至仓库根目录 `models/`。已有目录不会被覆盖。检查入口只读取部署资源。禁止同时安装 CPU 与 GPU 版 ONNX Runtime。
- 本地结果位于 `ml/runs/onnx-11a/`。形状矩阵、逐项差异及开发集指标见 `parity.json`，两端的原始业务结果见 `predictions.json`。验证脚本不训练模型。脚本按顺序运行，避免性能测量期间并发推理。
- `benchmark_onnx.py` 分别启动独立的 Windows 子进程。中断时用参数 `torch` 或 `ort` 重跑对应后端，再用 `report` 校验完整性并汇总至 `benchmark.json` 和 `benchmark.md`。每组预热 8 批，测量 100 批。P99 为升序第 99 个值，尾部估计对负载敏感。输入为固定的 17、16、18 token 短文本，按篇统计。无项目场景不调用分类器。工作集包括 Python、共用的 PyTorch 预处理和模型运行时，不能直接推算 Java 内存或网关吞吐量。

## 10C 联合推理与离线诊断

沿用 09B、09C、10A 和 10B 的本地产物及既有绘图环境，无训练步骤。仓库根目录运行以下命令。性能脚本建议单独运行，避免其他计算争用 GPU。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -B -X utf8 ml/scripts/evaluate_joint.py
& $py -B -X utf8 ml/scripts/position_joint.py
& $py -B -X utf8 ml/scripts/benchmark_joint.py
& $py -B -X utf8 ml/scripts/report_joint.py
& $py -B -X utf8 ml/scripts/plot_joint.py
& $py -B -X utf8 ml/scripts/predict_joint.py --decoder bio --method G --text "星河计划已对外公开，而云帆工程尚未发布。"
```

- `ml/src/joint_model.py` 仅接收正文和推理选项。raw 沿用原始 BIO，bio 使用无训练参数的约束解码。F 标记目标，G 隐藏目标名。按原文码点回填，保留人名与机构。空白、标记冲突、超过 128 token、模型异常会抛错，不以空结果代替失败。
- 评估先比对 94 篇开发原文的冻结摘要、原有预测及指标。A/B 只提供人工项目边界，C/D 从原文走原始解码，E/F 走约束解码，各自依次配 F/G。固定种子 42。每个项目须在同一文本上精确命中区间和公开状态。条件分类只以正确区间为分母。严格区间多报包含边界错误，另统计与真项目无交集的多报。
- 产物位于 `ml/runs/joint-10c/`。先看 `experiment-report.md`、`error-propagation.md` 和 `reference.json`。位置按人工区间统计，五种子只做重复观测描述。位置诊断只移动白名单中完整独立分句，替名则只对调两个名称，状态留在原语义槽。G 仍能看到另一个名称。对照见 `diagnostics/pending.json` 和 `position-review.md`，已有复核编辑受到保护，未计入正式指标。
- S1 至 S4 只模拟项目区间遮蔽。S3 仅保留 G 原判已公开且分数达到预设阈值的项目。漏检与未覆盖部分无法通过阈值修复。公开状态不授予权限，全文遮蔽未与 Java STRICT 做等价验证。基准以文本为批单位，测量独立 NER、独立分类和完整级联，按预测项目数分桶，本地耗时不代表网关吞吐量。

## 10B 目标项目公开状态分类

使用 09A 原始预训练权重、09C 绘图环境与 10A 的本地输出。[实验口径与结果](context-plan.md)及[冻结配置](configs/context-10b.json)说明三种输入、硬标签处理与统一预算。以下命令在仓库根目录执行。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -B -X utf8 ml/scripts/train_context.py
& $py -B -X utf8 ml/scripts/analyze_context.py
& $py -B -X utf8 ml/scripts/plot_context.py
& $py -B -X utf8 ml/scripts/challenge_context.py
& $py -B -X utf8 ml/scripts/report_context.py
& $py -B -X utf8 ml/scripts/predict_context.py --method G --text "星河计划已对外公开，而云帆工程尚未发布。" --target 0 4 --target 11 15
```

首次训练要求 `ml/runs/context-10b/` 不存在。先核对 10A 数据与原始区间、归属及摘要。训练采用独立随机流生成提及排列，按方法和种子保存配置、历史、最佳与末轮指标、预测和错误。15 次实验均重载最佳模型复算，长期保留 E、F、G 各自种子 42 的 `best/`。训练秒数仅统计同步后的更新循环，另记含评估、保存和重载的总运行时间。

已有结果可直接执行统计、绘图、报告或推理入口。挑战清单已有时禁止覆盖。推理支持重复指定 `--target`，区间为原文 Unicode 码点左闭右开，超长拒绝截断。只从本地参考模型读取参数，无需输入标签。Softmax 为未校准分数。

## 10A 目标项目公开状态数据与规则诊断

需要 09A 离线分词器、09B 的原始切分和 09C 绘图依赖。仓库根目录执行以下命令。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -B -X utf8 ml/scripts/context_10a.py
& $py -B -X utf8 ml/scripts/context_report.py
& $py -B -X utf8 -m unittest discover -s ml/tests
python -B -X utf8 -m unittest discover -s dataset
```

- 两个入口只更新本地 `ml/runs/context-analysis-10a/` 的相应产物。第一个核对切分清单和每个原始区间，逐次导出 PROJECT 提及、分布、训练集偏差及开发集预测与评估。第二个从 JSON 生成 `analysis-report.md` 和中文图。没有训练步骤。
- 标签编号按 DISCLOSED、UNDISCLOSED、PLANNED、UNKNOWN 从零递增。区间始终相对未标记正文，目标标记保留原文码点。仅在内存副本注册两个特殊 token，词表大小和编号见 `distribution.json`。只有正文或按区间构造的输入可用于预测，元数据用于追踪和统计。文本公开状态独立于访问授权。
- 关键词和语料偏差只从训练集分析。多数类同票按编号选取。B 只读原文，C、D 用目标两侧窗口或最近标点与转折词限定的分句，去掉目标名称。固定规则及冲突顺序见 [context_rules.py](src/context_rules.py)。判定不明时回退 UNKNOWN。风险分母是对应真实类别的提及数，零分母记为未定义。
- 10A 只生成数据、规则诊断与方案副本。10B 训练由独立入口显式执行。

## 09C 基线比较、稳定性与遮蔽模拟

依赖下方 09A 环境、原始预训练权重、09B 完整本地运行目录和相同切分。绘图是可选依赖。在仓库根目录执行：

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -I -m pip --isolated --require-virtualenv install --only-binary=:all: --index-url https://pypi.org/simple -c ml/requirements.txt -r ml/requirements-plots.txt
& $py -I -m pip check
& $py -B -X utf8 ml/scripts/run_09c.py
& $py -B -X utf8 ml/scripts/analyze_09c.py
& $py -B -X utf8 ml/scripts/plot_09c.py
```

- 首个实验脚本要求 `ml/runs/ner-analysis-09c/` 尚不存在。它复用 09B 评估器，在同一次前向中记录 logits。逐条核验原始预测、错误清单和评分，通过后复用种子 42。约束解码只允许同类 B 或 I 后接 I，跳过特殊位置，无训练参数。保持原模型不变。
- 另外四个种子各自从预训练权重开始，复用原始训练循环和原始解码，按开发集 Micro-F1 选模。每次保留配置、五轮历史、最佳指标与预测，临时权重通过重载核对后释放。统计包括全部五次，标准差分母为 4。训练计时只包含训练循环，峰值显存为 PyTorch 分配器口径。
- 后两个脚本可独立重跑，不重新训练。分析读取配对预测并使用原始元数据分组。固定词尾复用 `dataset/diagnose.py`。标点规则只提取成对引号或书名号内的原文。报告 `experiment-report.md` 给出分母和分组约定，`error-analysis.md` 给出每条错误及归因。区间模拟不代表线上脱敏效果。图表保存于 `figures/`，输出 SVG 路径和 300 dpi PNG，需可用的中文字体。

## 09B 命名实体识别基线

先完成下方 09A 安装与下载，保留原有 `split-08d` 和两份最新复核文件。以下命令在仓库根目录执行，首次生成切分时使用空目录。已有切分时跳过第一条 Python 命令，训练入口会用原切分工具只读重算并核对全部产物。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
python -B -X utf8 dataset/split.py --seed 42 --review1 dataset/runs/review-batch-01-next.json --review2 dataset/runs/review-batch-02-next.json --out dataset/runs/split-09b
& $py -B -X utf8 ml/scripts/train_ner.py --check-only
& $py -B -X utf8 ml/scripts/train_ner.py
& $py -B -X utf8 ml/scripts/predict_ner.py --text "科研项目《霁光航标》获批。"
& $py -B -X utf8 ml/scripts/predict_ner.py --demo
```

- 训练入口逐 ID 比较两次切分。检查批次、复核数量、泄漏、原文码点、完整分词长度及 BIO 往返。任何异常停止训练。输入只取正文。PERSON、ORGANIZATION、PROJECT 按固定七标签监督，其他位置标 O，自动特殊位置和动态补齐标 -100。学号、邮箱与披露状态不作为分类目标。若超过 128，按全量最长序列提高预算，超过模型位置上限拒绝截断。
- [固定配置](configs/ner-baseline.json)使用全参数 AdamW，FP16，种子 42 固定 Python、NumPy、PyTorch、CUDA 和数据加载器。启用确定性算法，关闭 cuDNN 自动调优，跨硬件或软件版本不保证逐位一致。预检使用最长训练样本补齐到预算长度，释放预检模型后重新设种子。显存不足时预检从 8×2 依次改为 4×4、2×8。每组按有效 token 总数归一，尾组保留。每轮 25 次更新，共 125 次，前 13 次线性预热，此后线性衰减。记录本轮最后一次更新使用的学习率。
- 每轮在全部开发样本上以 FP32 推理。孤立或类型不匹配的 I 计为非法转移并按该类型 B 解码，不参考答案。只接受样本 ID、类别、起点、终点全匹配。P、R 或 F1 分母为零时记零。micro-F1 严格提升才保存。重载分词器和最佳权重，逐条核对开发集实体、非法转移和指标。
- 结果仅保存在 `ml/runs/ner-baseline/`。其中 `best/` 可通过推理脚本的 `--model` 独立指定。配置、历史、评分、预测、错误记录及报告均留在本机。重跑请通过 `--run` 指定新名称。演示文本仅用于观察原始输出，不参与模型选择。正式独立测试集尚未构建。

## 09A 本地中文 BERT 验证

独立的 Windows x64 工程。只使用四条虚构文本和满长夹具，不读取训练集、开发集或复核记录，不写训练权重。Maven、Java 代理与标准库数据工程均不加载此环境。

### 安装与复跑

在仓库根目录以 PowerShell 运行。需要 Python 3.13.2 和已有的兼容 NVIDIA 驱动。无需激活虚拟环境、配置 PATH、安装独立 CUDA Toolkit 或 cuDNN。安装和首次下载需要联网，任一步报错请先停止并排查。

```powershell
python -B ml/scripts/install.py
$py = '.\ml\.venv\Scripts\python.exe'
& $py -m pip check
& $py -X utf8 ml/scripts/download_model.py
```

安装脚本只向 `ml/.venv` 安装二进制包。先从 PyTorch 官方 cu118 源安装 `torch==2.7.1+cu118`，再从官方 PyPI 按 [版本清单](requirements.txt) 补齐依赖。清单再次限定 CUDA 构建号。驱动报告的 CUDA 版本与 PyTorch 自带运行时版本分别查看。

模型取自 [google-bert/bert-base-chinese](https://huggingface.co/google-bert/bert-base-chinese/tree/8f23c25b06e129b6c986331a13d8d025a92cf0ea)，固定 revision 为 `8f23c25b06e129b6c986331a13d8d025a92cf0ea`。只下载配置、分词器、词表和一份 safetensors 权重。已有文件先校验 Git blob ID 或 LFS SHA-256，摘要不符时停止。新文件通过校验才改名。

以下命令可断网逐条执行。加载仅使用本地文件，禁用远程代码。两次模型加载在独立进程中进行，GPU 不可用时验证失败。

```powershell
& $py -X utf8 ml/scripts/download_model.py --offline
& $py -X utf8 ml/scripts/check_environment.py
& $py -X utf8 ml/scripts/check_offsets.py
& $py -B -X utf8 -m unittest discover -s ml/tests
& $py -X utf8 ml/scripts/smoke_ner.py
python -B -X utf8 -m unittest discover -s dataset
```

### 结果判读

成功运行会在本地 `ml/runs/` 更新三份 JSON。以本次进程退出状态为准，失败时上次的文件可能仍在。

- `environment.json` 记录版本、可用显存、计算能力、cuDNN、矩阵实算及小网络更新。BF16 同时检查原生能力和实际运算。
- `offsets.json` 记录基础 BERT 的参数量、隐藏维度、CUDA 前向输出形状及每条样例的 token、起止码点与原文切片。
- `smoke.json` 记录带新分类头的七标签模型。分类头随机初始化的加载提示符合预期。固定种子 42，AdamW 学习率 2e-5，FP16 自动混合精度与梯度缩放，单进程加载。优先 batch 4，仅 CUDA 显存不足时按 2、1 重试并记录。10 步均检查有限 loss、有效梯度、优化器步数与分类头参数变化。首末 loss 取第 1、10 步更新前的值，平均耗时包含首步初始化、数据搬运和检查，两端同步 CUDA。额外一步每条含 126 个正文 token 与两个特殊 token，独立记录显存峰值。已分配和保留显存均为 PyTorch 分配器口径，单位 MiB。数值受机器负载影响，仅验证训练可运行。

### 偏移约束

沿用[原文码点左闭右开规范](../dataset/ANNOTATION.md)。仅对 PERSON、ORGANIZATION、PROJECT 使用 BIO，加 O 共七类，公开状态不参与。夹具逐项校验原文切片，起止或覆盖不完整直接报错。自动加入的特殊 token 和 padding 标签为 -100。

实测 `甲🧭乙𠀀丙` 中两个补充平面字符各占一个码点。`甲🧭🧭乙` 中两个 Emoji 合成一个覆盖 [1,3) 的 [UNK]，无法精确标出其中一个。大写 BERT 也可能整体成为未知词。空白被跳过，数字可拆为多个子词。带原文区间的未知词不能按 token 字面长度反推偏移，也不能当成 padding。这里只验证合成夹具，未实现正式预处理或模型评估。
