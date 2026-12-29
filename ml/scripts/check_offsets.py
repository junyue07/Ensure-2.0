"""检查 Fast Tokenizer 的码点偏移、未知词和特殊位置，并在 GPU 上实跑编码器。"""
from fixtures import IGNORE, align, encode
from runtime import configure, load_model, model_info, report, tokenizer

CASES = ("普通中文，句号。", "中文BERT混合 2026！", "甲🧭乙𠀀丙", " 甲\t乙\n丙 ",
         "甲🧭🧭乙", "甲[UNK]乙")


def inspect(fast, text):
    item = encode(fast, text)
    labels = align(text, (), item)
    rows = []
    for i, (start, end) in enumerate(item["offset_mapping"]):
        token = fast.convert_ids_to_tokens(item["input_ids"][i])
        if labels[i] == IGNORE:
            if (start, end) != (0, 0):
                raise ValueError("特殊位置偏移异常")
            continue
        # Fast Tokenizer 以原文码点标出未知字符，不能按 token 字面长度逆推。
        source = text[start:end]
        if token != fast.unk_token and token.removeprefix("##") != source.lower():
            raise ValueError(f"分词和原文不一致 {token!r} {source!r}")
        rows.append((token, start, end, source))
    if "".join(row[3] for row in rows) != "".join(text.split()):
        raise ValueError("非空白原文未得到完整映射")
    return rows


def main():
    configure()
    import torch
    from transformers import AutoModel

    fast = tokenizer()
    data = {text: inspect(fast, text) for text in CASES}
    if not any(row[0] == fast.unk_token and row[3] != "[UNK]"
               for rows in data.values() for row in rows):
        raise RuntimeError("缺少真实未知词样例")
    model = load_model(AutoModel).eval()
    batch = fast("中文分词验证。", return_tensors="pt").to(model.device)
    with torch.inference_mode():
        hidden = model(**batch).last_hidden_state
    if (not hidden.is_cuda or not torch.isfinite(hidden).all()
            or hidden.shape != (*batch.input_ids.shape, model.config.hidden_size)):
        raise RuntimeError("CUDA 编码器输出异常")
    report("offsets", {**model_info(model), "tokenizer": type(fast).__name__,
                       "shape": list(hidden.shape), "offsets": data})


if __name__ == "__main__":
    main()
