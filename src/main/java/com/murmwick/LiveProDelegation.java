package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Bounded transcript context for one application-managed Live Pro session. */
final class LiveProDelegation {
    interface Backend { ObjectNode respond(JsonNode request) throws IOException; }

    static final String INSTRUCTIONS = """
        Work through the latest delegated voice request carefully. The transcript may contain errors,
        partial phrases, and later corrections. Use the latest values and units after a correction.
        Verify the calculation against these values before answering.
        Ask for clarification if an essential number or unit is unclear.
        Lead with the answer in the user's language. For a substantial question, give the reasoning,
        a worked example when useful, and the important caveats. For an explicitly detailed answer,
        cover every requested part in up to six short spoken sections.
        Use plain spoken text of up to 2,000 UTF-8 bytes, apart from any visual blocks. Keep URLs
        and formatting out of the spoken text. Respect a request for brevity or more detail.
        """;
    // GPT-Live allows 500 tokens per append. A UTF-8 byte bound keeps each update
    // inside that limit without depending on a provider tokenizer.
    private static final int APPEND_BYTES = 470;
    private static final int NOTE_LIMIT = 6;
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？]|[.!?](?=\\s)|\\R");
    private static final Pattern SPOKEN_SENTENCE_END = Pattern.compile("[.!?。！？][”’\"')）]*\\s*$");
    private static final int TURN_LIMIT = 24;
    private static final int TURN_CHARS = 2400;
    private static final int SEEN_LIMIT = 256;
    private static final long SENTENCE_QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(600);
    private static final long FRAGMENT_QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(1500);
    private static final long CAPTURE_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(3);
    private final Deque<Turn> transcript = new ArrayDeque<>();
    private final Set<String> seen = new LinkedHashSet<>();
    private final String key, zone, model;
    private final LongSupplier nanoTime;
    private Turn latestUser, latestAssistant;
    private long userRevision;
    private long dispatchedRevision = -1;
    private long lastUserFragmentNanos;
    Task active;

    LiveProDelegation(String key, String zone, String model) {
        this(key, zone, model, System::nanoTime);
    }

    LiveProDelegation(String key, String zone, String model, LongSupplier nanoTime) {
        this.key = key;
        this.zone = zone;
        this.model = model;
        this.nanoTime = nanoTime;
    }

    private static final class Turn {
        final String role;
        final StringBuilder text = new StringBuilder();
        final long start;
        long end = -1;
        Turn input;
        Turn(String role, long start, Turn input) {
            this.role = role;
            this.start = start;
            this.input = input;
        }
    }

    static final class Task {
        final String id;
        final long offset, created, userRevision;
        FutureTask<Void> work;
        String replyEventId;
        List<String> notes = List.of();
        int nextNote = 1;
        boolean awaitingCommentary;
        ObjectNode result;
        Task(String id, long offset, long created, long userRevision) {
            this.id = id;
            this.offset = offset;
            this.created = created;
            this.userRevision = userRevision;
        }
    }

    static List<String> speakingNotes(String speech) {
        byte[] utf8 = speech.getBytes(StandardCharsets.UTF_8);
        List<String> notes = new ArrayList<>();
        for (int start = 0; start < utf8.length && notes.size() < NOTE_LIMIT;) {
            int end = Math.min(start + APPEND_BYTES, utf8.length);
            while (end < utf8.length && (utf8[end] & 0xc0) == 0x80) end--;
            String part = new String(utf8, start, end - start, StandardCharsets.UTF_8);
            if (end < utf8.length) {
                int minimumBreak = Math.max(1, part.length() * 3 / 4);
                int split = -1;
                var matches = SENTENCE_END.matcher(part);
                while (matches.find()) split = matches.end();
                if (split < minimumBreak) split = part.lastIndexOf(' ') + 1;
                if (split >= minimumBreak) {
                    part = part.substring(0, split);
                    end = start + part.getBytes(StandardCharsets.UTF_8).length;
                }
            }
            if (!part.isBlank()) notes.add(part.strip());
            start = end;
        }
        return notes;
    }

    void capture(String role, JsonNode event) {
        String delta = event.path("delta").asText();
        if (delta.isEmpty()) return;
        // The two streams can overlap. Group their fragments independently.
        long start = event.path("start_ms").asLong(-1), end = event.path("end_ms").asLong(-1);
        boolean user = role.equals("user");
        Turn turn = user ? latestUser : latestAssistant;
        if (!user && turn != null && latestUser != null && latestUser.start >= 0 && latestUser.start <= turn.start)
            turn.input = latestUser;
        if (startsTurn(user, turn, start)) {
            if (transcript.size() == TURN_LIMIT) transcript.removeFirst();
            turn = new Turn(role, start, user ? null : latestUser);
            transcript.addLast(turn);
            if (user) latestUser = turn;
            else latestAssistant = turn;
        }
        int length = Math.min(delta.length(), TURN_CHARS);
        turn.text.append(delta, 0, length);
        if (turn.text.length() > TURN_CHARS) turn.text.delete(0, turn.text.length() - TURN_CHARS);
        turn.end = Math.max(turn.end, end);
        if (user && !delta.isBlank()) {
            userRevision++;
            lastUserFragmentNanos = nanoTime.getAsLong();
        }
    }

    private boolean startsTurn(boolean user, Turn turn, long start) {
        if (turn == null) return true;
        if (start < 0 || turn.end < 0) return transcript.peekLast() != turn;
        long gap = start - turn.end;
        if (!user) return latestUser != null && turn.input != latestUser &&
                (latestUser.start < 0 || (start >= latestUser.start && (gap >= 800 || turn.end <= latestUser.start)));
        if (gap >= 3200) return true;
        Turn answer = latestAssistant;
        if (answer == null || answer.input != turn || answer.start < 0 || answer.end < 0) return false;
        if (gap >= 1000 && answer.start >= turn.end && start - answer.end >= 200) return true;
        return gap >= 650 && answer.end - answer.start >= 1400 && answer.end >= turn.end - 500 &&
                SPOKEN_SENTENCE_END.matcher(turn.text).find();
    }

    Task begin(String id, long offset) {
        if (!seen.add(id)) return null;
        if (seen.size() > SEEN_LIMIT) seen.remove(seen.iterator().next());
        if (userRevision == dispatchedRevision || (active != null && active.userRevision == userRevision)) return null;
        cancel();
        active = new Task(id, offset, nanoTime.getAsLong(), userRevision);
        return active;
    }

    long transcriptWaitNanos(Task task) {
        long now = nanoTime.getAsLong();
        long remaining = CAPTURE_LIMIT_NANOS - (now - task.created);
        if (remaining <= 0) return 0;
        if (userRevision == 0) return Math.min(remaining, SENTENCE_QUIET_NANOS);
        // Delegation may arrive between fragments of the same spoken sentence.
        long quiet = SPOKEN_SENTENCE_END.matcher(latestUser.text).find() ?
                SENTENCE_QUIET_NANOS : FRAGMENT_QUIET_NANOS;
        return Math.max(0, Math.min(remaining, quiet - (now - lastUserFragmentNanos)));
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
