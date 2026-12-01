package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Active, same-session text streams only. Disconnects alone still allow receipt recovery. */
final class ChatStreamStop implements AutoCloseable {
    private static final ConcurrentHashMap<String,ChatStreamStop> ACTIVE=new ConcurrentHashMap<>();
    private final String operation,sessionId,tab,email;
    private final Object account,generation,guest;
    private Runnable cancelTransport;
    private boolean requested,finished;

    static ChatStreamStop register(HttpSession session,JsonNode request,String operation)throws IOException {
        var stop=new ChatStreamStop(session,request,operation);
        if(ACTIVE.putIfAbsent(operation,stop)!=null)throw new IOException("Chat stream is already registered");
        return stop;
    }
    private ChatStreamStop(HttpSession session,JsonNode request,String operation){
        this.operation=operation;sessionId=session.getId();tab=request.path("ownerTab").asText();
        email=request.path("expectedEmail").asText();account=session.getAttribute("murmwick.account.id");
        generation=session.getAttribute("murmwick.account.generation");
        guest=account==null?session.getAttribute(GuestSessionServlet.IDENTITY):null;
    }
    static boolean request(HttpSession session,JsonNode data,String operation){
        var stream=ACTIVE.get(operation);
        if(stream==null||session==null)return false;
        try{
            if(!stream.sessionId.equals(session.getId())||!stream.tab.equals(data.path("ownerTab").asText())
                ||!stream.email.equals(data.path("expectedEmail").asText())
                ||!Objects.equals(stream.account,session.getAttribute("murmwick.account.id"))
                ||!Objects.equals(stream.generation,session.getAttribute("murmwick.account.generation"))
                ||(stream.account==null&&!Objects.equals(stream.guest,session.getAttribute(GuestSessionServlet.IDENTITY))))return false;
        }catch(IllegalStateException ended){return false;}
        return stream.request();
    }
    private boolean request(){
        Runnable cancel;
        synchronized(this){
            if(finished)return false;
            if(requested)return true;
            requested=true;cancel=cancelTransport;
        }
        if(cancel!=null)cancel.run();
        return true;
    }
    void attach(Runnable cancel){
        synchronized(this){
            if(!requested){cancelTransport=cancel;return;}
        }
        cancel.run();
    }
    synchronized void check()throws IOException {if(requested)throw new IOException("Chat stream stopped");}
    synchronized boolean requested(){return requested;}
    synchronized boolean finish(){finished=true;cancelTransport=null;return requested;}
    @Override public void close(){finish();ACTIVE.remove(operation,this);}
}
