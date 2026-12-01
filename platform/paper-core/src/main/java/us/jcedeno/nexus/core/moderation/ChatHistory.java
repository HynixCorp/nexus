package us.jcedeno.nexus.core.moderation;

import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import us.jcedeno.nexus.proto.v1.ModerationChatLine;

final class ChatHistory {
    private final ConcurrentHashMap<UUID, ArrayDeque<ModerationChatLine>> visible = new ConcurrentHashMap<>();
    private final int limit;

    ChatHistory(int limit) {
        this.limit = limit;
    }

    void join(UUID player) {
        if (limit > 0) visible.put(player, new ArrayDeque<>(limit));
    }

    void quit(UUID player) {
        visible.remove(player);
    }

    void record(ModerationChatLine line, Iterable<UUID> viewers) {
        for (UUID viewer : viewers) {
            visible.computeIfPresent(viewer, (id, lines) -> {
                if (lines.size() == limit) lines.removeFirst();
                lines.addLast(line);
                return lines;
            });
        }
    }

    List<ModerationChatLine> snapshot(UUID viewer) {
        var result = new java.util.ArrayList<ModerationChatLine>(limit);
        visible.computeIfPresent(viewer, (id, lines) -> {
            result.addAll(lines);
            return lines;
        });
        return List.copyOf(result);
    }

    void clear() {
        visible.clear();
    }
}
