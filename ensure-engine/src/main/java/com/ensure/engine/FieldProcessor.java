package com.ensure.engine;

import com.ensure.contracts.FieldProcessingResult;
import com.ensure.contracts.ProcessingStatus;
import com.ensure.contracts.TextCandidate;

import java.util.List;
import java.util.concurrent.CompletableFuture;

@FunctionalInterface
public interface FieldProcessor {
    /** 每个响应调用一次。实现应尽快返回，收到取消信号时停止未完成的工作。 */
    CompletableFuture<List<FieldProcessingResult>> process(String requestId, List<TextCandidate> candidates);

    /** 路由为已匹配的配置路径，不包含客户端的查询参数或认证声明。 */
    default CompletableFuture<List<FieldProcessingResult>> process(String requestId, String route,
                                                                    List<TextCandidate> candidates) {
        return process(requestId, candidates);
    }

    /** 尚未接入识别服务时，显式启用保护的路由统一隐藏选定字段。 */
    static FieldProcessor hideAll() {
        return (id, items) -> CompletableFuture.completedFuture(items.stream()
                .map(item -> new FieldProcessingResult(item.itemId(), ProcessingStatus.HIDE, null))
                .toList());
    }
}
