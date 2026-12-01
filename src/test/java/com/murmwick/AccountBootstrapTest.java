package com.murmwick;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import jakarta.servlet.http.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AccountBootstrapTest {
 @Test void bundleUsesOneConfirmedScopeAndNeverReleasesUnconfirmedOrStaleData()throws Exception{
  try(var f=new AtomicTransactionsTest.Fixture()){
   f.p.setProperty("vault.key",Base64.getEncoder().encodeToString(new byte[32]));
   try(Connection c=f.connection();Statement q=c.createStatement()){
    q.execute("UPDATE users SET display_name='Zhongjie Huang' WHERE id=1");
    q.execute(Files.readString(Path.of("deploy/migrations/021_account_avatar.sql")).replace(" ENGINE=InnoDB", ""));
    try(ResultSet keys=c.getMetaData().getImportedKeys(c.getCatalog(),c.getSchema(),"murmwick_account_avatars")){
     assertTrue(keys.next());assertEquals(DatabaseMetaData.importedKeyRestrict,keys.getShort("DELETE_RULE"));
     assertEquals(DatabaseMetaData.importedKeyRestrict,keys.getShort("UPDATE_RULE"));
    }
    q.execute("ALTER TABLE conversations ADD updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP");
    q.execute("CREATE TABLE provider_keys(user_id BIGINT,provider VARCHAR(40),nonce VARBINARY(12),ciphertext VARBINARY(100))");
    q.execute("CREATE TABLE api_keys(id VARCHAR(36),user_id BIGINT,provider VARCHAR(40),label VARCHAR(100),nonce VARBINARY(12),ciphertext VARBINARY(100),selected BOOLEAN,created_at TIMESTAMP)");
    for(int i=0;i<6;i++)q.execute("INSERT INTO conversations(user_id,chat_id,title,payload,revision) VALUES(1,'chat"+i+"','title','{}',1)");
    q.execute("INSERT INTO conversations(user_id,chat_id,title,payload,revision) VALUES(2,'private','other','{}',1)");
   }
   Path config=Files.createTempFile("murmwick-bootstrap-", ".properties");String old=System.getProperty("murmwick.account.config");
   try{
    try(OutputStream out=Files.newOutputStream(config)){f.p.store(out,"test");}System.setProperty("murmwick.account.config",config.toString());
    HttpSession session=mock(HttpSession.class);Map<String,Object> attrs=new HashMap<>(Map.of("murmwick.account.id",1L,"murmwick.account.email","user@example.test","murmwick.account.generation",f.generation,"murmwick.account.hash",f.accountHash));
    when(session.getAttribute(anyString())).thenAnswer(i->attrs.get(i.getArgument(0)));when(session.getAttributeNames()).thenAnswer(i->Collections.enumeration(attrs.keySet()));
    HttpServletRequest req=mock(HttpServletRequest.class);when(req.getMethod()).thenReturn("GET");when(req.getServletPath()).thenReturn("/api/account");when(req.getParameter("bootstrap")).thenReturn("1");when(req.getSession(anyBoolean())).thenReturn(session);
    var servlet=new AccountServlet();var success=new AtomicTransactionsTest.Capture();
    AtomicHttp.run(req,success.response,(a,b)->servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);
    var body=ModelGateway.JSON.readTree(success.bytes.toByteArray());assertEquals(200,success.status.get());assertEquals("Zhongjie Huang",body.path("displayName").asText());assertEquals(1,f.confirms.get());var page=body.path("workspaceBootstrap");assertEquals(6,page.path("total").asInt());assertEquals(4,page.path("chats").size());assertEquals(4,page.path("nextOffset").asInt());assertEquals(64,page.path("snapshot").asText().length());
    f.rejectConfirm.set(true);var unknown=new AtomicTransactionsTest.Capture();AtomicHttp.run(req,unknown.response,(a,b)->servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);assertEquals(503,unknown.status.get());assertFalse(unknown.bytes.toString().contains("workspaceBootstrap"));
    f.rejectConfirm.set(false);int before=f.confirms.get();var rolledBack=new AtomicTransactionsTest.Capture();AtomicHttp.run(req,rolledBack.response,(a,b)->{servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b);try{AccountServlet.db(f.p).rollback();}catch(SQLException e){throw new jakarta.servlet.ServletException(e);}},f.db,f.p,()->{},f.files::transientCapacity);assertEquals(503,rolledBack.status.get());assertEquals(before,f.confirms.get());assertFalse(rolledBack.bytes.toString().contains("workspaceBootstrap"));
    when(req.getParameter("bootstrap")).thenReturn(null);var ordinary=new AtomicTransactionsTest.Capture();AtomicHttp.run(req,ordinary.response,(a,b)->servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);assertTrue(ModelGateway.JSON.readTree(ordinary.bytes.toByteArray()).path("signedIn").asBoolean());assertFalse(ModelGateway.JSON.readTree(ordinary.bytes.toByteArray()).has("workspaceBootstrap"));when(req.getParameter("bootstrap")).thenReturn("1");
    var image=new java.awt.image.BufferedImage(128,128,java.awt.image.BufferedImage.TYPE_INT_RGB);
    var encoded=new ByteArrayOutputStream();javax.imageio.ImageIO.write(image,"JPEG",encoded);
    var avatar=ModelGateway.JSON.createObjectNode().put("action","setAvatar").put("expectedEmail","user@example.test")
       .put("operationId",UUID.randomUUID().toString()).put("avatar",Base64.getEncoder().encodeToString(encoded.toByteArray()));
    var bad=avatar.deepCopy().put("avatar","bm90IGFuIGltYWdl");assertEquals(400,avatarWrite(f,servlet,session,bad).status.get());
    assertEquals(409,avatarWrite(f,servlet,session,avatar.deepCopy().put("expectedEmail","other@example.test")).status.get());
    AtomicTransactionsTest.Capture saved;
    try (var heavy=ProviderAdmission.tryEnter()) {
     assertNotNull(heavy);
     saved=avatarWrite(f,servlet,session,avatar);
    }
    assertEquals(200,saved.status.get());var receipt=ModelGateway.JSON.readTree(saved.bytes.toByteArray());
    assertEquals("COMMITTED",receipt.path("operationState").asText());assertFalse(receipt.has("avatar"));
    var loaded=new AtomicTransactionsTest.Capture();AtomicHttp.run(req,loaded.response,(a,b)->servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);
    assertTrue(ModelGateway.JSON.readTree(loaded.bytes.toByteArray()).path("avatar").isTextual());
    avatar.put("operationId",UUID.randomUUID().toString()).putNull("avatar");assertEquals(200,avatarWrite(f,servlet,session,avatar).status.get());
    var cleared=new AtomicTransactionsTest.Capture();AtomicHttp.run(req,cleared.response,(a,b)->servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);
    assertFalse(ModelGateway.JSON.readTree(cleared.bytes.toByteArray()).has("avatar"));
    attrs.put("murmwick.account.generation",UUID.randomUUID().toString());var stale=new AtomicTransactionsTest.Capture();AtomicHttp.run(req,stale.response,(a,b)->servlet.doGet((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);var denied=ModelGateway.JSON.readTree(stale.bytes.toByteArray());assertFalse(denied.path("signedIn").asBoolean());assertFalse(denied.has("workspaceBootstrap"));
   }finally{if(old==null)System.clearProperty("murmwick.account.config");else System.setProperty("murmwick.account.config",old);Files.deleteIfExists(config);}
  }
 }
 private static AtomicTransactionsTest.Capture avatarWrite(AtomicTransactionsTest.Fixture f,AccountServlet servlet,HttpSession session,com.fasterxml.jackson.databind.JsonNode body)throws Exception{
  HttpServletRequest request=mock(HttpServletRequest.class);when(request.getMethod()).thenReturn("POST");
  when(request.getServletPath()).thenReturn("/api/account");when(request.getContentType()).thenReturn("application/json");
  when(request.getHeader("Origin")).thenReturn("https://murmwick.zhongjiehuang.com");when(request.getHeader("X-Murmwick-Client")).thenReturn("web");when(request.getSession(anyBoolean())).thenReturn(session);
  var input=new ByteArrayInputStream(ModelGateway.JSON.writeValueAsBytes(body));
  when(request.getInputStream()).thenReturn(new jakarta.servlet.ServletInputStream(){public int read(){return input.read();}public boolean isFinished(){return input.available()==0;}public boolean isReady(){return true;}public void setReadListener(jakarta.servlet.ReadListener listener){}});
  var result=new AtomicTransactionsTest.Capture();
  AtomicHttp.run(request,result.response,(a,b)->servlet.doPost((HttpServletRequest)a,(HttpServletResponse)b),f.db,f.p,()->{},f.files::transientCapacity);
  return result;
 }
}
