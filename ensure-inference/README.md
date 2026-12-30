# 11B Java 本地推理

## 运行

在仓库根目录使用 JDK 21、Maven 3.9.x 和 Windows x64。首次构建从 Maven Central 获取依赖，默认测试不需要模型。演示需事先具备同一套可信的 [11A 部署资源](../ml/onnx-deployment.md)，包括 `models/manifest.json`、`models/ner/` 和 `models/context/`。两个模型和各自的分词文件都放在外部目录。JAR 内含 ORT 和分词器的原生库，离线首次加载时需要可写的临时目录和缓存目录。

```powershell
mvn -pl ensure-inference -am package
$env:DJL_OFFLINE = 'true'
$env:RUST_FLAVOR = 'cpu'
$env:DJL_CACHE_DIR = Join-Path $PWD 'ml/runs/onnx-11b/djl'
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$jar = 'ensure-inference/target/ensure-inference-2.0.0-SNAPSHOT.jar'
java -jar $jar --models ./models --text "星河计划已经公开，而云帆工程尚未发布。"
```

只用虚构数据演示。命令行参数可能保存在终端历史中。单篇输出 JSON 对象，多篇按输入顺序输出数组。Windows 非 UTF-8 环境下使用系统宽字符命令行，直接传入参数，避免使用参数文件。下表是同一次 `--text` 后依次传入十个独立字符串的实际结果，区间按原文码点左闭右开。项目只列预测标签，CLI 同时给出四类未经校准的 Softmax 分数。

| 合成正文 | 实体及预测 |
|---|---|
| 项目联络员林禾已提交材料。 | PERSON 林禾 [5,7) |
| 李晓峰就职于远山智能研究院。 | PERSON 李晓峰 [0,3)，ORGANIZATION 远山智能研究院 [6,13) |
| 星河计划已于上周向社会公开。 | 星河计划 [0,4) DISCLOSED |
| 项目云帆工程尚未公开。 | 云帆工程 [2,6) UNDISCLOSED |
| 远舟工程定于下周首次向公众公开。 | 远舟工程 [0,4) PLANNED |
| 星河计划已经公开，而云帆工程尚未发布。 | 星河计划 [0,4) UNDISCLOSED，云帆工程 [10,14) UNDISCLOSED |
| 今日会议议程调整，周五再讨论。 | OK，实体为空 |
| 🧭星河计划已于上周向社会公开。 | 星河计划 [1,5) DISCLOSED |
| 星河计划去年已公开，星河计划今年再次展出。 | 星河计划 [0,4) DISCLOSED，同名 [10,14) PLANNED |
| 星河计划已公开，云帆工程未公开。 | 星河计划 [0,4) UNDISCLOSED，云帆工程 [8,12) UNDISCLOSED |

两条双项目句中的首个状态都有误。保留原始错误。分类结果不得用于直接授予权限。

## 接口和资源

- 用 `new Inference(new InferenceConfig(Path.of("models")))` 构造，放入 try-with-resources。在创建两张图的会话前核对协议、标签及 SHA-256，随后检查图签名、分词偏移、特殊标记并预热。失败抛出异常并清理已创建的资源。摘要校验依赖可信清单。
- `infer(String)` 和 `inferBatch(List<String>)` 同步运行，按行号及实体序号关联结果。DJL 0.42.0 的原生偏移实测为码点。BIO 最优路径只用有宽度的原文区间。对每次 PROJECT 提及仅隐藏当前目标，标记 ID 依次为 21128、103、21129。无目标则跳过 G。分类取最大 logit，未设置授权阈值。
- 默认每批最多 16 篇、64 个项目和 10240 个右补齐后的 Token（两阶段合计）。批次超限整批返回 LIMIT_EXCEEDED。每篇最多 16384 个 UTF-16 单元，NER 和 G 每条各限 128 Token 含特殊标记。单篇超长返回 TOO_LONG，非法输入返回 INVALID_INPUT。只有 OK 且实体列表为空才表示正常未检出。原生调用出错、其他推理异常和已关闭分别为 NATIVE_ERROR、INFERENCE_FAILED 和 UNAVAILABLE。
- ORT 环境为进程单例，实例独占两组长期会话、选项和分词器。分词器串行访问，各次推理独占中间数据。临时输入张量与 Result 逐次释放，输出随 Result 释放。公平读写锁使关闭等待在途调用结束，再释放分词器、会话及选项。可重复关闭。业务接口不打印正文。

## 复验

```powershell
mvn clean verify
mvn dependency:tree
# 本地需具备 09B 切分、10C 实验和 11A 资源，只为集成测试生成参考数据
.\ml\.venv\Scripts\python.exe ml/scripts/java_dev_reference.py
mvn -pl ensure-inference -am test -Pmodels
java -cp "ensure-inference/target/test-classes;$jar" com.ensure.inference.InferenceBenchmark models
```

`-Pmodels` 缺少资源会失败。先核对分词、码点和 UTF-16 区间，再比较 logits、解码路径、原文实体、标记、分类和联合输出。原文推理不读取人工边界。离散值严格相等，浮点沿用 11A 的 atol 和 rtol 各 1e-4。

| 绝对误差（最大 / 平均） | 14 条合成对照 | 94 篇开发集 |
|---|---|---|
| NER logits | 1.16825e-5 / 7.53539e-7 | 1.26362e-5 / 7.30715e-7 |
| 级联 G logits | 1.66893e-6 / 5.07478e-7 | 2.14577e-6 / 4.94263e-7 |
| 级联 G 分数 | 3.50954e-7 / 8.33311e-8 | 7.19664e-7 / 8.18916e-8 |

14 条含 331 个有效位置、10 次目标分类。开发集 3099 个有效位置、101 个预测实体、71 个预测项目以及 72 次人工边界分类，Java 与 Python 的离散结果全部一致。以开发集标注为准，项目边界正确 69 次，F1 为 96.50%。人工边界分类正确 60/72，联合 TP/FP/FN 为 57/14/15，F1 为 79.72%。

## 独立 CPU 初测

最终构建使用 Windows x64、JDK 21.0.1、ORT CPU 1.17.3。和 11A 一样为顺序执行、算子内 6 线程、算子间 1 线程，使用相同的三条合成输入，每批重复同一文本。每组预热 8 次、实测 100 次，计时包含分词和后处理。Java 延迟单位为毫秒，按整批耗时排序取第 50、95、99 项，吞吐量按文本数除以总耗时计算。Python 列取自 11A 本地 ORT 级联记录，运行库版本、测量时点与系统负载存在差异，仅供参考。

| 项目数 | 批量 | Java P50 | P95 | P99 | Java 篇/秒 | Python P50 | Python 篇/秒 |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 0 | 1 | 11.00 | 12.38 | 13.03 | 90.09 | 11.30 | 88.17 |
| 0 | 4 | 26.39 | 29.78 | 31.99 | 149.15 | 27.16 | 146.34 |
| 0 | 8 | 46.98 | 55.38 | 56.41 | 165.66 | 48.91 | 162.09 |
| 1 | 1 | 24.89 | 26.57 | 27.16 | 40.06 | 26.45 | 36.95 |
| 1 | 4 | 59.26 | 65.36 | 66.58 | 66.95 | 62.62 | 63.19 |
| 1 | 8 | 101.12 | 109.06 | 110.84 | 79.03 | 110.93 | 71.57 |
| 2 | 1 | 32.67 | 35.20 | 36.11 | 30.71 | 34.02 | 29.25 |
| 2 | 4 | 89.09 | 96.31 | 100.38 | 44.79 | 95.64 | 41.42 |
| 2 | 8 | 158.98 | 173.34 | 181.43 | 49.93 | 173.26 | 46.02 |

JVM 启动到 main 采样点约 123 ms（RuntimeMXBean uptime），两模型校验、加载和探针共 4353.75 ms，首次单项目业务推理 44.08 ms。900 批实测和四线程 3 轮各 32 批混合推理均与各自参考结果相同。

在计时区间外用 Windows Process 的 WorkingSet64、PeakWorkingSet64、PrivateMemorySize64 观察进程，用 JVM 管理接口读已用堆和 direct 缓冲池。首次推理后工作集 1598.95 MiB，峰值 1637.71 MiB。三轮并发后分别为 1624.32、1625.87、1627.34 MiB，私有内存均为 2127.38 MiB。关闭后工作集 150.27 MiB，私有内存 395.02 MiB，关闭前后堆均为 53.96 MiB、direct 均为 0.08 MiB。进程内存还含 JVM、共享库和其他原生分配，无法由这些读数单独推算 ORT 占用。有限轮次不能证明长期无泄漏。以上不含网关开销。
