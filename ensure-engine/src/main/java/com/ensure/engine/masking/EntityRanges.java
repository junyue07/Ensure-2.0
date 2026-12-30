package com.ensure.engine.masking;

import com.ensure.contracts.SensitiveEntity;
import com.ensure.contracts.SensitiveType;
import com.ensure.contracts.TextCandidate;
import java.util.*;

/** UTF-16 下标仅供本地切片，不传出引擎。拒绝交叉或嵌套区间，避免泄露未覆盖的尾部。 */
record EntityRanges(SensitiveEntity entity, int from, int to) {
    static List<EntityRanges> resolve(TextCandidate item, List<SensitiveEntity> raw, SensitiveType declared) {
        if (raw.size() > RuleSensitiveDetector.MAX_ENTITIES) throw new IllegalArgumentException("实体数量超限");
        var sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingInt(SensitiveEntity::start).thenComparingInt(SensitiveEntity::end));
        var spans = new ArrayList<EntityRanges>();
        var ids = new HashMap<String, SensitiveEntity>();
        String text = item.originalText();
        int length = text.codePointCount(0, text.length());
        int cursor = 0, chars = 0;
        for (var entity : sorted) {
            if (!item.itemId().equals(entity.itemId()) || entity.entityId() == null || entity.entityId().isBlank()
                    || entity.start() < 0 || entity.start() >= entity.end() || entity.end() > length
                    || entity.type() == null || entity.type() == SensitiveType.UNKNOWN || entity.detectionSource() == null) {
                throw new IllegalArgumentException("非法实体");
            }
            // 先检查编号再合并相同区间，避免重复区间的别名又指向另一段文本。
            var existing = ids.putIfAbsent(entity.entityId(), entity);
            if (existing != null && !existing.equals(entity)) throw new IllegalArgumentException("实体编号冲突");
            if (entity.start() < cursor) {
                var previous = spans.getLast().entity();
                if (entity.start() == previous.start() && entity.end() == previous.end()
                        && entity.type() == previous.type()) {
                    // 重复提及只处理一次。保留模型的限制信息，两份信息矛盾时不能任选其一。
                    if (entity.project() != null && previous.project() != null
                            && !entity.project().equals(previous.project())) throw new IllegalArgumentException("状态冲突");
                    if (entity.project() != null && previous.project() == null) {
                        var old = spans.removeLast();
                        spans.add(new EntityRanges(entity, old.from(), old.to()));
                    }
                    continue;
                }
                throw new IllegalArgumentException("实体区间冲突");
            }
            int from = text.offsetByCodePoints(chars, entity.start() - cursor);
            int to = text.offsetByCodePoints(from, entity.end() - entity.start());
            if (!RuleSensitiveDetector.valid(entity.type(), text.substring(from, to))) {
                throw new IllegalArgumentException("实体格式无效");
            }
            spans.add(new EntityRanges(entity, from, to));
            cursor = entity.end();
            chars = to;
        }
        if (declared != null && (spans.size() != 1 || spans.getFirst().entity().type() != declared
                || spans.getFirst().from() != 0 || spans.getFirst().to() != text.length())) {
            throw new IllegalArgumentException("整字段识别不完整");
        }
        return spans;
    }
}
