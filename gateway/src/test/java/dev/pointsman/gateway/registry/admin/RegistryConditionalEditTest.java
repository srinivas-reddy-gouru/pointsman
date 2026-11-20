package dev.pointsman.gateway.registry.admin;
import com.fasterxml.jackson.databind.*;
import dev.pointsman.gateway.tenancy.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import java.net.*;import java.net.http.*;import java.util.*;import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={"pointsman.test.context-fork=registry-conditional", "pointsman.tokens.max-concurrent-tokenizations=3","pointsman.tokens.max-waiting-tokenizations=19","pointsman.tokens.admission-wait-ms=17","pointsman.streaming.stream-idle-timeout-ms=45678","pointsman.streaming.sse-timeout-ms=234567","pointsman.fallback.stream-first-chunk-timeout-ms=9876","pointsman.jev.enabled=false","pointsman.jev.timeout-ms=1337","pointsman.jev.connect-timeout-ms=123","pointsman.jev.max-concurrent=7","pointsman.jev.api-key=synthetic-secret-sentinel"})
@ActiveProfiles("test")
class RegistryConditionalEditTest {
 @LocalServerPort int port; @Autowired ObjectMapper json; @Autowired AdminAccountRepository accounts;
 @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
 @Autowired dev.pointsman.gateway.identity.OrganizationRepository orgs;
 @Autowired RegistryModelRepository models; @Autowired RegistryProviderRepository providers; @Autowired RegistryVersionRepository versions;
 @BeforeEach void seed() throws Exception {
  models.deleteAll();providers.deleteAll();accounts.deleteAll();
  accounts.save(new AdminAccount("root",passwords.encode("pw"),Role.ADMIN));accounts.save(new AdminAccount("viewer",passwords.encode("pw"),Role.VIEWER));
  var org=orgs.save(new dev.pointsman.gateway.identity.Organization("conditional-"+UUID.randomUUID()));accounts.save(new AdminAccount("tenant",passwords.encode("pw"),Role.TENANT_ADMIN,org.getId()));
  if(versions.findById(1).isEmpty()){var c=RegistryVersion.class.getDeclaredConstructor();c.setAccessible(true);versions.save(c.newInstance());}
 }
 record Reply(int status,JsonNode body) {}
 Reply call(String user,String method,String path,String body) throws Exception {
  var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/admin/registry/"+path)).header("Authorization","Basic "+Base64.getEncoder().encodeToString((user+":pw").getBytes(java.nio.charset.StandardCharsets.UTF_8))).header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body)).build();
  var r=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());return new Reply(r.statusCode(),json.readTree(r.body()));
 }
 Reply provider() throws Exception {var p=call("root","POST","providers","""
 {"name":"fake","adapter_type":"openai_compatible","base_url":"http://127.0.0.1:9","credential_ref":"env:PATH","extra_headers":{"X-Organization":"team-a"},"timeout_ms":1234,"enabled":false}
 """);assertThat(p.status).as(p.body.toString()).isEqualTo(201);return p;}
 String patch(String revision,String fields){return "{\"expected_revision\":\""+revision+"\","+fields+"}";}
 @Test void modelEditAndTogglePreserveDeclarations() throws Exception {
  provider();var created=call("root","POST","models","""
 {"provider_name":"fake","model_id":"reasoner","aliases":[],"input_per1k":0,"output_per1k":0.1,"cache_read_per1k":0,"cache_write_per1k":null,"context_window":128000,"max_output":8000,"max_input":120000,"context_overflow":"TRUNCATE","family":"r1","deprecated_at":"2026-10-01T12:34:56Z","capabilities":{"input_modalities":["text"],"output_modalities":["text"],"features":["reasoning"],"token_encoding":"o200k_base","reasoning_effort":"high","tier":"premium"},"enabled":true}
 """);assertThat(created.status).as(created.body.toString()).isEqualTo(201);
  String path="models/"+created.body.path("id").asText();long before=versions.currentVersion().orElseThrow();
  var serialized=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(getClass().getResourceAsStream("/dashboard-model-edit.json"));serialized.put("expected_revision",created.body.path("revision").asText());
  var edited=call("root","PATCH",path,serialized.toString());assertThat(edited.status).as(edited.body.toString()).isEqualTo(200);
  var toggled=call("root","PATCH",path,patch(edited.body.path("revision").asText(),"\"enabled\":false"));assertThat(toggled.status).as(toggled.body.toString()).isEqualTo(200);
  for(String f:List.of("capabilities","max_input","context_overflow","family","deprecated_at","cache_read_per1k","cache_write_per1k","input_per1k")) { if(created.body.get(f).isNumber()) assertThat(toggled.body.get(f).decimalValue()).as(f).isEqualByComparingTo(created.body.get(f).decimalValue()); else assertThat(toggled.body.get(f)).as(f).isEqualTo(created.body.get(f)); }
  assertThat(versions.currentVersion().orElseThrow()).isEqualTo(before+2);
  assertThat(call("viewer","PATCH",path,"{\"enabled\":true}").status).isEqualTo(403);
  assertThat(call("root","PATCH",path,patch(toggled.body.path("revision").asText(),"\"bogus\":1")).status).isEqualTo(400);
 }
 @Test void raceAndLegacyImportInvalidateDrafts() throws Exception {
  var p=provider();String id=p.body.path("id").asText(),path="providers/"+id;
  var serialized=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(getClass().getResourceAsStream("/dashboard-provider-edit.json"));serialized.put("expected_revision",p.body.path("revision").asText());var form=call("root","PATCH",path,serialized.toString());assertThat(form.status).isEqualTo(200);assertThat(form.body.path("extra_headers")).isEqualTo(p.body.path("extra_headers"));String rev=form.body.path("revision").asText();
  try(var pool=Executors.newFixedThreadPool(2)){
   var start=new CountDownLatch(1);List<Future<Reply>> replies=new ArrayList<>();
   for(int i=0;i<2;i++){int timeout=2000+i;replies.add(pool.submit(()->{start.await();return call("root","PATCH",path,patch(rev,"\"timeout_ms\":"+timeout));}));}
   start.countDown();assertThat(List.of(replies.get(0).get().status,replies.get(1).get().status)).containsExactlyInAnyOrder(200,409);
  }
  var row=providers.findById(UUID.fromString(id)).orElseThrow();assertThat(row.getExtraHeaders()).containsEntry("X-Organization","team-a");String stale=row.getRevision();
  var legacy=json.createObjectNode().put("name","fake").put("adapter_type","openai_compatible").put("base_url","http://127.0.0.1:9").put("credential_ref","env:PATH").put("enabled",false).put("timeout_ms",4000);legacy.set("extra_headers",json.valueToTree(row.getExtraHeaders()));
  assertThat(call("root","PUT",path,legacy.toString()).status).isEqualTo(200);assertThat(call("root","PATCH",path,patch(stale,"\"enabled\":true")).status).isEqualTo(409);
  stale=providers.findById(UUID.fromString(id)).orElseThrow().getRevision();legacy.put("timeout_ms",5000);var doc=json.createObjectNode();doc.putArray("providers").add(legacy);doc.putArray("models");assertThat(call("root","POST","import",doc.toString()).status).isEqualTo(200);
  assertThat(call("root","PATCH",path,patch(stale,"\"enabled\":true")).status).isEqualTo(409);assertThat(providers.findById(UUID.fromString(id)).orElseThrow().getExtraHeaders()).containsEntry("X-Organization","team-a");
 }
 @Test void safeNonDefaultConfigurationReadbacksAndRoleBoundary() throws Exception {
  var client=HttpClient.newHttpClient();
  for(String endpoint:List.of("operational-readiness","jev-configuration")) {
   var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/admin/control/"+endpoint)).header("Authorization","Basic "+Base64.getEncoder().encodeToString("root:pw".getBytes())).GET().build();
   var result=client.send(req,HttpResponse.BodyHandlers.ofString());assertThat(result.statusCode()).as(result.body()).isEqualTo(200);assertThat(result.body()).doesNotContain("synthetic-secret-sentinel");var body=json.readTree(result.body());
   if(endpoint.equals("jev-configuration")){assertThat(body.path("state").asText()).isEqualTo("disabled");assertThat(body.path("settings").path("timeout-ms").asInt()).isEqualTo(1337);assertThat(body.path("settings").path("max-concurrent").asInt()).isEqualTo(7);assertThat(body.path("settings").has("api-key")).isFalse();}
   else {var rows=body.path("sections");assertThat(rows.get(0).path("values").path("waitingCapacity").asInt()).isEqualTo(19);assertThat(rows.get(0).path("values").path("waitMs").asInt()).isEqualTo(17);assertThat(rows.get(2).path("values").path("idleMs").asInt()).isEqualTo(45678);assertThat(rows.get(2).path("values").path("totalSseMs").asInt()).isEqualTo(234567);assertThat(rows.get(2).path("values").path("firstEventMs").asInt()).isEqualTo(9876);}
   for(String user:List.of("viewer","tenant")){var denied=HttpRequest.newBuilder(req.uri()).header("Authorization","Basic "+Base64.getEncoder().encodeToString((user+":pw").getBytes())).GET().build();assertThat(client.send(denied,HttpResponse.BodyHandlers.ofString()).statusCode()).as(user).isEqualTo(403);}
  }
 }
 @Test void staleJevAndReadOnlyProtocolRefuseWithoutWrites() throws Exception {
  var client=HttpClient.newHttpClient();String url="http://127.0.0.1:"+port+"/admin/control/jev-configuration";String auth="Basic "+Base64.getEncoder().encodeToString("root:pw".getBytes());
  var baseline=json.readTree(client.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization",auth).GET().build(),HttpResponse.BodyHandlers.ofString()).body());
  var draft=json.createObjectNode().put("expectedRevision",baseline.path("revision").asText()).put("consent",false);draft.set("settings",baseline.path("settings").deepCopy());
  java.util.function.Function<String,Integer> review=body->{try{return client.send(HttpRequest.newBuilder(URI.create(url+"/review")).header("Authorization",auth).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString()).statusCode();}catch(Exception e){throw new RuntimeException(e);}};
  assertThat(review.apply(draft.toString())).isEqualTo(200);draft.put("expectedRevision","stale");assertThat(review.apply(draft.toString())).isEqualTo(409);draft.put("expectedRevision",baseline.path("revision").asText());((com.fasterxml.jackson.databind.node.ObjectNode)draft.path("settings")).put("probability-tolerance",0.0002);assertThat(review.apply(draft.toString())).isEqualTo(400);
  assertThat(models.count()).isZero();assertThat(providers.count()).isZero();
  var settings=(com.fasterxml.jackson.databind.node.ObjectNode)draft.path("settings");settings.put("probability-tolerance",baseline.path("settings").path("probability-tolerance").asDouble());settings.putNull("task-models");assertThat(review.apply(draft.toString())).isEqualTo(400);settings.set("task-models",json.createObjectNode());
  var p=provider();assertThat(call("root","PATCH","providers/"+p.body.path("id").asText(),patch(p.body.path("revision").asText(),"\"enabled\":true")).status).isEqualTo(200);
  assertThat(call("root","POST","models","{\"provider_name\":\"fake\",\"model_id\":\"reasoner\",\"input_per1k\":0,\"output_per1k\":0,\"enabled\":true}").status).isEqualTo(201);
  settings.set("allowed-tenants",json.valueToTree(List.of(orgs.findAll().getFirst().getId().toString())));settings.set("task-models",json.createObjectNode().set("code",json.valueToTree(List.of("reasoner"))));
  var response=client.send(HttpRequest.newBuilder(URI.create(url+"/review")).header("Authorization",auth).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(draft.toString())).build(),HttpResponse.BodyHandlers.ofString());assertThat(response.statusCode()).as(response.body()).isEqualTo(200);var changes=json.readTree(response.body()).path("changes");assertThat(changes.size()).isEqualTo(2);assertThat(changes.has("timeout-ms")).isFalse();assertThat(changes.has("max-concurrent")).isFalse();assertThat(response.body()).doesNotContain("synthetic-secret-sentinel","api-key");
  ((com.fasterxml.jackson.databind.node.ObjectNode)settings.path("task-models")).set("code",json.valueToTree(List.of("reasoner","missing-hidden")));assertThat(review.apply(draft.toString())).isEqualTo(400);
  settings.set("task-models",json.createObjectNode());settings.put("connect-timeout-ms",1338);assertThat(review.apply(draft.toString())).isEqualTo(400);

 }
 @Test void clearAndRefusal() throws Exception {
  var p=provider();String path="providers/"+p.body.path("id").asText(),rev=p.body.path("revision").asText();
  for(String field:List.of("\"extra_headers\":{\"Authorization\":\"secret\"}","\"extra_headers\":{\"X-Organization\":\"[redacted sha256/123456789abc]\"}","\"adapter_type\":\"openai\"","\"enabled\":null")) assertThat(call("root","PATCH",path,patch(rev,field)).status).as(field).isEqualTo(400);
  var cleared=call("root","PATCH",path,patch(rev,"\"extra_headers\":{}"));assertThat(cleared.status).isEqualTo(200);assertThat(cleared.body.path("extra_headers").size()).isZero();
 }
}
