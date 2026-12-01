package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.*;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** One shared JVM slot covers body expansion, SQL result loading and response
 * serialization. Small status and session-control requests bypass it. Bounded
 * login, authenticated avatar changes and small chat saves each have a one-request slot.
 * The first 16 KiB are bounded even when a client lies about Content-Length. */
final class HeavyRequestBody implements AutoCloseable {
    static final int SMALL_LIMIT=16*1024;
    private static final Semaphore LOGIN_SLOT=new Semaphore(1);
    private static final Semaphore AVATAR_SLOT=new Semaphore(1);
    private static final Semaphore CHAT_SAVE_SLOT=new Semaphore(1);
    private final Runnable release;
    private final AtomicBoolean closed=new AtomicBoolean();
    final byte[] bytes;
    private HeavyRequestBody(byte[] bytes,Runnable release){this.bytes=bytes;this.release=release;}
    static HeavyRequestBody read(HttpServletRequest request,int limit,String endpoint)throws IOException {
        InputStream stream=request.getInputStream();byte[] first=stream.readNBytes(Math.min(limit,SMALL_LIMIT)+1);
        if(first.length>limit)throw tooLarge();
        boolean light=false,login=false,avatar=false,chatSave=false;
        JsonNode chatPage=null;
        if(first.length<=SMALL_LIMIT){
            try(var parser=ModelGateway.JSON.getFactory().createParser(first)){
                parser.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                JsonNode parsed=ModelGateway.JSON.readTree(parser);
                if(parser.nextToken()==null){
                    light=smallRequest(endpoint,parsed);login=boundedLogin(endpoint,parsed);
                    avatar=boundedAvatar(endpoint,parsed,request);
                    chatSave=boundedChatSave(endpoint,parsed,request);
                    if("/api/workspace".equals(endpoint) && isChatPage(parsed)) chatPage=parsed;
                }
            }catch(com.fasterxml.jackson.core.JsonProcessingException malformed){/* Normal parser reports invalid JSON. */}
        }
        Runnable release=null;
        if(login){
            if(!LOGIN_SLOT.tryAcquire())throw new StorageFailure(429,"ACCOUNT_BUSY","服务器正在处理登录请求，请保留原操作编号后查询或重试。");
            release=LOGIN_SLOT::release;
        }else if(avatar){
            if(!AVATAR_SLOT.tryAcquire())throw new StorageFailure(429,"AVATAR_BUSY","头像正在保存，请稍后重试。");
            release=AVATAR_SLOT::release;
        }else if(chatSave){
            if(!CHAT_SAVE_SLOT.tryAcquire())throw new StorageFailure(429,"CHAT_SAVE_BUSY","聊天正在同步，请稍后重试。");
            release=CHAT_SAVE_SLOT::release;
        }else if(!light){
            ProviderAdmission.Lease lease;
            if(chatPage!=null && ownsSession(request,chatPage.path("expectedEmail").textValue()))
                lease=ProviderAdmission.enterChatRead();
            else if("/api/guest-session".equals(endpoint))
                lease=ProviderAdmission.enterGuest();
            else lease=ProviderAdmission.tryEnter();
            if(lease==null)throw new StorageFailure(429,"MEMORY_BUSY","服务器正在处理大型请求，请保留原操作编号后查询或重试。");
            release=lease::close;
        }
        try{
            if(first.length<=SMALL_LIMIT)return new HeavyRequestBody(first,release);
            byte[] rest=stream.readNBytes(limit+1-first.length);
            if(first.length+rest.length>limit)throw tooLarge();
            byte[] body=new byte[first.length+rest.length];System.arraycopy(first,0,body,0,first.length);System.arraycopy(rest,0,body,first.length,rest.length);
            return new HeavyRequestBody(body,release);
        }catch(Throwable failure){if(release!=null)release.run();throw failure;}
    }
    // A legacy or large-page read still holds the sole heavy permit while loading
    // data. A small, authenticated page request can wait briefly for it.
    private static boolean isChatPage(JsonNode data) {
        if (data==null || !data.isObject() || !"listChats".equals(data.path("action").textValue())
                || !data.path("paginationProtocol").isInt() || data.path("paginationProtocol").intValue()!=1) return false;
        JsonNode owner=data.path("expectedEmail"),offset=data.path("offset"),snapshot=data.path("snapshot");
        if (!owner.isTextual() || owner.textValue().isBlank() || owner.textValue().length()>254) return false;
        if (!offset.isMissingNode() && (!offset.isInt() || offset.intValue()<0 || offset.intValue()>ConversationPages.MAX_CHATS)) return false;
        if (snapshot.isMissingNode() ? offset.asInt()>0 : !snapshot.isTextual() || !snapshot.textValue().matches("[0-9a-f]{64}")) return false;
        return data.size()==3+(offset.isMissingNode()?0:1)+(snapshot.isMissingNode()?0:1);
    }
    private static boolean ownsSession(HttpServletRequest request,String email) {
        HttpSession session=request.getSession(false);
        try {
            return session!=null && session.getAttribute("murmwick.account.id") instanceof Long
                && email.equals(session.getAttribute("murmwick.account.email"));
        } catch (IllegalStateException ended) {
            return false;
        }
    }
    private static boolean boundedLogin(String endpoint,JsonNode value){
        if(!"/api/account".equals(endpoint)||value==null||!value.isObject()||value.size()!=4)return false;
        Set<String> fields=Set.of("action","email","password","operationId");
        var names=value.fieldNames();while(names.hasNext()){String name=names.next();if(!fields.contains(name)||!value.path(name).isTextual())return false;}
        if(!"login".equals(value.path("action").asText())||value.path("email").asText().length()>254||value.path("password").asText().length()>256)return false;
        return canonicalOperationId(value.path("operationId").textValue());
    }
    private static boolean boundedAvatar(String endpoint,JsonNode value,HttpServletRequest request){
        if (!"/api/account".equals(endpoint) || value==null || !value.isObject() || value.size()!=4
                || !"setAvatar".equals(value.path("action").textValue())) return false;
        String email=value.path("expectedEmail").textValue();
        JsonNode image=value.path("avatar");
        return email!=null && !email.isBlank() && email.length()<=254
            && (image.isNull() || (image.isTextual() && image.textValue().length()<=AccountAvatar.MAX_ENCODED_CHARS))
            && canonicalOperationId(value.path("operationId").textValue()) && ownsSession(request,email);
    }
    private static boolean boundedChatSave(String endpoint,JsonNode value,HttpServletRequest request){
        if (!"/api/workspace".equals(endpoint) || value==null || !value.isObject() || value.size()!=7
                || !"saveChat".equals(value.path("action").textValue())) return false;
        String email=value.path("expectedEmail").textValue(),id=value.path("id").textValue(),title=value.path("title").textValue();
        JsonNode revision=value.path("revision");
        return email!=null && !email.isBlank() && email.length()<=254
            && id!=null && id.matches("[A-Za-z0-9_-]{1,100}") && title!=null && !title.isBlank() && title.length()<=200
            && revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue()>=0
            && value.path("data").isObject() && canonicalOperationId(value.path("operationId").textValue())
            && ownsSession(request,email);
    }
    private static boolean canonicalOperationId(String operation){
        if(operation==null||operation.length()!=36)return false;
        try{return java.util.UUID.fromString(operation).toString().equals(operation);}catch(IllegalArgumentException invalid){return false;}
    }
    private static boolean smallRequest(String endpoint,JsonNode value){
        if(value==null||!value.isObject())return false;
        // Existing result queries, readFile, listChats, guest get/status and
        // provider-operation can all load large payloads: they never bypass.
        if ("/api/account".equals(endpoint)) {
            String action = value.path("action").asText();
            if ("logout".equals(action) || "userActivity".equals(action)) {
                JsonNode email = value.path("expectedEmail");
                if (!email.isTextual() || email.textValue().length() > 254) return false;
                if ("logout".equals(action)) return value.size() == 2;
                JsonNode age = value.path("activityAgeMs");
                return value.size() == 3 && age.isIntegralNumber() && age.canConvertToInt()
                    && age.intValue() >= 0 && age.intValue() <= AccountIdleSessions.MAX_ACTIVITY_AGE_MILLIS;
            }
        }
        Set<String> allowed;
        if("/api/workspace".equals(endpoint)&&"operationSummary".equals(value.path("action").asText()))allowed=Set.of("action","operationId","expectedEmail");
        else if("/api/account".equals(endpoint)&&"loginStatus".equals(value.path("action").asText()))allowed=Set.of("action","operationId","email");
        else return false;
        var names=value.fieldNames();while(names.hasNext())if(!allowed.contains(names.next()))return false;
        return true;
    }
    private static StorageFailure tooLarge(){return new StorageFailure(413,"REQUEST_TOO_LARGE","请求超过限制，请保留原操作编号。");}
    public void close(){if(release!=null&&closed.compareAndSet(false,true))release.run();}
}
