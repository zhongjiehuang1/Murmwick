package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.util.*;
import java.util.function.Predicate;

final class Catalog {
    static final String OPEN_PROVIDER = "openai";
    static final JsonNode DATA;
    private static final Set<String> RETIRED_WEB_MODELS = Set.of(
            "gpt-transcribe", "gpt-live-1", "gpt-realtime-2.1", "gpt-realtime-2.1-mini", "gpt-6-astra");
    private static final Map<String, JsonNode> INDEX = new HashMap<>();
    static {
        try (InputStream stream = Catalog.class.getResourceAsStream("/catalog.json")) {
            DATA = ModelGateway.JSON.readTree(Objects.requireNonNull(stream));
            ApiRoutes.enrich(DATA);
            DATA.path("models").forEach(m -> INDEX.put(m.path("uid").asText(), m));
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }
    static boolean isOpen(String provider) { return OPEN_PROVIDER.equals(provider); }

    static boolean isPublicRealtimeModel(String model) {
        return model.equals("gpt-live-1.1") || model.equals("gpt-live-transcribe");
    }
    static void requireCurrentWebModel(String model) {
        if (RETIRED_WEB_MODELS.contains(model))
            throw new ModelGateway.Problem(400, "该模型已从网页版移除，请重新选择。");
    }

    static void requireOpen(String provider) throws StorageFailure {
        if (!isOpen(provider)) throw new StorageFailure(403, "PROVIDER_DISABLED", "Murmwick 当前仅开放 OpenAI 模型。");
    }

    static JsonNode publicData() {
        ObjectNode published = DATA.deepCopy();
        published.set("models", filter(published.path("models"), model -> isOpen(model.path("provider").asText())
                && !RETIRED_WEB_MODELS.contains(model.path("id").asText())
                && !contains(model.path("categories"), "transcription")
                && (!contains(model.path("categories"), "realtime") || isPublicRealtimeModel(model.path("id").asText()))));
        published.set("providers", filter(published.path("providers"), provider -> isOpen(provider.path("id").asText())));
        published.set("sources", filter(published.path("sources"), source -> "OpenAI".equals(source.path("name").asText())));
        for (String name : List.of("primary", "secondary", "preferredDefault")) {
            if (published.path("featured").path(name) instanceof ObjectNode choices) choices.retain(OPEN_PROVIDER);
        }
        return published;
    }

    static ArrayNode publicProviders() {
        ArrayNode providers = filter(ModelGateway.catalogue(), provider -> isOpen(provider.path("id").asText()));
        for (JsonNode provider : providers)
            ((ObjectNode) provider).set("models", filter(provider.path("models"), model -> !RETIRED_WEB_MODELS.contains(model.asText())));
        return providers;
    }

    private static ArrayNode filter(JsonNode entries, Predicate<JsonNode> keep) {
        ArrayNode out = ModelGateway.JSON.createArrayNode();
        for (JsonNode entry : entries) if (keep.test(entry)) out.add(entry);
        return out;
    }
    static JsonNode find(String provider, String model) {
        JsonNode item = INDEX.get(provider + "|" + model);
        if (item == null) throw new ModelGateway.Problem(400, "模型不在当前目录中，请重新选择。");
        return item;
    }
    static boolean contains(JsonNode values, String wanted) {
        for (JsonNode value : values) if (value.asText().equals(wanted)) return true;
        return false;
    }
    static JsonNode chatMode(JsonNode request, String provider, String model) {
        JsonNode choice = request.path("chatMode");
        if (choice.isMissingNode()) return choice;
        JsonNode mode = DATA.path("chatModes").path(choice.asText());
        if (!choice.isTextual() || !isOpen(provider) || !model.equals(mode.path("model").asText()))
            throw new ModelGateway.Problem(400, "当前模型与聊天模式不匹配，请重新选择。");
        return mode;
    }
    static String effort(JsonNode request, JsonNode item) {
        String effort = request.path("effort").asText("default");
        if (effort.equals("default") || effort.isBlank()) return "";
        if (!contains(item.path("reasoning"), effort)) throw new ModelGateway.Problem(400, "此模型不支持所选推理强度。");
        return effort;
    }
}
