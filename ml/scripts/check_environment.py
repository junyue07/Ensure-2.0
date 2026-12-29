"""CUDA 实算与独立的小网络更新检查，不接受 CPU 回退。"""
import platform

from runtime import configure, report, require_cuda


def main():
    configure()
    import torch
    import transformers

    device = require_cuda()
    props = torch.cuda.get_device_properties(device)
    free, total = torch.cuda.mem_get_info(device)
    result = {
        "python": platform.python_version(), "project_venv": True,
        "torch": torch.__version__, "transformers": transformers.__version__,
        "cuda_runtime": torch.version.cuda, "cuda_available": torch.cuda.is_available(),
        "cudnn_available": torch.backends.cudnn.is_available(),
        "cudnn_version": torch.backends.cudnn.version(), "gpu": props.name,
        "capability": torch.cuda.get_device_capability(device),
        "total_MiB": total / 2**20, "free_MiB": free / 2**20,
        "bf16_native": torch.cuda.is_bf16_supported(including_emulation=False),
    }
    if not result["cudnn_available"] or not result["cudnn_version"]:
        raise RuntimeError("cuDNN 不可用")
    for dtype in (torch.float32, torch.float16, torch.bfloat16):
        if dtype == torch.bfloat16 and not result["bf16_native"]:
            result["bfloat16"] = False
            continue
        x = torch.tensor([[1, 2], [3, 4]], dtype=dtype, device=device)
        product = x @ x
        if product.device != device or product.dtype != dtype or product.tolist() != [[7, 10], [15, 22]]:
            raise RuntimeError(f"{dtype} CUDA 矩阵运算异常")
        result[str(dtype).split(".")[-1]] = True

    torch.manual_seed(42)
    net = torch.nn.Sequential(torch.nn.Linear(8, 16), torch.nn.ReLU(), torch.nn.Linear(16, 2))
    net.to(device)
    optimizer = torch.optim.SGD(net.parameters(), lr=0.01)
    before = net[0].weight.detach().clone()
    features = torch.randn(4, 8, device=device)
    targets = torch.tensor([0, 1, 1, 0], device=device)
    loss = torch.nn.functional.cross_entropy(net(features), targets)
    if loss.device != device or not torch.isfinite(loss):
        raise RuntimeError("CUDA loss 异常")
    loss.backward()
    for param in net.parameters():
        if param.grad is None or not torch.isfinite(param.grad).all() or not param.grad.any():
            raise RuntimeError("小网络梯度异常")
    optimizer.step()
    if torch.equal(before, net[0].weight) or not torch.isfinite(net[0].weight).all():
        raise RuntimeError("参数更新异常")
    result.update(device=str(device), loss=loss.item(), finite_gradients=True, updated=True)
    report("environment", result)


if __name__ == "__main__":
    main()
