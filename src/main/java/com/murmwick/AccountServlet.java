package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.KeySpec;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.*;
import javax.crypto.spec.*;

/** Invitation-only accounts. Credentials are never placed in source or logs. */
public final class AccountServlet extends HttpServlet {
    static final int SESSION_SECONDS=600;
    private static final String USER="murmwick.account.id", EMAIL="murmwick.account.email";
    private static final Map<String, long[]> FAILURES=new ConcurrentHashMap<>();
    static Properties config() throws IOException {
        String path=System.getProperty("murmwick.account.config","/var/lib/murmwick/account-config.properties");
        if(path.isBlank())throw new IOException("Account configuration path is empty");
        Properties p=new Properties();try(InputStream i=Files.newInputStream(Paths.get(path))){p.load(i);}return p;
    }
    static int databaseConnectTimeout(Properties config) throws SQLException {
        if (SingleDatabase.mobileCompute(config) && SingleDatabase.enabled(config)) return 12_000;
        return SingleDatabase.enabled(config) ? 2_000 : 3_000;
    }
    static int databaseSocketTimeout(Properties p){
        if (SingleDatabase.mobileCompute(p) && "single-database".equals(p.getProperty("storage.topology"))) return 45_000;
        return "single-database".equals(p.getProperty("storage.topology"))?15_000:"true".equals(p.getProperty("storage.replicated"))?90_000:15_000;
    }
    static Connection db(Properties p)throws SQLException{
        if("true".equals(p.getProperty("storage.replicated"))&&"atomic".equals(p.getProperty("storage.transactionMode"))){
            Connection scoped=AtomicDatabase.borrowed(p);if(scoped!=null)return scoped;
        }
        return unscopedDb(p);
    }
    static String jdbcUrl(Properties p,String key)throws SQLException {
        String url=p.getProperty(key);if(url==null)throw new SQLException("Database URL is not configured");if(!ReplicaAuthority.enabled(p))return url;
        String[] parts=url.split("\\?",2);java.util.List<String> parameters=new java.util.ArrayList<>();java.util.Set<String> controlled=java.util.Set.of("autoreconnect","autoreconnectforpools","reconnectattxend","allowmultiqueries","connecttimeout","sockettimeout","useserverprepstmts","cacheprepstmts","prepstmtcachesize","prepstmtcachesqllimit","holdresultsopenoverstatementclose","donttrackopenresources","servertimezone","connectiontimezone","forceconnectiontimezonetosession");
        if(parts.length==2)for(String option:parts[1].split("&")){String name;try{name=java.net.URLDecoder.decode(option.split("=",2)[0],java.nio.charset.StandardCharsets.UTF_8).toLowerCase(java.util.Locale.ROOT);}catch(IllegalArgumentException invalid){throw new SQLException("Invalid replicated JDBC option");}if(!controlled.contains(name))parameters.add(option);}
        boolean pooled=SingleDatabase.enabled(p)&&"true".equals(p.getProperty("storage.single.pool.enabled","false"));
        parameters.addAll(java.util.List.of("autoReconnect=false","autoReconnectForPools=false","reconnectAtTxEnd=false","allowMultiQueries=false","connectTimeout="+databaseConnectTimeout(p),"socketTimeout="+databaseSocketTimeout(p),"useServerPrepStmts=true","cachePrepStmts="+pooled,"connectionTimeZone=UTC","forceConnectionTimeZoneToSession=true"));
        if(pooled)parameters.addAll(java.util.List.of("prepStmtCacheSize=64","prepStmtCacheSqlLimit=4096","holdResultsOpenOverStatementClose=false","dontTrackOpenResources=false"));return parts[0]+"?"+String.join("&",parameters);
    }
    static Connection unscopedDb(Properties p)throws SQLException{return unscopedDb(p,null);}
    static Connection unscopedDb(Properties p,ReplicaAuthority.CheckedOpen checked)throws SQLException{
        if(checked!=null)ReplicaAuthority.validateCheckedOpen(p,checked);
        boolean replicated=ReplicaAuthority.enabled(p);FileStorage active=FileStorage.active;
        if(active!=null&&(active.replicated||replicated)){
            if(!active.replicated||!replicated)throw new SQLException("Replicated storage mode changed; restart the coordinator");
            ReplicaAuthority.sameRouting(active.config,p);
        }
        try{Class.forName("com.mysql.cj.jdbc.Driver",true,AccountServlet.class.getClassLoader());}catch(ClassNotFoundException e){throw new SQLException("Database driver unavailable",e);}
        Properties connection=new Properties();connection.setProperty("user",p.getProperty("db.user"));connection.setProperty("password",p.getProperty("db.password"));connection.setProperty("connectTimeout",Integer.toString(databaseConnectTimeout(p)));connection.setProperty("socketTimeout",Integer.toString(databaseSocketTimeout(p)));
        Connection opened=SingleDatabaseConnections.open(p,"db.url",()->DriverManager.getConnection(jdbcUrl(p,"db.url"),connection));
        try{
            // Existing TIMESTAMP values are preserved; each new SQL session uses UTC.
            try(Statement timezone=opened.createStatement()){timezone.execute("SET SESSION time_zone='+00:00'");}
            return checked==null?ReplicaAuthority.checked(opened,p):ReplicaAuthority.checked(opened,p,checked);
        }catch(SQLException failure){try{opened.close();}catch(SQLException ignored){}throw failure;}
    }
    static boolean activeSession(HttpSession s) {
        if(s==null||!(s.getAttribute(USER) instanceof Long)||!(s.getAttribute("murmwick.account.hash") instanceof byte[]))return false;
        try(Connection c=db(config());PreparedStatement q=c.prepareStatement("SELECT password_hash,email,generation FROM users WHERE id=? AND active=1")){
            q.setLong(1,(Long)s.getAttribute(USER));try(ResultSet r=q.executeQuery()){return r.next()&&MessageDigest.isEqual((byte[])s.getAttribute("murmwick.account.hash"),r.getBytes(1))&&Objects.equals(s.getAttribute(EMAIL),r.getString(2))&&Objects.equals(s.getAttribute("murmwick.account.generation"),r.getString(3));}
        }catch(Exception e){throw StorageFailure.unavailable();}
    }
    static boolean idleEnabled(Properties p){return "true".equals(p.getProperty("account.idle.enabled"));}
    @FunctionalInterface private interface IdleWork<T>{T run(Connection c)throws Exception;}
    private static <T>T idleTransaction(Properties p,IdleWork<T> work)throws Exception{
        Connection borrowed=AtomicDatabase.borrowed(p);if(borrowed!=null)return work.run(borrowed);
        try(Connection c=db(p)){c.setAutoCommit(false);try{T result=work.run(c);c.commit();return result;}catch(Exception failure){c.rollback();throw failure;}}
    }
    private static long idleRemaining(Properties p,HttpSession session)throws Exception{
        if(!activeSession(session))return 0;
        String nonce=(String)session.getAttribute(AccountIdleSessions.ATTRIBUTE),generation=(String)session.getAttribute("murmwick.account.generation");long user=(Long)session.getAttribute(USER);
        return idleTransaction(p,c->AccountIdleSessions.remaining(c,nonce,user,generation));
    }
    static boolean idleEntry(Connection c,HttpSession session)throws Exception{
        return idleEntryRemaining(c,session)>0;
    }
    private static long idleEntryRemaining(Connection c,HttpSession session)throws Exception{
        if(!activeSession(session))return 0;
        String nonce=(String)session.getAttribute(AccountIdleSessions.ATTRIBUTE),generation=(String)session.getAttribute("murmwick.account.generation");
        return AccountIdleSessions.remaining(c,nonce,(Long)session.getAttribute(USER),generation);
    }
    static long providerIdle(FileStorage service,HttpSession session,boolean accountRequired)throws Exception{
        if(!idleEnabled(service.config))return Long.MAX_VALUE;
        if(session==null||!(session.getAttribute(USER) instanceof Long)){
            if(accountRequired)throw new StorageFailure(401,"SESSION_ENDED","登录会话已结束，请重新登录原账户。");
            return Long.MAX_VALUE;
        }
        long remaining=service.atomic.database.run(UUID.randomUUID().toString(),c->{service.atomic.transientCapacity(c,AccountIdleSessions.LOGIN_PHYSICAL_BOUND);return idleEntryRemaining(c,session);});
        if(remaining<=0)throw new StorageFailure(401,"SESSION_ENDED","登录会话已结束，请重新登录原账户。");return remaining;
    }
    static byte[] hash(String password,byte[] salt)throws GeneralSecurityException {KeySpec spec=new PBEKeySpec(password.toCharArray(),salt,600000,256);return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();}
    static byte[] crypt(boolean encrypt,byte[] input,byte[] key,byte[] iv,String aad)throws GeneralSecurityException {Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(encrypt?Cipher.ENCRYPT_MODE:Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));return c.doFinal(input);}
    private void respond(HttpServletResponse r,int status,Object value)throws IOException {r.setStatus(status);r.setContentType("application/json;charset=UTF-8");r.setHeader("Cache-Control","no-store");ModelGateway.JSON.writeValue(r.getOutputStream(),value);}
    private void fail(HttpServletResponse r,int status,String text)throws IOException {respond(r,status,ModelGateway.JSON.createObjectNode().put("error",text));}
    private void unavailable(HttpServletResponse res)throws IOException{respond(res,503,ModelGateway.JSON.createObjectNode().put("error","服务器故障，请等待恢复").put("code","CLUSTER_UNAVAILABLE"));}
    protected void doGet(HttpServletRequest req,HttpServletResponse res)throws IOException {
        if(req.getParameter("sessionStatus")!=null){
            try{Properties p=config();HttpSession s=req.getSession(false);if(!idleEnabled(p)){fail(res,404,"此查询当前不可用。");return;}
                long remaining=idleRemaining(p,s);ObjectNode out=ModelGateway.JSON.createObjectNode().put("signedIn",remaining>0);
                if(remaining>0)out.put("email",(String)s.getAttribute(EMAIL)).put("remainingMs",remaining);respond(res,200,out);
            }catch(StorageFailure e){respond(res,e.status,ModelGateway.JSON.createObjectNode().put("code",e.code).put("error",e.getMessage()));}
            catch(Exception e){unavailable(res);}return;
        }
        HttpSession session=req.getSession(false);if(!activeSession(session)){respond(res,200,ModelGateway.JSON.createObjectNode().put("signedIn",false));return;}
        if("1".equals(req.getParameter("desktopIdentity"))){
            respond(res,200,ModelGateway.JSON.createObjectNode().put("signedIn",true).put("email",(String)session.getAttribute(EMAIL)));return;
        }
        try {Properties p=config();long id=(Long)session.getAttribute(USER);ObjectNode out=ModelGateway.JSON.createObjectNode().put("signedIn",true).put("email",(String)session.getAttribute(EMAIL));ObjectNode keys=out.putObject("keys");
            ArrayNode ring=out.putArray("keyRing");byte[] vault=Base64.getDecoder().decode(p.getProperty("vault.key"));
            try(Connection c=db(p)){try(PreparedStatement q=c.prepareStatement("SELECT u.display_name,a.jpeg FROM users u LEFT JOIN murmwick_account_avatars a ON a.user_id=u.id AND a.owner_generation=u.generation WHERE u.id=? AND u.generation=? AND u.active=1")){q.setLong(1,id);q.setString(2,(String)session.getAttribute("murmwick.account.generation"));try(ResultSet r=q.executeQuery()){if(!r.next())throw new SQLException("Account changed");String name=r.getString(1);if(name!=null&&!name.isBlank())out.put("displayName",name);byte[] image=r.getBytes(2);if(image!=null)out.put("avatar",Base64.getEncoder().encodeToString(image));}}
                c.setAutoCommit(false);try{Keyring.migrate(c,vault,id);c.commit();}catch(Exception e){c.rollback();throw e;}finally{c.setAutoCommit(true);}try(PreparedStatement q=c.prepareStatement("SELECT id,provider,label,nonce,ciphertext,selected FROM api_keys WHERE user_id=? AND provider=? ORDER BY created_at,id")){q.setLong(1,id);q.setString(2,Catalog.OPEN_PROVIDER);try(ResultSet r=q.executeQuery()){while(r.next()){String keyId=r.getString(1),provider=r.getString(2);boolean selected=r.getBoolean(6);ring.addObject().put("id",keyId).put("provider",provider).put("label",r.getString(3)).put("selected",selected);if(selected)keys.put(provider,Keyring.decrypt(id,provider,keyId,r.getBytes(4),r.getBytes(5),vault));}}}
                if("1".equals(req.getParameter("bootstrap"))){
                    // This bundle is meaningful only inside the existing certified request scope.
                    Connection borrowed=AtomicDatabase.borrowed(p);if(borrowed==null)throw StorageFailure.unavailable();
                    out.set("workspaceBootstrap",ConversationPages.load(c,id,(String)session.getAttribute("murmwick.account.generation"),ModelGateway.JSON.createObjectNode().put("paginationProtocol",1).put("offset",0)));
                }
            }respond(res,200,out);
        }catch(Exception e){getServletContext().log("Murmwick account backend failure: "+e.getClass().getSimpleName()+(e instanceof SQLException?" SQLState="+((SQLException)e).getSQLState():""));unavailable(res);}
    }
    private byte[] hashedForSession(HttpSession s)throws Exception {try(Connection c=db(config());PreparedStatement q=c.prepareStatement("SELECT password_hash FROM users WHERE id=?")){q.setLong(1,(Long)s.getAttribute(USER));try(ResultSet r=q.executeQuery()){if(!r.next())throw new SQLException();return r.getBytes(1);}}}
    protected void doPost(HttpServletRequest req,HttpServletResponse res)throws IOException {
        String origin=req.getHeader("Origin");
        if(!"web".equals(req.getHeader("X-Murmwick-Client"))||!DeploymentConfig.allowsOrigin(origin)||req.getContentType()==null||!req.getContentType().toLowerCase(Locale.ROOT).startsWith("application/json")){fail(res,403,"请求来源无效。");return;}
        byte[] data=req.getInputStream().readNBytes(16385);if(data.length>16384){fail(res,413,"请求过大。");return;}
        JsonNode body;try{body=ModelGateway.JSON.readTree(data);}catch(Exception e){fail(res,400,"请求无效。");return;}if(body==null||!body.isObject()){fail(res,400,"请求无效。");return;}
        String action=body.path("action").asText();HttpSession session=req.getSession(false);
        if(action.equals("logout")){if(session!=null&&session.getAttribute(USER)!=null&&!Objects.equals(session.getAttribute(EMAIL),body.path("expectedEmail").asText())){fail(res,409,"账户已在另一个标签页更改，请刷新后重试。");return;}
            try{Properties p=config();if(idleEnabled(p)&&session!=null&&session.getAttribute(USER) instanceof Long user){String nonce=(String)session.getAttribute(AccountIdleSessions.ATTRIBUTE),generation=(String)session.getAttribute("murmwick.account.generation");idleTransaction(p,c->{AccountIdleSessions.revoke(c,nonce,user,generation);return null;});}}
            catch(StorageFailure e){respond(res,e.status,ModelGateway.JSON.createObjectNode().put("code",e.code).put("error",e.getMessage()));return;}catch(Exception e){unavailable(res);return;}
            if(session!=null){session.removeAttribute(USER);session.removeAttribute(EMAIL);session.removeAttribute(AccountIdleSessions.ATTRIBUTE);req.changeSessionId();}respond(res,200,ModelGateway.JSON.createObjectNode().put("ok",true));return;}
        try {Properties p=config();
            if(action.equals("userActivity")&&idleEnabled(p)){
                if(!activeSession(session)){respond(res,200,ModelGateway.JSON.createObjectNode().put("signedIn",false));return;}
                if(!Objects.equals(session.getAttribute(EMAIL),body.path("expectedEmail").asText())){fail(res,409,"账户已在另一个标签页更改，请刷新后重试。");return;}
                JsonNode age=body.path("activityAgeMs");if(!age.isIntegralNumber()||!age.canConvertToInt()||age.intValue()<0||age.intValue()>AccountIdleSessions.MAX_ACTIVITY_AGE_MILLIS){fail(res,400,"活动时间无效。");return;}
                String nonce=(String)session.getAttribute(AccountIdleSessions.ATTRIBUTE),generation=(String)session.getAttribute("murmwick.account.generation");long user=(Long)session.getAttribute(USER);
                long remaining=nonce==null?0:idleTransaction(p,c->AccountIdleSessions.touch(c,nonce,user,generation,age.intValue()));
                ObjectNode out=ModelGateway.JSON.createObjectNode().put("signedIn",remaining>0);if(remaining>0)out.put("email",(String)session.getAttribute(EMAIL)).put("remainingMs",remaining);respond(res,200,out);return;
            }
            if(action.equals("loginStatus")){
                if(!"true".equals(p.getProperty("storage.replicated"))||!"atomic".equals(p.getProperty("storage.transactionMode"))){fail(res,400,"此查询当前不可用。");return;}
                String ip=req.getHeader("X-Real-IP");if(ip==null)ip=req.getRemoteAddr();
                try{respond(res,200,AtomicLoginThrottle.status(p,body.path("operationId").asText(),body.path("email").asText().trim().toLowerCase(Locale.ROOT),ip));}
                catch(StorageFailure denied){respond(res,denied.status,ModelGateway.JSON.createObjectNode().put("code",denied.code).put("error",denied.getMessage()));}return;
            }
            if(action.equals("login")){
                String ip=req.getHeader("X-Real-IP");if(ip==null)ip=req.getRemoteAddr();final String address=ip;boolean atomic="atomic".equals(p.getProperty("storage.transactionMode"))&&"true".equals(p.getProperty("storage.replicated"));
                String email=body.path("email").asText("").trim().toLowerCase(Locale.ROOT),password=body.path("password").asText("");
                AtomicLoginThrottle.Attempt attempt=atomic?AtomicLoginThrottle.begin(p,body.path("operationId").asText(),address,email,password):null;
                if(attempt!=null&&(attempt.priorStatus()==401||attempt.priorStatus()==429)){fail(res,attempt.priorStatus(),attempt.priorStatus()==429?"尝试次数过多，请稍后再试。":"邮箱或密码不正确。");return;}
                if(!atomic){long now=System.currentTimeMillis();long[] attempts=FAILURES.computeIfAbsent(address,k->new long[]{0,now});synchronized(attempts){if(now-attempts[1]>900000){attempts[0]=0;attempts[1]=now;}if(attempts[0]>=8){fail(res,429,"尝试次数过多，请稍后再试。");return;}attempts[0]++;}}
                if(email.length()>254||password.length()>256){if(atomic)AtomicLoginThrottle.complete(p,attempt,false);fail(res,401,"邮箱或密码不正确。");return;}
                byte[] salt=new byte[16],expectedHash=new byte[32];long id=0;String generation=null;try(Connection c=db(p);PreparedStatement q=c.prepareStatement("SELECT id, password_salt, password_hash,generation FROM users WHERE email=? AND active=1")){q.setString(1,email);try(ResultSet r=q.executeQuery()){if(r.next()){id=r.getLong(1);salt=r.getBytes(2);expectedHash=r.getBytes(3);generation=r.getString(4);}}}
                if(!MessageDigest.isEqual(hash(password,salt),expectedHash)||id==0){if(atomic)AtomicLoginThrottle.complete(p,attempt,false);fail(res,401,"邮箱或密码不正确。");return;}
                if(idleEnabled(p)){
                    if(!atomic)throw new SQLException("Idle account sessions require the durable login protocol");
                    final long accountId=id;final String accountGeneration=generation;
                    long remaining=idleTransaction(p,c->AccountIdleSessions.createOrRecover(c,attempt.operation(),accountId,accountGeneration,attempt.fresh()));
                    if(remaining==0){respond(res,200,ModelGateway.JSON.createObjectNode().put("ok",false).put("code","SESSION_ENDED"));return;}
                }
                if(atomic)AtomicLoginThrottle.complete(p,attempt,true);else FAILURES.remove(address);
                session=req.getSession(true);req.changeSessionId();session.setAttribute(USER,id);session.setAttribute(EMAIL,email);session.setAttribute("murmwick.account.hash",expectedHash);session.setAttribute("murmwick.account.generation",generation);if(idleEnabled(p))session.setAttribute(AccountIdleSessions.ATTRIBUTE,attempt.operation());session.setMaxInactiveInterval(SESSION_SECONDS);respond(res,200,ModelGateway.JSON.createObjectNode().put("ok",true));return;
            }
            if(!activeSession(session)){fail(res,401,"请先登录。");return;}
            if(!Objects.equals(session.getAttribute(EMAIL),body.path("expectedEmail").asText())){fail(res,409,"账户已在另一个标签页更改，请刷新后重试。");return;}
            if(action.equals("setAvatar")){
                byte[] image=AccountAvatar.decode(body.path("avatar"));
                long id=(Long)session.getAttribute(USER);String generation=(String)session.getAttribute("murmwick.account.generation");
                idleTransaction(p,c->{AccountAvatar.replace(c,id,generation,image);return null;});
                respond(res,200,ModelGateway.JSON.createObjectNode().put("ok",true));return;
            }
            if(action.equals("desktopGrant")){
                String challenge=body.path("challenge").asText();
                if(!DesktopConnection.token(challenge)){fail(res,400,"桌面连接请求无效。");return;}
                String code=DesktopConnection.issue(p,(Long)session.getAttribute(USER),(String)session.getAttribute("murmwick.account.generation"),
                    (byte[])session.getAttribute("murmwick.account.hash"),(String)session.getAttribute(AccountIdleSessions.ATTRIBUTE),
                    challenge,body.path("model").asText(),java.time.Instant.now(),body.path("syncChats").asBoolean(false));
                respond(res,200,ModelGateway.JSON.createObjectNode().put("code",code));return;
            }
            if(action.equals("changePassword")){
                String old=body.path("currentPassword").asText(""),next=body.path("newPassword").asText("");
                if(next.length()<12||next.length()>256||old.length()>256){fail(res,400,"新密码须为 12–256 个字符。");return;}
                boolean atomic="atomic".equals(p.getProperty("storage.transactionMode"))&&"true".equals(p.getProperty("storage.replicated"));
                AtomicLoginThrottle.Attempt attempt=atomic?AtomicLoginThrottle.beginPasswordChange(p,body.path("operationId").asText(),(Long)session.getAttribute(USER),(String)session.getAttribute("murmwick.account.generation"),(String)session.getAttribute(EMAIL),old,next):null;
                if(attempt!=null&&(attempt.priorStatus()==403||attempt.priorStatus()==429)){fail(res,attempt.priorStatus(),attempt.priorStatus()==429?"尝试次数过多，请稍后再试。":"当前密码不正确。");return;}
                if(!atomic){long now=System.currentTimeMillis();long[] previous=(long[])session.getAttribute("murmwick.password.attempts");long[] attempts=previous==null||now-previous[1]>900000?new long[]{0,now}:previous.clone();if(attempts[0]>=8){fail(res,429,"尝试次数过多，请稍后再试。");return;}attempts[0]++;session.setAttribute("murmwick.password.attempts",attempts);}
                long id=(Long)session.getAttribute(USER);try(Connection c=db(p);PreparedStatement q=c.prepareStatement("SELECT password_salt,password_hash FROM users WHERE id=? AND active=1")){
                    q.setLong(1,id);try(ResultSet r=q.executeQuery()){if(!r.next()||!MessageDigest.isEqual(hash(old,r.getBytes(1)),r.getBytes(2))){if(atomic)AtomicLoginThrottle.complete(p,attempt,403);fail(res,403,"当前密码不正确。");return;}}
                    byte[] salt=new byte[16];new SecureRandom().nextBytes(salt);byte[] hashed=hash(next,salt);
                    try(PreparedStatement u=c.prepareStatement("UPDATE users SET password_salt=?,password_hash=? WHERE id=?")){u.setBytes(1,salt);u.setBytes(2,hashed);u.setLong(3,id);u.executeUpdate();}
                }if(atomic)AtomicLoginThrottle.complete(p,attempt,true);session.removeAttribute("murmwick.password.attempts");session.setAttribute("murmwick.account.hash",hashedForSession(session));req.changeSessionId();respond(res,200,ModelGateway.JSON.createObjectNode().put("ok",true));return;
            }
            if(action.equals("addKey")||action.equals("selectKey")||action.equals("deleteKey")){
                String provider=body.path("provider").asText(),id=body.path("id").asText(""),value=body.path("key").asText("").trim(),label=body.path("label").asText("").trim();long user=(Long)session.getAttribute(USER);
                Catalog.requireOpen(provider);
                if((!action.equals("addKey")&&!id.matches("[0-9a-f-]{36}"))||(action.equals("addKey")&&(label.isBlank()||label.length()>120||value.length()>4096||!value.matches("[\\x21-\\x7e]+")))){fail(res,400,"密钥信息无效。");return;}
                try(Connection c=db(p)){c.setAutoCommit(false);try{Keyring.migrate(c,Base64.getDecoder().decode(p.getProperty("vault.key")),user);
                    if(action.equals("addKey")){try(PreparedStatement count=c.prepareStatement("SELECT COUNT(*) FROM api_keys WHERE user_id=?")){count.setLong(1,user);try(ResultSet r=count.executeQuery()){r.next();if(r.getInt(1)>=100){c.rollback();fail(res,400,"每个账户最多保存 100 个密钥。");return;}}}id=Keyring.add(c,user,provider,label,value,Base64.getDecoder().decode(p.getProperty("vault.key")));Keyring.select(c,user,provider,id);}
                    else if(action.equals("selectKey"))Keyring.select(c,user,provider,id);
                    else{try(PreparedStatement q=c.prepareStatement("DELETE FROM api_keys WHERE id=? AND user_id=? AND provider=?")){q.setString(1,id);q.setLong(2,user);q.setString(3,provider);if(q.executeUpdate()!=1){c.rollback();fail(res,404,"密钥不存在。");return;}}}
                    c.commit();respond(res,200,ModelGateway.JSON.createObjectNode().put("ok",true));return;
                }catch(SQLIntegrityConstraintViolationException e){c.rollback();fail(res,409,"该密钥已存在于此账户。");return;}catch(SQLException e){c.rollback();if("45000".equals(e.getSQLState())){fail(res,404,"密钥不存在。");return;}throw e;}catch(Exception e){c.rollback();throw e;}}
            }
            if(action.equals("saveKey")){fail(res,409,"密钥管理已更新，请刷新页面。");return;}
            fail(res,400,"操作无效。");
        }catch(StorageFailure e){respond(res,e.status,ModelGateway.JSON.createObjectNode().put("code",e.code).put("error",e.getMessage()));}
        catch(Exception e){getServletContext().log("Murmwick account backend failure: "+e.getClass().getSimpleName()+(e instanceof SQLException?" SQLState="+((SQLException)e).getSQLState():""));unavailable(res);}
    }
}
