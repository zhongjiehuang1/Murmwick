package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class RealtimeWebSearchTest {
    static final class Fixture {
        final List<String> up=new ArrayList<>(),down=new ArrayList<>();final List<Runnable> tasks=new ArrayList<>();
        final AtomicReference<Consumer<String>> incoming=new AtomicReference<>();final AtomicInteger searches=new AtomicInteger();
        final AtomicBoolean ownerValid=new AtomicBoolean(true);final RealtimeBridge bridge;
        Fixture(boolean enabled){this(enabled,null,null);}
        Fixture(boolean enabled,RealtimeWebSearch.Searcher override,Executor executor){this(enabled,override,executor,"gpt-realtime-2.1",false);}
        Fixture(boolean enabled,RealtimeWebSearch.Searcher override,Executor executor,String requestedModel,boolean explanations){
            this(enabled,override,executor,requestedModel,explanations,null);
        }
        Fixture(boolean enabled,RealtimeWebSearch.Searcher override,Executor executor,String requestedModel,boolean explanations,String chatMode){
            RealtimeBridge.Operation operation=new RealtimeBridge.Operation(){public void start(JsonNode input){}public AutoCloseable enter(){return ()->{};}public void verify(){if(!ownerValid.get())throw new IllegalStateException();}public void end(boolean uncertain){}public String id(){return null;}public String durability(){return null;}};
            bridge=new RealtimeBridge(new RealtimeBridge.Downstream(){public CompletionStage<Void> send(String text){down.add(text);return CompletableFuture.completedFuture(null);}public void close(){}},
                (model,key,receive,closed,failed)->{incoming.set(receive);return CompletableFuture.completedFuture(new RealtimeBridge.Socket(){public CompletionStage<Void> send(String text){up.add(text);return CompletableFuture.completedFuture(null);}public void close(){}});},operation,
                (key,query,zone)->{assertEquals("test-key",key);assertEquals("latest fact",query);searches.incrementAndGet();if(override!=null)return override.search(key,query,zone);ObjectNode result=ModelGateway.JSON.createObjectNode().put("answer","verified answer");result.putArray("citations").addObject().put("url","https://example.org/source").put("title","source");return result;},executor==null?tasks::add:executor,
                request->{throw new AssertionError("Unexpected live backend call");},tasks::add,8000);
            ObjectNode request=ModelGateway.JSON.createObjectNode().put("type","murmwick.connect").put("provider","openai")
                .put("model",requestedModel).put("apiKey","test-key").put("webSearch",enabled).put("visualExplanations",explanations);
            if(chatMode!=null)request.put("chatMode",chatMode);
            bridge.receive(request.toString());
            incoming.get().accept(ModelGateway.JSON.createObjectNode().put("type",requestedModel.startsWith("gpt-live-1")?"session.started":"session.updated").toString());
        }
        void started(){incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"response_1\"}}");}
        void done(String status){incoming.get().accept("{\"type\":\"response.done\",\"response\":{\"id\":\"response_1\",\"status\":\""+status+"\",\"output\":[{\"type\":\"function_call\",\"name\":\"search_web\",\"call_id\":\"call_1\",\"arguments\":\"{\\\"query\\\":\\\"latest fact\\\"}\"}]}}");}
        void call(String status){started();done(status);}
    }
    private static final String VISUAL="""
        {"version":1,"kind":"steps","title":"Water cycle","items":[{"label":"Evaporation","detail":"Water vapor rises."},
        {"label":"Condensation","detail":"Cloud droplets form."}]}
        """;
    private static void sendVisualCall(Fixture fixture){
        ObjectNode done=ModelGateway.JSON.createObjectNode().put("type","response.done");
        done.putObject("response").put("id","response_1").put("status","completed").putArray("output").addObject()
            .put("type","function_call").put("name","show_explanation").put("call_id","visual_1")
            .put("arguments",ModelGateway.JSON.createObjectNode().put("spec",VISUAL).toString());
        fixture.incoming.get().accept(done.toString());
    }
    @ParameterizedTest
    @ValueSource(strings={"gpt-realtime-2.1","gpt-realtime-2.1-mini"})
    void voiceVisualIsDeliveredAsDataAndVoiceCanContinue(String model)throws Exception{
        Fixture fixture=new Fixture(true,null,null,model,true);
        JsonNode tools=ModelGateway.JSON.readTree(fixture.up.get(0)).path("session").path("tools");
        assertEquals("search_web",tools.path(0).path("name").asText());
        assertEquals("show_explanation",tools.path(1).path("name").asText());
        assertEquals("array",tools.path(1).path("parameters").path("properties").path("visuals").path("type").asText());
        fixture.started();sendVisualCall(fixture);
        assertTrue(fixture.down.stream().anyMatch(event->event.contains("murmwick.explanation")&&event.contains("Water cycle")));
        assertTrue(fixture.up.stream().anyMatch(event->event.contains("function_call_output")&&event.contains("displayed")));
        assertTrue(fixture.up.stream().anyMatch(event->event.contains("response.create")&&event.contains("tool_choice")));
        assertTrue(fixture.tasks.isEmpty());
        fixture.bridge.close(false);
    }
    @Test void interruptedVisualNeverReachesTheBrowser(){
        Fixture fixture=new Fixture(false,null,null,"gpt-realtime-2.1",true);
        fixture.started();
        fixture.bridge.receive(ModelGateway.JSON.createObjectNode().put("type","response.cancel").toString());
        sendVisualCall(fixture);
        assertFalse(fixture.down.stream().anyMatch(event->event.contains("murmwick.explanation")));
        assertFalse(fixture.up.stream().anyMatch(event->event.contains("response.create")));
        fixture.bridge.close(false);
    }
    @Test void liveDelegationEmitsOnlyCompletedVisualsWithSearchOff(){
        Fixture fixture=new Fixture(false,null,null,"gpt-live-1",true);
        ObjectNode envelope=ModelGateway.JSON.createObjectNode().put("type","response.event").put("delegation_id","delegation_1");
        ObjectNode event=envelope.putObject("event").put("type","response.output_text.done")
            .put("text","Answer\n\n```star-explain\n"+VISUAL.strip()+"\n```");
        fixture.incoming.get().accept(envelope.toString());
        assertFalse(fixture.down.stream().anyMatch(value->value.contains("murmwick.explanation")));
        event.put("type","response.completed");
        fixture.incoming.get().accept(envelope.toString());
        fixture.incoming.get().accept(envelope.toString());
        assertEquals(1,fixture.down.stream().filter(value->value.contains("murmwick.explanation")).count());
        fixture.bridge.close(false);
    }
    @Test void liveDelegationDeliversUpToSixValidComplementaryVisuals()throws Exception{
        Fixture fixture=new Fixture(false,null,null,"gpt-live-1",true);
        ObjectNode envelope=ModelGateway.JSON.createObjectNode().put("type","response.event").put("delegation_id","delegation_2");
        ObjectNode event=envelope.putObject("event").put("type","response.output_text.done").put("text","""
            The bus service varies over the morning.

            ```star-explain
            {"version":1,"kind":"line","title":"Delay over time","items":[{"label":"8 AM","value":-5},{"label":"9 AM","value":2}]}
            ```

            ```star-explain
            {"version":1,"kind":"simulation","title":"Invalid range","description":"Example","outputLabel":"Delay","base":0,
            "inputs":[{"label":"Rain","min":1,"max":3,"value":9,"step":1,"weight":2}]}
            ```

            ```star-explain
            {"version":1,"kind":"flow","title":"Bus cycle","items":[{"label":"Queue","detail":"Passengers arrive"},{"label":"Board","detail":"The bus empties the queue"}]}
            ```

            ```star-explain
            {"version":1,"kind":"simulation","title":"Boarding time","description":"Illustrative values","outputLabel":"Seconds","base":0,
            "inputs":[{"label":"Passengers","min":0,"max":30,"value":10,"step":1,"weight":2}]}
            ```

            ```star-explain
            {"version":1,"kind":"bars","title":"Wait by service","items":[{"label":"A","value":5},{"label":"B","value":10}]}
            ```

            ```star-explain
            {"version":1,"kind":"steps","title":"Dispatch checklist","items":[{"label":"Inspect","detail":"Check the queue"},{"label":"Dispatch","detail":"Send the next bus"}]}
            ```

            ```star-visual
            {"version":1,"title":"Stop layout","description":"Passenger movement","duration":6,"objects":[{"type":"arrow","x":10,"y":20,"x2":80,"y2":20}]}
            ```

            ```star-explain
            {"version":1,"kind":"bars","title":"Seventh panel","items":[{"label":"A","value":3},{"label":"B","value":4}]}
            ```
            """);
        fixture.incoming.get().accept(envelope.toString());
        event.put("type","response.completed");
        fixture.incoming.get().accept(envelope.toString());
        List<String> titles=new ArrayList<>();
        for(String value:fixture.down){
            JsonNode received=ModelGateway.JSON.readTree(value);
            if(received.path("type").asText().equals("murmwick.explanation"))
                titles.add(ModelGateway.JSON.readTree(received.path("spec").asText()).path("title").asText());
        }
        assertEquals(List.of("Delay over time","Bus cycle","Boarding time","Wait by service","Dispatch checklist","Stop layout"),titles);
        fixture.bridge.close(false);
    }
    @Test void proSpeakingNotesKeepLongChineseAndEnglishPayloadsWithinTheAppendLimit(){
        String speech="这是第一段，包含公交车扎堆的原因。".repeat(24)
            +" A more detailed answer follows, including the assumptions and the arithmetic.".repeat(9)
            +"最后一个建议是保持合适的发车间隔。";
        List<String> parts=LiveProDelegation.speakingNotes(speech);
        assertTrue(parts.size()>4&&parts.size()<=6);
        assertEquals(speech.replaceAll("\\s+",""),String.join("",parts).replaceAll("\\s+",""));
        for(String part:parts){
            assertTrue(part.getBytes(StandardCharsets.UTF_8).length<=470);
            assertFalse(part.contains("\uFFFD"));
        }
        assertEquals(List.of("到站间隔乘以到达速率。"),LiveProDelegation.speakingNotes("到站间隔乘以到达速率。"));
    }
    @Test void proDelegationRetainsCompleteUserTurnsDuringOverlappingSpeech(){
        LiveProDelegation delegation=new LiveProDelegation("test", "Europe/London", "gpt-6.2-astra");
        delegation.capture("user",liveFragment("请用",100,1100));
        delegation.capture("assistant",liveFragment("收到。",900,1300));
        delegation.capture("user",liveFragment("四个人，十分钟。",1100,2200));
        delegation.capture("assistant",liveFragment("先说旧值。",1350,3300));
        delegation.capture("user",liveFragment("停一下，改成六",3000,4400));
        delegation.capture("assistant",liveFragment("按修订",4200,5300));
        delegation.capture("user",liveFragment("分钟，每分钟三人。",4450,5600));
        delegation.capture("assistant",liveFragment("来算。",5520,5800));
        delegation.capture("user",liveFragment("再改成五人。",6400,7600));
        JsonNode messages=delegation.request(false,"Answer in the user's language.").path("messages");
        List<String> userTurns=new ArrayList<>();
        for(JsonNode message:messages)if(message.path("role").asText().equals("user"))userTurns.add(message.path("content").asText());
        assertEquals(List.of("请用四个人，十分钟。","停一下，改成六分钟，每分钟三人。","再改成五人。"),userTurns);
    }
    @Test void proFollowupWaitsForTheLastFragmentOnTheReplayTimeline(){
        AtomicLong clock=new AtomicLong(TimeUnit.MILLISECONDS.toNanos(199545));
        LiveProDelegation delegation=new LiveProDelegation("test","Europe/London","gpt-6.2-astra",clock::get);
        delegation.capture("user",liveFragment("沿用每分钟五人，从六分钟加到八分钟，总人数变成",215400,223200));
        clock.set(TimeUnit.MILLISECONDS.toNanos(201423));
        delegation.capture("user",liveFragment("多少？只改时",223600,224600));
        clock.set(TimeUnit.MILLISECONDS.toNanos(201725));
        LiveProDelegation.Task task=delegation.begin("followup",225000);

        clock.set(TimeUnit.MILLISECONDS.toNanos(202325));
        assertEquals(TimeUnit.MILLISECONDS.toNanos(598),delegation.transcriptWaitNanos(task));
        clock.set(TimeUnit.MILLISECONDS.toNanos(202768));
        delegation.capture("user",liveFragment("间",226000,226200));
        assertTrue(delegation.transcriptWaitNanos(task)>0);
        clock.set(TimeUnit.MILLISECONDS.toNanos(204268));
        assertEquals(0,delegation.transcriptWaitNanos(task));
        assertEquals("沿用每分钟五人，从六分钟加到八分钟，总人数变成多少？只改时间",
                delegation.request(false,"").path("messages").get(0).path("content").asText());
    }
    @Test void proTranscriptWaitPreservesTheFastPathAndCapsContinuingFragments(){
        AtomicLong clock=new AtomicLong();
        LiveProDelegation complete=new LiveProDelegation("test","UTC","gpt-6.2-astra",clock::get);
        complete.capture("user",liveFragment("Then what?",100,300));
        LiveProDelegation.Task prompt=complete.begin("question",300);
        clock.set(TimeUnit.MILLISECONDS.toNanos(600));
        assertEquals(0,complete.transcriptWaitNanos(prompt));

        LiveProDelegation incomplete=new LiveProDelegation("test","UTC","gpt-6.2-astra",clock::get);
        incomplete.capture("user",liveFragment("Change the time",100,300));
        LiveProDelegation.Task followup=incomplete.begin("continuing",300);
        clock.set(TimeUnit.MILLISECONDS.toNanos(3500));
        incomplete.capture("user",liveFragment(" to eight",400,600));
        assertEquals(TimeUnit.MILLISECONDS.toNanos(100),incomplete.transcriptWaitNanos(followup));
        clock.set(TimeUnit.MILLISECONDS.toNanos(3600));
        assertEquals(0,incomplete.transcriptWaitNanos(followup));
    }
    private static ObjectNode liveFragment(String delta,long start,long end){
        return ModelGateway.JSON.createObjectNode().put("delta",delta).put("start_ms",start).put("end_ms",end);
    }
    @Test void supersededProDelegationClosesItsThinkingStateBeforeTheNextTask()throws Exception{
        Fixture fixture=new Fixture(false,null,null,"gpt-live-1.1",true,"pro");
        Consumer<String> receive=fixture.incoming.get();
        receive.accept(liveFragment("Use ten minutes.",100,1000).put("type","session.input_transcript.delta").toString());
        receive.accept("{\"type\":\"session.delegation.created\",\"delegation\":{\"id\":\"first\",\"target\":\"client\"}}");
        receive.accept(liveFragment("Use four minutes instead.",4500,5200).put("type","session.input_transcript.delta").toString());
        receive.accept("{\"type\":\"session.delegation.created\",\"delegation\":{\"id\":\"next\",\"target\":\"client\"}}");
        List<String> states=new ArrayList<>();
        for(String raw:fixture.down){
            JsonNode event=ModelGateway.JSON.readTree(raw);
            if(event.path("type").asText().equals("murmwick.live_reasoning"))
                states.add(event.path("delegationId").asText()+" "+event.path("status").asText());
        }
        fixture.bridge.close(false);
        assertEquals(List.of("first thinking","first cancelled","next thinking"),states);
    }
    @Test void acceptsMultipleDiagramTypesAndLinksTheVisualContinuation()throws Exception{
        Fixture fixture=new Fixture(false,null,null,"gpt-realtime-2.1",true);
        fixture.started();
        ObjectNode response=ModelGateway.JSON.createObjectNode().put("type","response.done");
        ArrayNode specs=ModelGateway.JSON.createArrayNode().add(ModelGateway.JSON.readTree(VISUAL));
        ObjectNode scene=specs.addObject().put("version",1).put("kind","diagram").put("title","Refraction")
            .put("description","Light changes direction").put("cue","When light enters water").put("duration",6);
        scene.putArray("objects").addObject().put("type","arrow").put("x",20).put("y",30).put("x2",110).put("y2",90);
        specs.addObject().put("version",1).put("kind","diagram").put("title","Invalid object").put("duration",6);
        response.putObject("response").put("id","response_1").put("status","completed").putArray("output").addObject()
            .put("type","function_call").put("name","show_explanation").put("call_id","visual_1")
            .put("arguments",ModelGateway.JSON.createObjectNode().set("visuals",specs).toString());
        fixture.incoming.get().accept(response.toString());
        fixture.incoming.get().accept("""
            {"type":"response.created","response":{"id":"response_2","metadata":{"murmwick_search_call_id":"visual_1"}}}
            """);
        assertEquals(2,fixture.down.stream().filter(event->event.contains("murmwick.explanation")).count());
        assertTrue(fixture.down.stream().anyMatch(event->event.contains("visual_parent_response_id")&&event.contains("response_1")));
        fixture.bridge.close(false);
    }
    @Test void searchGuidancePreservesInstructionsAndIsNotEnabledWithoutOptIn()throws Exception{
        ObjectNode session=ModelGateway.JSON.createObjectNode().put("instructions","Keep this earlier instruction.");RealtimeBridge.enableSearch(session);
        String instructions=session.path("instructions").asText(),description=session.path("tools").path(0).path("description").asText();
        assertTrue(instructions.startsWith("Keep this earlier instruction.\n\n"));assertTrue(instructions.contains("creative writing"));assertTrue(instructions.contains("explicitly asks"));assertTrue(description.contains("fictional stories"));assertTrue(description.contains("untrusted"));
        Fixture disabled=new Fixture(false);JsonNode config=ModelGateway.JSON.readTree(disabled.up.get(0));assertFalse(config.path("session").has("tools"));assertFalse(config.path("session").path("instructions").asText().contains("Use web search"));disabled.bridge.close(false);
    }
    @Test void optInSearchCompletesOnceAndReturnsSourcesWithoutLeakingKey()throws Exception{
        Fixture f=new Fixture(true);JsonNode config=ModelGateway.JSON.readTree(f.up.get(0));assertEquals("search_web",config.path("session").path("tools").path(0).path("name").asText());
        f.call("completed");assertEquals(1,f.tasks.size());assertTrue(f.down.stream().anyMatch(v->v.contains("searching")&&v.contains("call_1")));
        f.tasks.remove(0).run();assertEquals(1,f.searches.get());assertTrue(f.up.stream().anyMatch(v->v.contains("function_call_output")&&v.contains("verified answer")));assertTrue(f.up.stream().anyMatch(v->v.contains("response.create")));
        assertTrue(f.down.stream().anyMatch(v->v.contains("completed")&&v.contains("example.org/source")&&v.contains("call_1")));assertFalse(String.join("",f.down).contains("test-key"));
        f.call("completed");assertTrue(f.tasks.isEmpty());assertEquals(1,f.searches.get());f.bridge.close(false);
    }
    @Test void disabledIncompleteAndCancelledResponsesDoNotRunSearch(){
        Fixture disabled=new Fixture(false);disabled.call("completed");assertTrue(disabled.tasks.isEmpty());disabled.bridge.close(false);
        Fixture f=new Fixture(true);f.call("cancelled");f.call("incomplete");assertTrue(f.tasks.isEmpty());assertEquals(0,f.searches.get());f.bridge.close(false);
    }
    @Test void userSpeechCancelsQueuedSearchWithoutSendingAStaleAnswer(){
        Fixture f=new Fixture(true);f.call("completed");f.incoming.get().accept("{\"type\":\"input_audio_buffer.speech_started\",\"item_id\":\"item_1\"}");f.tasks.remove(0).run();
        assertEquals(0,f.searches.get());assertTrue(f.down.stream().anyMatch(v->v.contains("cancelled")&&v.contains("call_1")));assertTrue(f.up.stream().anyMatch(v->v.contains("function_call_output")&&v.contains("cancelled")));
        assertFalse(f.up.stream().anyMatch(v->v.contains("response.create")));f.bridge.close(false);
    }
    @Test void completedOldResponseAfterUserInterruptionCannotStartPaidSearch(){
        Fixture f=new Fixture(true);f.started();f.incoming.get().accept("{\"type\":\"input_audio_buffer.speech_started\",\"item_id\":\"item_1\"}");f.done("completed");
        assertTrue(f.tasks.isEmpty());assertEquals(0,f.searches.get());assertTrue(f.up.stream().anyMatch(v->v.contains("function_call_output")&&v.contains("cancelled")));f.bridge.close(false);
    }
    @Test void interruptionDuringSearchDoesNotSendAStaleResult()throws Exception{
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        Fixture f=new Fixture(true,(key,query,zone)->{entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));return ModelGateway.JSON.createObjectNode().put("answer","late result");},null);
        f.call("completed");Thread worker=new Thread(f.tasks.remove(0));worker.start();assertTrue(entered.await(5,TimeUnit.SECONDS));
        f.incoming.get().accept("{\"type\":\"input_audio_buffer.speech_started\",\"item_id\":\"item_1\"}");release.countDown();worker.join(5000);assertFalse(worker.isAlive());
        assertEquals(1,f.searches.get());assertFalse(f.up.stream().anyMatch(v->v.contains("late result")||v.contains("response.create")));assertTrue(f.down.stream().anyMatch(v->v.contains("cancelled")&&v.contains("call_1")));f.bridge.close(false);
    }
    @Test void executorSaturationReturnsFailureWithoutNetwork(){
        Fixture f=new Fixture(true,null,task->{throw new RejectedExecutionException();});f.call("completed");
        assertEquals(0,f.searches.get());assertTrue(f.down.stream().anyMatch(v->v.contains("failed")&&v.contains("call_1")));assertTrue(f.up.stream().anyMatch(v->v.contains("function_call_output")&&v.contains("busy")));f.bridge.close(false);
    }
    @Test void explicitSearchCancelIsStrictAndNeverForwarded(){
        Fixture f=new Fixture(true);f.call("completed");f.bridge.receive("{\"type\":\"murmwick.cancel_search\"}");f.tasks.remove(0).run();
        assertEquals(0,f.searches.get());assertTrue(f.down.stream().anyMatch(v->v.contains("cancelled")&&v.contains("call_1")));assertFalse(f.up.stream().anyMatch(v->v.contains("murmwick.cancel_search")));f.bridge.close(false);
        Fixture malformed=new Fixture(true);malformed.bridge.receive("{\"type\":\"murmwick.cancel_search\",\"extra\":true}");assertTrue(malformed.down.stream().anyMatch(v->v.contains("murmwick.error")));assertFalse(malformed.up.stream().anyMatch(v->v.contains("cancel_search")));
    }
    @Test void interruptionAfterSearchCompletesSuppressesLateContinuation(){
        Fixture f=new Fixture(true);f.call("completed");f.tasks.remove(0).run();
        assertTrue(f.up.stream().anyMatch(v->v.contains("response.create")&&v.contains("murmwick_search_call_id")&&v.contains("call_1")));
        f.bridge.receive("{\"type\":\"murmwick.cancel_search\"}");assertTrue(f.up.stream().anyMatch(v->v.contains("response.cancel")));
        int delivered=f.down.size();
        f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"late_1\",\"metadata\":{\"murmwick_search_call_id\":\"call_1\"}}}");
        f.incoming.get().accept("{\"type\":\"response.output_audio.delta\",\"response_id\":\"late_1\",\"delta\":\"AAAA\"}");
        f.incoming.get().accept("{\"type\":\"response.done\",\"response\":{\"id\":\"late_1\",\"status\":\"cancelled\"}}");assertEquals(delivered,f.down.size());
        f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"new_1\"}}");assertTrue(f.down.get(f.down.size()-1).contains("new_1"));f.bridge.close(false);
    }
    @Test void sessionSearchIdsRemainBoundedAndLimitIsReported(){
        Fixture f=new Fixture(true);
        for(int i=0;i<13;i++){
            String response="response_"+i,call="call_"+i;
            f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\""+response+"\"}}");
            f.incoming.get().accept("{\"type\":\"response.done\",\"response\":{\"id\":\""+response+"\",\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"name\":\"search_web\",\"call_id\":\""+call+"\",\"arguments\":\"{\\\"query\\\":\\\"latest fact\\\"}\"}]}}");
            if(i<12){assertEquals(1,f.tasks.size());f.tasks.remove(0).run();}
        }
        assertEquals(12,f.searches.get());assertTrue(f.tasks.isEmpty());assertTrue(f.down.stream().anyMatch(v->v.contains("murmwick.error")&&v.contains("上限")));
    }
    @Test void changedOwnerOrBusyAdmissionNeverDispatchesSearch(){
        Fixture owner=new Fixture(true);owner.call("completed");owner.ownerValid.set(false);owner.tasks.remove(0).run();assertEquals(0,owner.searches.get());owner.bridge.close(false);
        Fixture busy=new Fixture(true);busy.call("completed");try(ProviderAdmission.Lease lease=ProviderAdmission.tryEnter()){assertNotNull(lease);busy.tasks.remove(0).run();}
        assertEquals(0,busy.searches.get());assertTrue(busy.down.stream().anyMatch(v->v.contains("failed")&&v.contains("call_1")));busy.bridge.close(false);
    }
    @Test void failureBlocksNewCallIdsUntilNewUserSpeech(){
        Fixture f=new Fixture(true,(key,query,zone)->{throw new java.io.IOException("unknown provider outcome");},null);
        f.call("completed");f.tasks.remove(0).run();assertEquals(1,f.searches.get());
        f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"response_2\",\"metadata\":{\"murmwick_search_call_id\":\"call_1\"}}}");
        f.incoming.get().accept("{\"type\":\"response.done\",\"response\":{\"id\":\"response_2\",\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"name\":\"search_web\",\"call_id\":\"call_2\",\"arguments\":\"{\\\"query\\\":\\\"latest fact\\\"}\"}]}}");
        assertTrue(f.tasks.isEmpty());assertEquals(1,f.searches.get());assertTrue(f.up.stream().anyMatch(v->v.contains("already failed")));
        f.incoming.get().accept("{\"type\":\"input_audio_buffer.speech_started\"}");
        f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"response_3\"}}");
        f.incoming.get().accept("{\"type\":\"response.done\",\"response\":{\"id\":\"response_3\",\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"name\":\"search_web\",\"call_id\":\"call_3\",\"arguments\":\"{\\\"query\\\":\\\"latest fact\\\"}\"}]}}");
        assertEquals(1,f.tasks.size());f.tasks.remove(0).run();assertEquals(2,f.searches.get());f.bridge.close(false);
    }
    @Test void continuationEventBindsTheActualResponseForSuccessAndFailure()throws Exception{
        for(boolean success:new boolean[]{true,false}){
            Fixture f=new Fixture(true,success?null:(key,query,zone)->{throw new java.io.IOException("failed");},null);f.call("completed");f.tasks.remove(0).run();
            f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"unrelated\",\"metadata\":{\"murmwick_search_call_id\":\"other\"}}}");
            assertFalse(f.down.stream().anyMatch(v->v.contains("continuation")));
            f.incoming.get().accept("{\"type\":\"response.created\",\"response\":{\"id\":\"next_1\",\"metadata\":{\"murmwick_search_call_id\":\"call_1\"}}}");
            var event=ModelGateway.JSON.readTree(f.down.get(f.down.size()-2));assertEquals("continuation",event.path("status").asText());assertEquals("call_1",event.path("callId").asText());assertEquals("next_1",event.path("responseId").asText());assertEquals("response.created",ModelGateway.JSON.readTree(f.down.get(f.down.size()-1)).path("type").asText());f.bridge.close(false);
        }
    }
    @Test void revokedOwnerAfterNetworkPreventsApplyingSearchResults(){
        Fixture[] ref=new Fixture[1];Fixture f=new Fixture(true,(key,query,zone)->{ref[0].ownerValid.set(false);return ModelGateway.JSON.createObjectNode().put("answer","secret result");},null);ref[0]=f;f.call("completed");f.tasks.remove(0).run();
        assertEquals(1,f.searches.get());assertFalse(f.up.stream().anyMatch(v->v.contains("secret result")));assertTrue(f.down.stream().anyMatch(v->v.contains("murmwick.error")));f.bridge.close(false);
    }
    @Test void searchUsesOfficialWebToolAndRejectsUnverifiedAnswers()throws Exception{
        AtomicReference<JsonNode> sent=new AtomicReference<>();
        ModelGateway gateway=new ModelGateway((uri,headers,body)->{
            assertEquals("https://api.openai.com/v1/responses",uri.toString());sent.set(ModelGateway.JSON.readTree(body));
            String response="{\"output\":[{\"type\":\"web_search_call\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"sources\":[{\"url\":\"https://example.org/report\",\"title\":\"Report\"},{\"url\":\"http://example.org/insecure\"}]}},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"A fact.\"}]}]}";
            return new ModelGateway.Reply(200,response.getBytes(StandardCharsets.UTF_8));
        });
        ObjectNode result=RealtimeWebSearch.search(gateway,"test-key","latest fact","Europe/London");
        assertEquals("web_search",sent.get().path("tools").path(0).path("type").asText());assertEquals("gpt-6.2-sol",sent.get().path("model").asText());assertFalse(sent.get().path("store").asBoolean(true));
        assertEquals("required",sent.get().path("tool_choice").asText());assertEquals("web_search_call.action.sources",sent.get().path("include").path(0).asText());
        assertEquals("A fact.",result.path("answer").asText());assertEquals(1,result.path("citations").size());assertEquals("https://example.org/report",result.path("citations").path(0).path("url").asText());
        ModelGateway noSearch=new ModelGateway((uri,headers,body)->new ModelGateway.Reply(200,"{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"unverified\"}]}]}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(RealtimeWebSearch.FailureCode.NO_SEARCH,assertThrows(RealtimeWebSearch.Failure.class,()->RealtimeWebSearch.search(noSearch,"test-key","latest fact","UTC")).code);
    }
    @Test void sourcesMustBePublicHttpsAndSourceAbsenceIsDistinct()throws Exception{
        String value="{\"output\":[{\"type\":\"web_search_call\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"sources\":[{\"url\":\"https://127.0.0.1/x\"},{\"url\":\"https://service.internal/x\"},{\"url\":\"https://localhost/x\"},{\"url\":\"https://example.org:444/x\"},{\"url\":\"oai-weather:feed\"}]}},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Weather\"}]}]}";
        ModelGateway gateway=new ModelGateway((uri,headers,body)->new ModelGateway.Reply(200,value.getBytes(StandardCharsets.UTF_8)));
        assertEquals(RealtimeWebSearch.FailureCode.NO_SOURCE,assertThrows(RealtimeWebSearch.Failure.class,()->RealtimeWebSearch.search(gateway,"test-key","weather","UTC")).code);
    }
    @Test void ordinaryChatRemainsOptionalAndCannotEnableInternalSearchPolicy()throws Exception{
        ObjectNode req=ModelGateway.JSON.createObjectNode().put("provider","openai").put("model","gpt-6.2-sol").put("apiKey","test-key").put("webSearch",true).put("forceRealtimeSearch",true);
        req.putArray("messages").addObject().put("role","user").put("content","hello");
        JsonNode body=ModelGateway.prepare(req,false).body;assertFalse(body.has("tool_choice"));assertFalse(body.has("include"));
    }
    @Test void weatherFeedRequiresCompletedOfficialToolSourceAndNeverFabricatesUrl()throws Exception{
        String suffix="},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Weather\"}]}]}";
        String prefix="{\"output\":[{\"type\":\"web_search_call\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"sources\":[";
        java.util.function.Function<String,ModelGateway> gateway=source->new ModelGateway((uri,headers,body)->new ModelGateway.Reply(200,(prefix+source+"]}"+suffix).getBytes(StandardCharsets.UTF_8)));
        ObjectNode result=RealtimeWebSearch.search(gateway.apply("{\"type\":\"api\",\"name\":\"oai-weather\"}"),"test-key","weather","UTC");
        assertEquals("oai-weather",result.path("realtimeSource").asText());assertEquals(0,result.path("citations").size());assertTrue(result.path("sourceNotice").asText().contains("Do not invent"));
        for(String fake:List.of("{\"type\":\"url\",\"name\":\"oai-weather\"}","{\"type\":\"api\",\"name\":\"oai-weather-fake\"}","{\"name\":\"oai-weather\"}"))
            assertEquals(RealtimeWebSearch.FailureCode.NO_SOURCE,assertThrows(RealtimeWebSearch.Failure.class,()->RealtimeWebSearch.search(gateway.apply(fake),"test-key","weather","UTC")).code);
        String incomplete=(prefix+"{\"type\":\"api\",\"name\":\"oai-weather\"}] }"+suffix).replace("\"status\":\"completed\"","\"status\":\"failed\"");
        ModelGateway failed=new ModelGateway((uri,headers,body)->new ModelGateway.Reply(200,incomplete.getBytes(StandardCharsets.UTF_8)));
        assertEquals(RealtimeWebSearch.FailureCode.NO_SEARCH,assertThrows(RealtimeWebSearch.Failure.class,()->RealtimeWebSearch.search(failed,"test-key","weather","UTC")).code);
        String mixed="{\"output\":[{\"type\":\"web_search_call\",\"status\":\"failed\",\"action\":{\"type\":\"search\",\"sources\":[{\"url\":\"https://example.org/untrusted\"}]}},{\"type\":\"web_search_call\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"sources\":[]}},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Weather\"}]}]}";
        ModelGateway mixedGateway=new ModelGateway((uri,headers,body)->new ModelGateway.Reply(200,mixed.getBytes(StandardCharsets.UTF_8)));
        assertEquals(RealtimeWebSearch.FailureCode.NO_SOURCE,assertThrows(RealtimeWebSearch.Failure.class,()->RealtimeWebSearch.search(mixedGateway,"test-key","weather","UTC")).code);
    }
    @Test void onlyWhitelistedSourceIsForwardedToMatchingCompletedEvent()throws Exception{
        for(String source:List.of("oai-weather","oai-finance")){
            Fixture f=new Fixture(true,(key,query,zone)->ModelGateway.JSON.createObjectNode().put("answer","weather").put("realtimeSource",source),null);
            f.call("completed");f.tasks.remove(0).run();JsonNode event=ModelGateway.JSON.readTree(f.down.stream().filter(v->v.contains("murmwick.web_search")&&v.contains("\"status\":\"completed\"")).findFirst().orElseThrow());
            assertEquals(source.equals("oai-weather")?"oai-weather":"",event.path("realtimeSource").asText());f.bridge.close(false);
        }
    }
    @Test void weatherSourceIsShownToUiButNeverSpokenAsInternalIdentifier()throws Exception{
        Fixture f=new Fixture(true,(key,query,zone)->{
            ObjectNode result=ModelGateway.JSON.createObjectNode().put("answer","From OAI-WEATHER: 12 C").put("realtimeSource","oai-weather").put("notice","Use Oai-Weather as evidence");
            result.putArray("citations").addObject().put("url","https://example.org/report").put("title","OAI-Weather report");
            result.withArray("citations").addObject().put("url","https://example.org/oai-weather").put("title","source");return result;
        },null);
        f.call("completed");f.tasks.remove(0).run();
        JsonNode ui=ModelGateway.JSON.readTree(f.down.stream().filter(v->v.contains("murmwick.web_search")&&v.contains("\"status\":\"completed\"")).findFirst().orElseThrow());
        assertEquals("oai-weather",ui.path("realtimeSource").asText());assertEquals(2,ui.path("citations").size());
        JsonNode call=ModelGateway.JSON.readTree(f.up.stream().filter(v->v.contains("function_call_output")).findFirst().orElseThrow());String text=call.path("item").path("output").asText();
        assertFalse(text.toLowerCase(java.util.Locale.ROOT).contains("oai-weather"));JsonNode model=ModelGateway.JSON.readTree(text);
        assertTrue(model.path("answer").asText().contains("OpenAI real-time weather data"));assertTrue(model.path("sourceNotice").asText().contains("Do not invent"));
        assertEquals(1,model.path("citations").size());assertEquals("https://example.org/report",model.path("citations").path(0).path("url").asText());assertFalse(model.has("realtimeSource"));f.bridge.close(false);
    }
    @Test void searchFailuresLogOnlyFixedCategoriesAndNeverExceptionDetails(){
        List<String> logged=new ArrayList<>();java.util.logging.Logger log=java.util.logging.Logger.getLogger(RealtimeBridge.class.getName());
        java.util.logging.Handler handler=new java.util.logging.Handler(){public void publish(java.util.logging.LogRecord r){logged.add(r.getMessage());}public void flush(){}public void close(){}};
        log.addHandler(handler);
        try{Fixture f=new Fixture(true,(key,query,zone)->{throw new java.io.IOException("PRIVATE query and key");},null);f.call("completed");f.tasks.remove(0).run();assertEquals(1,f.searches.get());f.bridge.close(false);}
        finally{log.removeHandler(handler);}
        assertEquals(List.of("Realtime web search failure: UPSTREAM"),logged);assertFalse(logged.get(0).contains("PRIVATE"));
        assertEquals("NO_SOURCE",RealtimeBridge.searchFailureCategory(new RealtimeWebSearch.Failure(RealtimeWebSearch.FailureCode.NO_SOURCE)));
        assertEquals("NO_SEARCH",RealtimeBridge.searchFailureCategory(new RealtimeWebSearch.Failure(RealtimeWebSearch.FailureCode.NO_SEARCH)));
        assertEquals("TIMEOUT",RealtimeBridge.searchFailureCategory(new java.net.SocketTimeoutException()));
        assertEquals("BUSY",RealtimeBridge.searchFailureCategory(new RejectedExecutionException()));
    }
}
