package dev.pointsman.gateway.api.admin;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** Closed read-only projection. Only actual holders/cached observations; no Environment or remote calls. */
@RestController
@RequestMapping("/admin/control/operational-readiness")
public class OperationalReadinessController {
 private final ControlPlaneAuthz authz;
 private final dev.pointsman.gateway.ratelimit.TokenEstimator tokens;
 private final dev.pointsman.gateway.streaming.StreamIdleTimeout idle;
 private final dev.pointsman.gateway.routing.ModelRouter router;
 private final dev.pointsman.gateway.api.ChatCompletionsController chat;
 private final dev.pointsman.gateway.tenancy.UsageJournal journal;
 private final dev.pointsman.gateway.intake.IntakeBackpressureFilter intake;
 private final ObjectProvider<dev.pointsman.gateway.redis.RedisProperties> redisHolder;
 private final dev.pointsman.gateway.cache.CacheProperties cache;
 private final dev.pointsman.gateway.pipeline.RequestAdmission admission;
 private final ObjectProvider<dev.pointsman.gateway.cache.embed.ContentEmbedder> embedders;
 private final ObjectProvider<dev.pointsman.gateway.cache.L2WriteAdmission> l2;
 private final ObjectProvider<dev.pointsman.gateway.ratelimit.BudgetStoreChecks> checks;
 private final ObjectProvider<dev.pointsman.gateway.routing.bandit.BanditParametersRegistry> learner;
 private final ObjectProvider<io.micrometer.tracing.Tracer> tracers;
 private final ObjectProvider<dev.pointsman.gateway.observability.OtelTracingConfig.CappedContentLoggingHandler> capture;
 public OperationalReadinessController(ControlPlaneAuthz authz,dev.pointsman.gateway.ratelimit.TokenEstimator tokens,dev.pointsman.gateway.streaming.StreamIdleTimeout idle,dev.pointsman.gateway.routing.ModelRouter router,dev.pointsman.gateway.api.ChatCompletionsController chat,dev.pointsman.gateway.tenancy.UsageJournal journal,dev.pointsman.gateway.intake.IntakeBackpressureFilter intake,ObjectProvider<dev.pointsman.gateway.redis.RedisProperties> redis,dev.pointsman.gateway.cache.CacheProperties cache,dev.pointsman.gateway.pipeline.RequestAdmission admission,ObjectProvider<dev.pointsman.gateway.cache.embed.ContentEmbedder> embedders,ObjectProvider<dev.pointsman.gateway.cache.L2WriteAdmission> l2,ObjectProvider<dev.pointsman.gateway.ratelimit.BudgetStoreChecks> checks,ObjectProvider<dev.pointsman.gateway.routing.bandit.BanditParametersRegistry> learner,ObjectProvider<io.micrometer.tracing.Tracer> tracers,ObjectProvider<dev.pointsman.gateway.observability.OtelTracingConfig.CappedContentLoggingHandler> capture){this.authz=authz;this.tokens=tokens;this.idle=idle;this.router=router;this.chat=chat;this.journal=journal;this.intake=intake;this.redisHolder=redis;this.cache=cache;this.admission=admission;this.embedders=embedders;this.l2=l2;this.checks=checks;this.learner=learner;this.tracers=tracers;this.capture=capture;}
 public record Section(String title,String source,String status,Map<String,Object> values,String guidance,String documentation){}
 public record Readiness(java.time.Instant observedAt,String scope,List<Section> sections){}
 @GetMapping public Readiness read(){
  authz.requireAtLeast("control.effective",TargetKind.ROOT,null,Role.ADMIN,authz.oldOperatorRule());
  List<Section> rows=new ArrayList<>();
  rows.add(new Section("Tokenizer admission","TokenEstimator / TokenizerAdmission","effective",tokens.admissionReadiness(),"Waiting capacity bounds queued tokenization work; wait is milliseconds. Estimate mode does not count exact tokens.","docs/reference/operational-limits.md"));
  var embed=embedders.getIfAvailable();rows.add(new Section("Embedder","ContentEmbedder","effective",embed==null?Map.of("state","unavailable"):Map.of("identity",embed.id(),"ready",embed.ready(),"dimension",embed.dimension(),"tokenWindow",embed.maxInputTokens()),"Window is in the embedder's own tokens; 2147483647 means unbounded. Model/index changes require deployment planning.","docs/semantic-cache.md"));
  rows.add(new Section("Streaming limits","ModelRouter / StreamIdleTimeout / ChatCompletionsController","effective",Map.of("firstEventMs",router.configuredFirstChunkTimeoutMs(),"idleMs",idle.configuredIdleTimeoutMs(),"totalSseMs",chat.configuredSseTimeoutMs()),"First event bounds the pre-first-chunk attempt; idle resets after each chunk; total bounds the SSE emitter. Nonpositive idle disables that limit.","docs/reference/operational-limits.md"));
  var journalValues=new LinkedHashMap<String,Object>(journal.configuredReadiness());journalValues.put("intakeMaxInFlight",intake.configuredMaxInFlight());rows.add(new Section("Journal and admission","UsageJournal / JournalIoLimiter / IntakeBackpressureFilter","effective",journalValues,"Q is waiting admission capacity, not files or seconds. This read does not test volume durability or replay anything.","docs/operations/journal-epochs.md"));
  var check=checks.getIfAvailable();var budget=new LinkedHashMap<String,Object>();budget.put("failureMode",admission.configuredBudgetFailureMode());var redis=redisHolder.getIfAvailable();budget.put("redisEnabled",redis==null?"holder unavailable (Redis disabled or not configured)":redis.enabled());budget.put("configuredEndpointsDiffer",redis==null?"unknown":!same(redis.cache(),redis.counter()));budget.put("physicalStoreSeparation","not observed; distinct configurations do not prove isolated instances");
  if(check==null)budget.put("storeChecks","unavailable");else {var d=check.health().getDetails();for(String key:List.of("mode","passing","lastCheckAgeMs","stale"))budget.put(key,d.get(key));budget.put("storeCheckFenceActive",check.enforcing());}
  rows.add(new Section("Budget stores","RequestAdmission / RedisProperties / cached BudgetStoreChecks","effective configuration and cached observation",budget,"Per-tag trust/fence state belongs to Budget Trust. Unknown/stale checks are not healthy. Store details/secrets and refresh/recovery controls are excluded.","docs/multi-instance.md"));
  var guard=l2.getIfAvailable();var c=new LinkedHashMap<String,Object>();c.put("l1MaxWeightBytes",cache.l1().effectiveMaxWeightBytes());c.put("l1ConfiguredMaxWeightBytes",cache.l1().maxWeightBytes());if(guard==null)c.put("writeGuard","unavailable");else{var d=guard.health().getDetails();for(String key:List.of("mode","writesAdmitted","reason","documents","maxDocuments","lastCheckAgeMs","storeChecksPassing"))c.put(key,d.get(key));}
  rows.add(new Section("Cache write guard","CacheProperties / cached L2WriteAdmission","effective configuration and cached observation",c,"Document ceiling is a soft write guard; byte ceiling is the effective L1 memory bound. No check or index mutation is triggered.","docs/how-to/tune-the-semantic-cache.md"));
  var content=capture.getIfAvailable();rows.add(new Section("Telemetry","Tracer bean / capped content handler","effective availability",content==null?Map.of("tracerPresent",tracers.getIfAvailable()!=null,"gatewayContentCapture",false,"collectorDelivery","unknown; bean presence is not delivery evidence"):Map.of("tracerPresent",tracers.getIfAvailable()!=null,"gatewayContentCapture",true,"captureMaxBytesPerSide",content.configuredMaxBytes(),"collectorDelivery","unknown"),"Gateway capped capture only; deployment-owned Spring AI logging and collector/alert configuration require their own review.","docs/operating-notes.md"));
  var learned=learner.getIfAvailable();rows.add(new Section("Learner observation","gateway-held BanditParametersRegistry",learned==null?"not observed":"cached gateway observation",learned==null?Map.of("state","disabled or unavailable; not an observed learner setting"):learned.observationReadiness(),"No learner health request is made here. Age is time since a successful parameter fetch, not learner configuration. A difference from a qualified profile has not itself been tested.","docs/how-to/turn-on-outcome-learning.md"));
  return new Readiness(java.time.Instant.now(),"this gateway instance; deployment managed; read only",rows);
 }
 private static boolean same(dev.pointsman.gateway.redis.RedisProperties.Node a,dev.pointsman.gateway.redis.RedisProperties.Node b){return Objects.equals(a.mode(),b.mode())&&Objects.equals(a.host(),b.host())&&a.port()==b.port()&&Objects.equals(a.nodes(),b.nodes());}
}
