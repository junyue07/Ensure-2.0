# 09A 本地中文 BERT 验证

独立的 Windows x64 工程。只使用四条虚构文本和满长夹具，不读取训练集、开发集或复核记录，不写训练权重。Maven、Java 代理与标准库数据工程均不加载此环境。

## 安装与复跑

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

## 结果判读

成功运行会在本地 `ml/runs/` 更新三份 JSON。以本次进程退出状态为准，失败时上次的文件可能仍在。

- `environment.json` 记录版本、可用显存、计算能力、cuDNN、矩阵实算及小网络更新。BF16 同时检查原生能力和实际运算。
- `offsets.json` 记录基础 BERT 的参数量、隐藏维度、CUDA 前向输出形状及每条样例的 token、起止码点与原文切片。
- `smoke.json` 记录带新分类头的七标签模型。分类头随机初始化的加载提示符合预期。固定种子 42，AdamW 学习率 2e-5，FP16 自动混合精度与梯度缩放，单进程加载。优先 batch 4，仅 CUDA 显存不足时按 2、1 重试并记录。10 步均检查有限 loss、有效梯度、优化器步数与分类头参数变化。首末 loss 取第 1、10 步更新前的值，平均耗时包含首步初始化、数据搬运和检查，两端同步 CUDA。额外一步每条含 126 个正文 token 与两个特殊 token，独立记录显存峰值。已分配和保留显存均为 PyTorch 分配器口径，单位 MiB。数值受机器负载影响，仅验证训练可运行。

## 偏移约束

沿用[原文码点左闭右开规范](../dataset/ANNOTATION.md)。仅对 PERSON、ORGANIZATION、PROJECT 使用 BIO，加 O 共七类，公开状态不参与。夹具逐项校验原文切片，起止或覆盖不完整直接报错。自动加入的特殊 token 和 padding 标签为 -100。

实测 `甲🧭乙𠀀丙` 中两个补充平面字符各占一个码点。`甲🧭🧭乙` 中两个 Emoji 合成一个覆盖 [1,3) 的 [UNK]，无法精确标出其中一个。大写 BERT 也可能整体成为未知词。空白被跳过，数字可拆为多个子词。带原文区间的未知词不能按 token 字面长度反推偏移，也不能当成 padding。这里只验证合成夹具，未实现正式预处理或模型评估。
