package com.murmwick;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class ModelGatewayTest {
    ObjectNode request(String provider) {
        ObjectNode r = ModelGateway.JSON.createObjectNode().put("provider", provider).put("model", ModelGateway.PROVIDERS.containsKey(provider)?ModelGateway.PROVIDERS.get(provider).example:"test-model").put("apiKey", "test-key").put("system", "中文回答");
        r.putArray("messages").addObject().put("role", "user").put("content", "你好");
        return r;
    }
    ModelGateway.Reply reply(int status, String text) { return new ModelGateway.Reply(status, text.getBytes(StandardCharsets.UTF_8)); }
    @Test void compatibleProvidersPreserveConversationAndNeverUseUserEndpoint() throws Exception {
        for (ModelGateway.Provider p : ModelGateway.PROVIDERS.values()) {
            if (!p.protocol.equals("openai") || p.id.equals("openai")) continue;
            ObjectNode request = request(p.id);
            request.put("baseUrl", "http://127.0.0.1:3306");
            ObjectNode previous=((ArrayNode) request.path("messages")).addObject().put("role", "assistant").put("content", "你好！");
            if(p.id.equals("moonshot")){previous.put("provider","moonshot").put("model",request.path("model").asText());previous.putObject("providerReasoning").put("provider","moonshot").put("model",request.path("model").asText()).put("content","private-thought");}
            ((ArrayNode) request.path("messages")).addObject().put("role", "user").put("content", "继续");
            ModelGateway g = new ModelGateway((uri, headers, bytes) -> {
                assertEquals(p.base + "/chat/completions", uri.toString());
                assertEquals("Bearer test-key", headers.get("Authorization"));
                JsonNode body = ModelGateway.JSON.readTree(bytes);
                assertEquals(4, body.path("messages").size());
                assertEquals("system", body.path("messages").get(0).path("role").asText());
                assertEquals("你好！", body.path("messages").get(2).path("content").asText());
                assertEquals(request.path("model").asText(), body.path("model").asText());
                return reply(200, "{\"choices\":[{\"message\":{\"content\":\"回答\",\"reasoning_content\":\"private-thought\"}}],\"usage\":{\"total_tokens\":10}}");
            });
            ObjectNode result = g.chat(request);
            assertEquals("回答", result.path("text").asText());
            assertEquals(10, result.path("usage").path("total_tokens").asInt());
        }
    }
    @Test void kimiHistoryRequiresBoundReasoningAndRejectsCrossModel() throws Exception {
        ObjectNode req=request("moonshot");ArrayNode messages=(ArrayNode)req.path("messages");
        ObjectNode prior=messages.addObject().put("role","assistant").put("content","answer").put("provider","moonshot").put("model",req.path("model").asText());
        messages.addObject().put("role","user").put("content","follow up");
        assertThrows(ModelGateway.Problem.class,()->ModelGateway.prepare(req,false));
        prior.putObject("providerReasoning").put("provider","moonshot").put("model",req.path("model").asText()).put("content","thinking");
        assertEquals("thinking",ModelGateway.prepare(req,false).body.path("messages").get(2).path("reasoning_content").asText());
        ((ObjectNode)prior.path("providerReasoning")).put("model","another-model");assertThrows(ModelGateway.Problem.class,()->ModelGateway.prepare(req,false));
        ((ObjectNode)prior.path("providerReasoning")).put("model",req.path("model").asText()).put("content","x".repeat(100001));assertThrows(ModelGateway.Problem.class,()->ModelGateway.prepare(req,false));
        prior.remove("providerReasoning");prior.put("provider","another-provider").put("model","different");assertFalse(ModelGateway.prepare(req,false).body.path("messages").get(2).has("reasoning_content"));
    }
    @Test void anthropicSeparatesSystemAndExtractsTextOnly() throws Exception {
        ModelGateway g = new ModelGateway((uri, headers, bytes) -> {
            assertEquals("https://api.anthropic.com/v1/messages", uri.toString());
            assertEquals("test-key", headers.get("x-api-key"));
            assertEquals("2023-06-01", headers.get("anthropic-version"));
            JsonNode body = ModelGateway.JSON.readTree(bytes);
            assertTrue(body.path("system").asText().startsWith("中文回答\nCurrent date and time at request:"));
            assertEquals(4096, body.path("max_tokens").asInt());
            assertEquals("user", body.path("messages").get(0).path("role").asText());
            return reply(200, "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"private\"},{\"type\":\"text\",\"text\":\"hello\"}]}");
        });
        assertEquals("hello", g.chat(request("anthropic")).path("text").asText());
    }
    @Test void geminiMapsRolesAndOmitsThoughts() throws Exception {
        ObjectNode req = request("gemini");
        ((ArrayNode) req.path("messages")).addObject().put("role", "assistant").put("content", "你好！");
        ((ArrayNode) req.path("messages")).addObject().put("role", "user").put("content", "继续");
        ModelGateway g = new ModelGateway((uri, headers, bytes) -> {
            assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-carbon:generateContent", uri.toString());
            assertEquals("test-key", headers.get("x-goog-api-key"));
            assertNull(uri.getQuery());
            JsonNode body = ModelGateway.JSON.readTree(bytes);
            assertEquals("model", body.path("contents").get(1).path("role").asText());
            assertTrue(body.path("systemInstruction").path("parts").get(0).path("text").asText().startsWith("中文回答\nCurrent date and time at request:"));
            return reply(200, "{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"private\"},{\"text\":\"hello\"}]}}]}");
        });
        assertEquals("hello", g.chat(req).path("text").asText());
    }
    @Test void malformedInputsAreRejectedBeforeAnyNetworkRequest() {
        AtomicInteger calls = new AtomicInteger();
        ModelGateway g = new ModelGateway((u,h,b) -> { calls.incrementAndGet(); return reply(200,"{}"); });
        ObjectNode r = request("unknown"); assertThrows(ModelGateway.Problem.class, () -> g.chat(r));
        r.put("provider", "openai").put("apiKey", "secret\r\nInjected: header"); assertThrows(ModelGateway.Problem.class, () -> g.chat(r));
        r.put("apiKey", "test").put("model", "../bad?key=abc"); assertThrows(ModelGateway.Problem.class, () -> g.chat(r));
        r.put("model", "good").put("system", "x".repeat(8001)); assertThrows(ModelGateway.Problem.class, () -> g.chat(r));
        r.put("system", ""); r.putArray("messages"); assertThrows(ModelGateway.Problem.class, () -> g.chat(r));
        assertEquals(0, calls.get());
    }
    @Test void upstreamFailuresAndRedirectsNeverDiscloseRawBodies() {
        for (int status : new int[]{301,400,401,403,404,422,429,500}) {
            ModelGateway g = new ModelGateway((u,h,b) -> reply(status, "credential-should-never-appear"));
            ModelGateway.Problem problem = assertThrows(ModelGateway.Problem.class, () -> g.chat(request("openai")));
            assertEquals(502, problem.status);
            assertFalse(problem.getMessage().contains("credential-should-never-appear"));
        }
    }
    @Test void emptyTextIsReportedAsFailure() {
        ModelGateway g = new ModelGateway((u,h,b) -> reply(200, "{\"choices\":[]}"));
        assertThrows(ModelGateway.Problem.class, () -> g.chat(request("openai")));
    }
    @ParameterizedTest
    @ValueSource(strings={"gpt-6.2-sol","gpt-6.2-astra"})
    void visualExplanationGuidanceReachesStreamingResponses(String model)throws Exception{
        String guidance="Include one fenced star-explain block when a visual helps.";
        ObjectNode request=request("openai").put("model",model).put("system",guidance);
        JsonNode body=ModelGateway.prepare(request,true).body;
        assertEquals(model,body.path("model").asText());
        assertTrue(body.path("stream").asBoolean());
        assertTrue(body.path("input").path(0).path("content").asText().contains(guidance));
    }
    @Test void requestTimeAndSearchAreBoundToSupportedModels() throws Exception {
        ObjectNode r=request("openai").put("model","gpt-6.2-sol").put("timeZone","Europe/London").put("webSearch",true);
        ModelGateway.Prepared p=ModelGateway.prepare(r,true);
        assertTrue(p.body.path("input").path(0).path("content").asText().contains("time zone: Europe/London"));
        assertEquals("web_search",p.body.path("tools").path(0).path("type").asText());
        r.put("timeZone","not-a-zone");
        assertTrue(ModelGateway.prepare(r,false).body.path("input").path(0).path("content").asText().contains("time zone: Z"));
        ObjectNode other=request("deepseek").put("model","deepseek-flash").put("webSearch",true);
        assertThrows(ModelGateway.Problem.class,()->ModelGateway.prepare(other,false));
    }
    @ParameterizedTest
    @CsvSource({
            "instant,chat-latest,none,standard",
            "medium,gpt-6.2-sol,medium,standard",
            "high,gpt-6.2-sol,high,standard",
            "extra-high,gpt-6.2-sol,xhigh,standard",
            "maximum,gpt-6.2-sol,max,standard",
            "pro,gpt-6.2-astra,none,pro"
    })
    void homepageChatModesSetOfficialResponsesParameters(String mode, String model, String effort, String reasoningMode) throws Exception {
        ObjectNode request = request("openai").put("chatMode", mode).put("model", model).put("webSearch", true);
        ModelGateway.Prepared prepared = ModelGateway.prepare(request, true);
        assertEquals("https://api.openai.com/v1/responses", prepared.uri.toString());
        assertEquals(model, prepared.body.path("model").asText());
        assertTrue(prepared.body.path("stream").asBoolean());
        assertEquals("web_search", prepared.body.path("tools").path(0).path("type").asText());
        JsonNode reasoning = prepared.body.path("reasoning");
        assertEquals(effort, reasoning.path("effort").asText("none"));
        assertEquals(reasoningMode, reasoning.path("mode").asText("standard"));
        request.put("chatMode", "unknown");
        assertThrows(ModelGateway.Problem.class, () -> ModelGateway.prepare(request, true));
    }
    @Test void officialSearchConfigurationsAreProviderSpecific() throws Exception {
        ObjectNode claude=request("anthropic").put("model","claude-fable-5-2").put("webSearch",true);assertEquals("web_search_20250305",ModelGateway.prepare(claude,true).body.path("tools").path(0).path("type").asText());
        ObjectNode qwen=request("qwen").put("model","qwen4-max").put("webSearch",true);assertTrue(ModelGateway.prepare(qwen,true).body.path("enable_search").asBoolean());assertFalse(ModelGateway.prepare(qwen,true).body.path("preserve_thinking").asBoolean(true));
        ObjectNode deep=request("deepseek").put("model","deepseek-flash").put("webSearch",true);assertThrows(ModelGateway.Problem.class,()->ModelGateway.prepare(deep,true));
    }
    @Test void currentSecondaryModelsUseTheirOfficialSearchProtocol() throws Exception {
        ObjectNode qwen=request("qwen").put("model","qwen3.8-flash").put("webSearch",true);
        ModelGateway.Prepared q=ModelGateway.prepare(qwen,true);
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",q.uri.toString());
        assertTrue(q.body.path("enable_search").asBoolean());
    }
    @Test void geminiSearchUsesGoogleTool() throws Exception {ObjectNode r=request("gemini").put("model","gemini-4-carbon").put("webSearch",true);assertTrue(ModelGateway.prepare(r,true).body.path("tools").path(0).has("google_search"));}
}
