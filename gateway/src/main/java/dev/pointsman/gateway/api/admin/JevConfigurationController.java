package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.*;
import dev.pointsman.gateway.routing.jev.JevProperties;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.identity.OrganizationRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.net.URI;

/** Allowlisted configuration projection and local draft validation. Never constructs a transport. */
@RestController
@RequestMapping("/admin/control/jev-configuration")
public class JevConfigurationController {
 private final ObjectProvider<JevProperties> holders;private final Environment environment;private final ObjectMapper mapper;
 private final ControlPlaneAuthz authz;private final ModelRegistry models;private final OrganizationRepository orgs;
 // The registry is read through its published snapshot (integration, 17 Oct 2026): a review is validated against the
 // models routing can actually use - enabled rows of enabled providers - and the control-plane tables stay behind
 // the registry package (PlaneBoundaryTest). Model ids are globally unique in the registry, so the check is exact.
 public JevConfigurationController(ObjectProvider<JevProperties> holders,Environment environment,ObjectMapper mapper,ControlPlaneAuthz authz,ModelRegistry models,OrganizationRepository orgs){this.holders=holders;this.environment=environment;this.mapper=mapper;this.authz=authz;this.models=models;this.orgs=orgs;}
 @JsonNaming(PropertyNamingStrategies.KebabCaseStrategy.class)
 public record Settings(boolean enabled,URI endpoint,String model,int timeoutMs,int connectTimeoutMs,int maxConcurrent,int requestsPerMinute,long maxCallsPerProcess,int breakerFailures,int breakerOpenMs,int maxInputCharacters,int maxMessages,int maxRequestBytes,int maxResponseBytes,double minimumConfidence,double probabilityTolerance,Set<String> allowedTenants,Map<String,List<String>> taskModels){
  @JsonAnySetter public void unknown(String key,Object value){throw AdminException.badRequest("Unknown Jev setting: "+key);}
  public Settings { allowedTenants=allowedTenants==null?null:Collections.unmodifiableSet(new TreeSet<>(allowedTenants)); taskModels=taskModels==null?null:Collections.unmodifiableMap(new TreeMap<>(taskModels)); }
  static Settings of(JevProperties p){return new Settings(p.enabled(),p.endpoint(),p.model(),p.timeoutMs(),p.connectTimeoutMs(),p.maxConcurrent(),p.requestsPerMinute(),p.maxCallsPerProcess(),p.breakerFailures(),p.breakerOpenMs(),p.maxInputCharacters(),p.maxMessages(),p.maxRequestBytes(),p.maxResponseBytes(),p.minimumConfidence(),p.probabilityTolerance(),p.allowedTenants(),p.taskModels());}
  void validate(){new JevProperties(enabled,endpoint,model,"draft-presence-only",timeoutMs,connectTimeoutMs,maxConcurrent,requestsPerMinute,maxCallsPerProcess,breakerFailures,breakerOpenMs,maxInputCharacters,maxMessages,maxRequestBytes,maxResponseBytes,minimumConfidence,probabilityTolerance,allowedTenants,taskModels);}
 }
 public record Baseline(String revision,String state,String source,boolean credentialPresent,Settings settings){}
 public record Draft(String expectedRevision,Settings settings,boolean consent){@JsonAnySetter public void unknown(String key,Object value){throw AdminException.badRequest("Unknown draft field: "+key);}}
 public record Reviewed(String baselineRevision,Map<String,Object> changes,String instructions){}
 private void authorize(){authz.requireAtLeast("control.effective",TargetKind.ROOT,null,Role.ADMIN,authz.oldOperatorRule());}
 private Baseline baseline(){
  try{
   var holder=holders.getIfAvailable();var p=holder!=null?holder:Binder.get(environment).bindOrCreate("pointsman.jev",JevProperties.class);
   var settings=Settings.of(p);boolean present=p.apiKey()!=null&&!p.apiKey().isBlank();
   // Presence joins the receipt, but neither the credential value nor its digest is exposed.
   var canonical=mapper.valueToTree(settings);canonical=canonical.deepCopy();
   String revision=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((canonical.toString()+"|"+present).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
   return new Baseline(revision,p.enabled()?(holder!=null&&present?"enabled-ready":"enabled-unready"):"disabled",holder!=null?"effective runtime holder":"configured; disabled client not constructed",present,settings);
  }catch(Exception unavailable){throw AdminException.conflict("Jev configuration unavailable or unready. Use a separately labeled starter template; current values are unknown.");}
 }
 @GetMapping public Baseline read(){authorize();return baseline();}
 @PostMapping("/review") public Reviewed review(@RequestBody Draft draft){
  authorize();var base=baseline();if(draft.expectedRevision()==null||!draft.expectedRevision().equals(base.revision()))throw AdminException.conflict("Jev baseline changed. Reload and review before exporting.");
  if(draft.settings()==null)throw AdminException.badRequest("Settings required");
  var s=draft.settings();
  if(s.allowedTenants()==null||s.allowedTenants().size()>1000||s.taskModels()==null||s.taskModels().size()>6
      ||s.taskModels().values().stream().anyMatch(v->v==null||v.size()>1000||v.stream().anyMatch(id->id==null||id.length()>255)))throw AdminException.badRequest("Invalid or oversized tenant/model references");
  try{s.validate();}catch(IllegalArgumentException bad){throw AdminException.badRequest(bad.getMessage());}
  if(Double.compare(s.probabilityTolerance(),base.settings().probabilityTolerance())!=0)throw AdminException.badRequest("Probability tolerance is read-only for v1");
  if(s.enabled()&&!draft.consent())throw AdminException.badRequest("Explicit conversation-export acknowledgement required");
  if(s.allowedTenants()==null||s.allowedTenants().size()>1000||s.taskModels()==null||s.taskModels().size()>6)throw AdminException.badRequest("Draft exceeds supported bounds");
  var ids=new ArrayList<UUID>();try{for(String id:s.allowedTenants())ids.add(UUID.fromString(id));}catch(IllegalArgumentException invalid){throw AdminException.badRequest("Use exact organization UUIDs");}
  if(orgs.findAllById(ids).size()!=ids.size())throw AdminException.badRequest("Unknown tenant reference");
  var selected=s.taskModels().values().stream().flatMap(List::stream).toList();
  if(selected.size()>6000||s.taskModels().values().stream().anyMatch(v->v.size()>1000||new HashSet<>(v).size()!=v.size()))throw AdminException.badRequest("At most 1000 unique ordered model IDs per task");
  var unique=selected.stream().distinct().toList();var snapshot=models.snapshot();var found=new HashSet<String>();for(String id:unique){var e=snapshot.models().get(id);var provider=e==null?null:snapshot.providers().get(e.provider());if(provider!=null&&provider.enabled())found.add(id);}
  if(!found.containsAll(unique))throw AdminException.badRequest("Unknown or unavailable model in complete rankings");
  Map<String,Object> before=mapper.convertValue(base.settings(),new com.fasterxml.jackson.core.type.TypeReference<>(){}),after=mapper.convertValue(s,new com.fasterxml.jackson.core.type.TypeReference<>(){});var changes=new LinkedHashMap<String,Object>();
  after.forEach((key,value)->{if(!Objects.equals(before.get(key),value))changes.put(key,value);});
  return new Reviewed(base.revision(),changes,"Local partial deployment draft only. Merge individual keys. If task-models changes, replace that complete ordered map deliberately (remove deleted tasks; do not shallow merge stale entries). Preserve all omitted keys and secret-manager bindings. Environment overrides win; validate, restart, verify readback.");
 }
}
