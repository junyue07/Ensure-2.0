# 11A 本地部署与 Java 对照约定

11B 的 [Java 运行和复验说明](../ensure-inference/README.md) 使用上述阶段冻结的两张图。在仓库根目录运行 `ml/.venv/Scripts/python.exe ml/scripts/java_dev_reference.py`，逐篇从原文生成对照并核对 10C 结果，再独立计算人工边界分类。仅写入本地 `ml/runs/onnx-11b/dev-reference.json`。Java 演示不读取开发集或调用 Python。

## 固定资源

启动前按 [操作说明](README.md) 执行完整性检查。根目录 `models/manifest.json` 记录 10C 基线、来源实验与提交、原始 safetensors 和部署文件的 SHA-256、版本及真实张量签名。目录 `ner/` 与 `context/` 各有独立词表和分词器。应同时保留分词器 JSON、词表、特殊标记配置以及 G 的 `added_tokens.json`。清单用于检查完整性，发布时还需通过可信渠道交付清单。

两张 CPU FP32 图均为 opset 17。动态批大小 B 和动态序列长度 L。三个输入均为 int64[B,L]。按名称绑定 input_ids、attention_mask、token_type_ids。单句分段编号全零，右补齐用 PAD 0，掩码有效位置为 1。最大业务长度 128 含 CLS 及 SEP，预处理时超限报错，禁止静默截断。NER 输出 logits[B,L,7]，G 输出 logits[B,4]。图外计算 Softmax，不重复处理图内注意力的归一化。标签编号是各目录 labels.json 的零基数组位置。

## 原文、分词与边界

- 按 Fast Tokenizer 的 tokenizer.json 配置处理原文。保留连续空白、大小写及全角符号。分词器跳过的字符仍计入原文下标。UNK 可能覆盖多个码点，不能用 token 字符串长度推算边界。
- [跨语言样本](tests/fixtures/java-parity.json) 单条 NER，分类按该篇预测项目顺序组成一批。每个输入含原文或标记后正文、tokens、三个张量、offset_mapping、utf16_offsets、逐类 logits 和 scores。数组下标是 Token 序号，含特殊位置。分数为未校准的 Softmax。结果来自本地 Python ONNX Runtime，保留实际错误，不能当人工标注。
- 两种区间均左闭右开。offset_mapping 按 Unicode 码点，utf16_offsets 按 Java String 代码单元。Java 用 `text.offsetByCodePoints(0, start)` 和同样计算的 end 做 substring。一个补充平面字符占两个 UTF-16 单元。NER 区间相对原文，分类分词偏移相对替换后的输入。context 中的 entity_index 指向原文实体数组。
- 每个 NER 位置分别保留 argmax_bio 和 constrained_bio。约束路径跳过空区间，跳过的位置用 O 占位。原文中真正有宽度的 UNK 参与解码。对其余位置按原始 logits 累加，用双精度累加得分。起点禁用 I，I-X 仅接在同类 B-X 或 I-X 后。父状态和终态同分均取较小编号。按路径恢复原文实体。
- 仅对预测 PROJECT 逐次构造输入。拒绝原文含保留标记的情况。用 `[E1][MASK][/E1]` 仅替换目标码点区间，保留其他同名提及。三个 ID 依次为 21128、103、21129。G 词表与嵌入行数均为 21130，隐藏维度 768。按 logits 最大值判定状态，同分取低编号。未识别到项目时跳过分类。公开状态不授予访问权限。

## 复验口径

`java_fixtures.py` 只在 runs 中重新生成候选对照，避免改写已提交的参考值。比较时先核对模型摘要、分词及偏移，再核对输出与最终实体。浮点按 `abs(actual-reference) <= 1e-4 + 1e-4 * abs(reference)` 判定，另报以 `max(abs(reference),1e-12)` 为分母的相对误差。近零元素的相对误差可能较大。NaN、Inf、标签、边界及状态差异单独检查。形状矩阵和开发集 logits 包含补齐位置，正文 Token 一致率排除零宽位置。完整级联只接收原文，人工区间仅用于独立分类参照。

## 本机复验记录

两端均为 CPU FP32。每个模型验证批量 1、2、4、8、16 与长度 8、16、32、64、128 的笛卡尔积。50 组全部通过，所有 argmax 相同，非有限值为零。开发集的 3,099 个有效 Token、94 篇实体与级联结果、72 次独立分类预测一致。约束 PROJECT F1 为 96.50%，人工边界分类正确 60/72，联合 F1 为 79.72%。NER 最大相对误差 5.20% 对应接近零的 logit，绝对误差仅 8.73e-7。

| 开发集输出 | 最大绝对误差 | 平均绝对误差 |
|---|---:|---:|
| NER logits | 3.79e-5 | 5.64e-7 |
| 人工边界 G logits | 3.99e-6 | 5.72e-7 |
| 级联 G logits | 3.52e-6 | 5.77e-7 |
| 级联 G 分数 | 8.34e-7 | 1.01e-7 |

性能测试中断后按相同设置重测两个后端，保留本地首轮 PyTorch 记录。报告采用恢复后的完整测量。单项目单篇级联 P50 为 PyTorch 51.46 ms、ORT 26.45 ms，批量 16 双项目吞吐量分别为 51.24 和 45.87 篇/秒。峰值工作集分别为 1135.71 和 1325.26 MiB。批量与系统负载影响结果。
