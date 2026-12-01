package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.FutureTask;

/** Bounded transcript context for one application-managed Live Pro session. */
final class LiveProDelegation {
    interface Backend { ObjectNode respond(JsonNode request) throws IOException; }

    static final String INSTRUCTIONS = """
        Work through the latest delegated voice request carefully. The transcript may contain errors,
        partial phrases, and later corrections. Ask for clarification if needed.
        Give the conclusion and any essential caveat in the user's language, in plain spoken text
        of at most 380 UTF-8 bytes, followed by a visual only if requested by the instructions.
        Keep URLs and formatting out of the spoken text.
        """;
    private static final int TURN_LIMIT = 24;
    private static final int TURN_CHARS = 2400;
    private static final int SEEN_LIMIT = 256;
    private final Deque<Turn> transcript = new ArrayDeque<>();
    private final Set<String> seen = new LinkedHashSet<>();
    private final String key, zone, model;
    private long userRevision;
    private long dispatchedRevision = -1;
    long lastUserFragmentNanos;
    Task active;

    LiveProDelegation(String key, String zone, String model) {
        this.key = key;
        this.zone = zone;
        this.model = model;
    }

    private static final class Turn {
        final String role;
        final StringBuilder text = new StringBuilder();
        long end = -1;
        Turn(String role) { this.role = role; }
    }

    static final class Task {
        final String id;
        final long offset, created, userRevision;
        FutureTask<Void> work;
        String replyEventId;
        ObjectNode result;
        Task(String id, long offset, long created, long userRevision) {
            this.id = id;
            this.offset = offset;
            this.created = created;
            this.userRevision = userRevision;
        }
    }

    void capture(String role, JsonNode event) {
        String delta = event.path("delta").asText();
        if (delta.isEmpty()) return;
        // Voice timing is useful for turn boundaries. Arrival order is authoritative for fragment text.
        long start = event.path("start_ms").asLong(-1), end = event.path("end_ms").asLong(-1);
        Turn turn = transcript.peekLast();
        if (turn == null || !turn.role.equals(role) || (turn.end >= 0 && start > turn.end + 2000)) {
            if (transcript.size() == TURN_LIMIT) transcript.removeFirst();
            turn = new Turn(role);
            transcript.addLast(turn);
        }
        int length = Math.min(delta.length(), TURN_CHARS);
        turn.text.append(delta, 0, length);
        if (turn.text.length() > TURN_CHARS) turn.text.delete(0, turn.text.length() - TURN_CHARS);
        turn.end = Math.max(turn.end, end);
        if (role.equals("user") && !delta.isBlank()) {
            userRevision++;
            lastUserFragmentNanos = System.nanoTime();
        }
    }

    Task begin(String id, long offset) {
        if (!seen.add(id)) return null;
        if (seen.size() > SEEN_LIMIT) seen.remove(seen.iterator().next());
        if (userRevision == dispatchedRevision || (active != null && active.userRevision == userRevision)) return null;
        cancel();
        active = new Task(id, offset, System.nanoTime(), userRevision);
        return active;
    }

    ObjectNode request(boolean webSearch, String instructions) {
        var turns = new ArrayList<>(transcript);
        int last = turns.size() - 1;
        while (last >= 0 && (!turns.get(last).role.equals("user") || turns.get(last).text.toString().isBlank())) last--;
        if (last < 0) return null;
        ObjectNode request = ModelGateway.JSON.createObjectNode().put("provider", "openai").put("model", model)
                .put("chatMode", "pro").put("apiKey", key).put("timeZone", zone)
                .put("webSearch", webSearch).put("system", instructions);
        var messages = request.putArray("messages");
        for (Turn turn : turns.subList(0, last + 1)) {
            String content = turn.text.toString().strip();
            if (content.isEmpty() || (messages.isEmpty() && !turn.role.equals("user"))) continue;
            messages.addObject().put("role", turn.role).put("content", content);
        }
        dispatchedRevision = userRevision;
        return request;
    }

    void cancel() {
        if (active != null && active.work != null) active.work.cancel(true);
        active = null;
    }
}
