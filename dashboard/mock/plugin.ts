import type { Plugin } from "vite";
import * as F from "./fixtures";

/**
 * A dev-only Vite middleware that answers the control-plane API from fixtures.
 *
 * <p>Enabled by `npm run dev:mock` (VITE_MOCK=1) and by nothing else - it is a `configureServer`
 * hook, so it cannot reach a production build even by accident. With it on, the proxy to
 * localhost:8080 is bypassed and the dashboard runs with no gateway, no Postgres, no Redis and no
 * policy service.
 *
 * <p>Why it exists: reviewing a UI change should not require booting four processes, and when
 * another session already holds those ports it is not merely inconvenient but impossible.
 *
 * <p>An unmatched /admin path returns an EMPTY PAGE ENVELOPE rather than a 404. A 404 would send
 * the client's error path down a route the reviewer did not come to look at; an empty page renders
 * the designed empty state, which is a thing worth seeing anyway.
 */
/** Prompts seen this dev session, so a repeat can answer from "cache". Dev only, never persisted. */
const mockSeen = new Set<string>();

export function mockApi(): Plugin {
  const scale = process.env.VITE_SCALE_PREVIEW === "1";
  const failedSearches=new Set<string>();
  // Owned synthetic review only. Login names select fixtures; no real authentication claim.
  let previewMe = {...F.ME, orgId: null as string | null};
  let previewScenario = "normal";

  const providerRows = scale ? Array.from({ length: 200 }, (_, i) => ({ ...F.PROVIDERS[2],
    id: `preview-provider-${i}`, name: `sample-provider-${String(i).padStart(3, "0")}`,
    base_url: `https://provider-${i}.example.invalid/v1`, credential_ref: null, enabled: true,
  })) : F.PROVIDERS;
  const providers = providerRows.map(p=>({...p,revision:"0"}));
  const modelRows = scale ? Array.from({ length: 2000 }, (_, i) => ({ ...F.MODELS[0],
    id: `preview-model-${i}`, model_id: `sample-model-${String(i).padStart(4, "0")}`,
    provider_name: providers[i % providers.length].name, family: "Synthetic preview",
    fallback_model: null, enabled: i % 11 !== 0,
  })) : F.MODELS;
  const models = modelRows.map(m=>({...m,revision:"0"}));
  const jevSettings = { enabled:false,endpoint:"https://classifier.example.invalid/v1",model:"jev-1.13.0","timeout-ms":1337,"connect-timeout-ms":123,"minimum-confidence":0.93,"max-concurrent":7,"requests-per-minute":97,"max-calls-per-process":54321,"breaker-failures":11,"breaker-open-ms":34000,"max-input-characters":15432,"max-messages":61,"max-request-bytes":45678,"max-response-bytes":33445,"probability-tolerance":0.000001,"allowed-tenants":["preview-org-249"],"task-models":{code:["sample-model-1999","sample-model-0001"]} };
  return {
    name: "pointsman-mock-api",
    apply: "serve",
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const url = (req.url ?? "").split("?")[0];
        // /admin-area/** are the SPA's OWN routes (the hierarchy drill), not API. The real vite
        // proxy carves them out with a bypass for the same reason; without this the mock answers
        // a page navigation with JSON and the browser renders the envelope as text.
        if (url === "/admin-area" || url.startsWith("/admin-area/")) return next();
        if (!url.startsWith("/admin") && !url.startsWith("/v1")) return next();

        const send = (body: unknown, status = 200) => {
          if(scale) console.info("[scale-preview]",req.method,req.url,status,typeof body==="object"&&body!==null&&"items" in body?`rows=${(body as {items:unknown[]}).items.length}`:"");
          res.statusCode = status;
          res.setHeader("Content-Type", "application/json");
          res.end(JSON.stringify(body));
        };

        const readBody=(handle:(body:Record<string,unknown>)=>void)=>{let raw="";req.on("data",chunk=>{raw+=chunk;});req.on("end",()=>{try{handle(JSON.parse(raw));}catch{return send({error:{message:"Invalid preview JSON"}},400);}});};
        if(url==="/admin/lookup/organization-ids"){readBody(body=>send(body));return;}
        if(url==="/admin/control/jev-configuration") return send({revision:"preview-jev-1",state:"disabled",source:"synthetic configured baseline",credentialPresent:false,settings:jevSettings});
        if(url==="/admin/control/jev-configuration/review") {readBody(body=>{if(body.expectedRevision!=="preview-jev-1")return send({error:{message:"Baseline changed; reload and review."}},409);const settings=body.settings as Record<string,unknown>;return send({baselineRevision:"preview-jev-1",changes:Object.fromEntries(Object.entries(settings).filter(([k,v])=>JSON.stringify(v)!==JSON.stringify(jevSettings[k as keyof typeof jevSettings]))),instructions:"Partial local draft. Preserve omitted keys; replace task-models completely and remove deleted tasks. No activation."});});return;}
        if(url==="/admin/control/operational-readiness")return send({observedAt:new Date().toISOString(),scope:"synthetic preview only",sections:[{title:"Tokenizer admission",source:"synthetic holder fixture",status:"effective fixture",values:{activeCapacity:3,waitingCapacity:19,waitMs:17},guidance:"Waiting capacity bounds queued tokenizations. This preview does not prove backend capacity.",documentation:"docs/reference/operational-limits.md"},{title:"Streaming limits",source:"synthetic holder fixture",status:"effective fixture",values:{firstEventMs:9876,idleMs:45678,totalSseMs:234567},guidance:"First event, per-chunk idle and total SSE limits have different meanings.",documentation:"docs/reference/operational-limits.md"},{title:"Journal and stores",source:"synthetic holder fixture",status:"not observed",values:{admissionWaitingQ:32,volumeDurability:"not verified",collectorDelivery:"unknown"},guidance:"Q is waiting capacity. No probe, refresh or recovery is performed.",documentation:"docs/operations/journal-epochs.md"}]});
        if(url==="/admin/registry/providers/entry"){const name=new URL(req.url??"/","http://localhost").searchParams.get("name");return send(providers.find(p=>p.name===name)??{error:{message:"No provider"}},providers.some(p=>p.name===name)?200:404);}
        const registryRow=/^\/admin\/registry\/(providers|models)\/([^/]+)$/.exec(url);
        if(registryRow && !["page","availability"].includes(registryRow[2])){const rows=registryRow[1]==="providers"?providers:models;const row=rows.find(r=>r.id===registryRow[2]);if(!row)return send({error:{message:"No row"}},404);if(req.method==="PATCH"){readBody(body=>{if(body.expected_revision!==row.revision)return send({error:{message:"Row changed. Reload and review your retained draft."}},409);const {expected_revision,...patch}=body;void expected_revision;Object.assign(row,patch,{revision:String(Number(row.revision)+1)});return send(row);});return;}return send(row);}
        const query = new URL(req.url??"/","http://localhost").searchParams;
        if(scale&&req.method==="GET"&&query.get("search")==="__error_once__"&&!failedSearches.has(url)) {
          failedSearches.add(url);return send({error:{message:"Synthetic preview read failure; retry is safe.",type:"preview_failure"}},503);
        }
        const page=Number(query.get("page")??0),size=Number(query.get("size")??25),search=(query.get("search")??"").trim().toLowerCase();
        const envelope=<T,>(rows:T[])=>({items:rows.slice(page*size,(page+1)*size),total:rows.length,total_items:rows.length,page,size,total_pages:Math.ceil(rows.length/size)});
        const trust=Array.from({length:scale?250:3},(_,i)=>({tag:`sample-budget-${String(i).padStart(3,"0")}`,generation:3,state:i%5===0?"FENCED":"TRUSTED",activation:"PENDING"}));
        const arms=Array.from({length:scale?2000:2},(_,i)=>({arm:`sample-model-${String(i).padStart(4,"0")}`,alpha:20,beta:5,mean:.8,seeded_observations:0,live_observations:23}));
        const workloads=scale?Array.from({length:250},(_,i)=>({sampling_key:`org-acme:task-${String(i).padStart(3,"0")}`,tenant:"org-acme",task_type:`task-${String(i).padStart(3,"0")}`,reward_composition:"additive",arm_total:arms.length,arms:[]})):F.BANDIT_STATE.workloads.map(w=>({...w,arm_total:w.arms.length,arms:[]}));
        if(url==="/admin/registry/summary" && previewScenario === "error") return send({error:{message:"Synthetic inventory unavailable"}},503);
        if(url==="/admin/registry/summary" && previewScenario === "empty") return send({providers:0,enabledProviders:0,models:0,enabledModels:0,runtimeModels:0,runtimeTools:0,missingCredentials:0,registryVersion:41});
        if(url==="/admin/registry/summary")return send({providers:providers.length,enabledProviders:providers.length,models:models.length,enabledModels:models.filter(m=>m.enabled).length,runtimeModels:models.length,runtimeTools:0,missingCredentials:providers.length,registryVersion:41});
        if(url==="/admin/budget/trust/page")return send({...envelope(trust.filter(t=>t.tag.includes(search)&&(!query.get("state")||t.state===query.get("state")))),inventory_total:trust.length,fenced_total:trust.filter(t=>t.state==="FENCED").length,recovering_total:0});
        if(url==="/admin/budget/trust/entry")return send(trust.find(t=>t.tag===query.get("tag"))??{},trust.some(t=>t.tag===query.get("tag"))?200:404);
        if(url==="/admin/bandit/state/page")return send({...F.BANDIT_STATE,...envelope(workloads.filter(w=>w.sampling_key.includes(search))),workloads:envelope(workloads.filter(w=>w.sampling_key.includes(search))).items});
        if(url==="/admin/bandit/state/arms")return send({...envelope(arms.filter(a=>a.arm.includes(search))),arm_total:arms.length,version:412});
        if(url==="/admin/ops/convergence/page")return send({...F.CONVERGENCE,...envelope((scale?Array.from({length:250},(_,i)=>({...F.CONVERGENCE.items[0],arm:`sample-model-${String(i).padStart(4,"0")}`})):F.CONVERGENCE.items).filter(r=>r.arm.includes(search))),range_days:14});
        if(/^\/admin\/(organizations|apps)\/[^/]+\/rules\/page$/.test(url))return send({...envelope([]),references:[]});
        if(/^\/admin\/apps\/[^/]+\/members\/page$/.test(url))return send(envelope(Array.from({length:scale?250:0},(_,i)=>({id:`membership-${i}`,account_id:`account-${i}`,workspace_id:url.split("/")[3],role:"VIEWER",created_at:"2026-10-01T00:00:00Z"})).filter(r=>r.account_id.includes(search))));
        if(url.startsWith("/admin/lookup/")||url.endsWith("/keys/labels")){let raw="";req.on("data",c=>raw+=c);req.on("end",()=>{const ids=JSON.parse(raw||"[]") as string[];send(url.endsWith("/keys/labels")?ids.map(id=>({id,label:`Sample ${id}`,key_prefix:id})):[]);});return;}
        if(/^\/admin\/scopes\/[^/]+\/(children|path)$/.test(url)) {
          const id=url.split("/")[3];const nodes=scale?Array.from({length:250},(_,i)=>({id:`sc-sample-${i}`,name:`Sample scope ${String(i).padStart(3,"0")}`,slug:`sample-${i}`,kind:"TENANT",depth:1,status:"ACTIVE"})):F.SCOPE_TREE.children.map(n=>({...n,children:undefined}));
          if(url.endsWith("/path"))return send(id==="sc-root"?[F.SCOPE_ROOT]:[F.SCOPE_ROOT,nodes.find(n=>n.id===id)].filter(Boolean));
          return send(envelope(id==="sc-root"?nodes.filter(n=>`${n.name} ${n.slug}`.toLowerCase().includes(search)):[]));
        }
        if(/^\/admin\/scopes\/[^/]+\/limits\/summary$/.test(url))return send(F.limitsPreviewFor(url.split("/")[3]));
        if(/^\/admin\/scopes\/[^/]+\/(grants|policy|rules)\/page$/.test(url)) {
          const type=url.split("/")[4];const id=url.split("/")[3];
          if(type==="grants")return send(envelope(F.grantsFor(id) as Record<string,unknown>[]));
          if(type==="rules")return send(envelope((F.limitsPreviewFor(id) as {levels?:{name:string;rules:Record<string,unknown>[]}[]}).levels?.flatMap(l=>l.rules.map(r=>({...r,scope_name:l.name})))??[]));
          return send(envelope(F.policyFor(id) as Record<string,unknown>[]));
        }
        // Synthetic role paths, selected explicitly with sample-* login names.
        if (url === "/admin/auth/me") return send(previewMe);
        if (url === "/admin/auth/login") {
          readBody(body => {
            const username = String(body.username ?? "sample-admin");
            const role = username === "sample-tenant" ? "TENANT_ADMIN" : username === "sample-viewer" ? "VIEWER" : "ADMIN";
            previewMe = {...F.ME, accountId:`preview-${role.toLowerCase()}`,username:`sample-${role.toLowerCase()}`,role,orgId:role === "ADMIN" ? null : "org-acme"};
            previewScenario = username === "sample-empty" ? "empty" : username === "sample-error" ? "error" : username === "sample-tree-on" ? "tree-on" : username === "sample-mode-unknown" ? "mode-unknown" : "normal";
            send(previewMe);
          }); return;
        }
        if (url === "/admin/auth/logout") { res.statusCode = 204; return res.end(); }

        if (url === "/admin/audit") {
          const query = new URL(req.url ?? "/", "http://localhost").searchParams;
          const row = { id: "sample-audit-1", occurred_at: "2026-09-27T02:20:00Z", actor: "demo-admin", action: "provider.update", target_type: "provider", target_id: "sample-provider", detail: { enabled: true, note: "Sample event for UI preview" } };
          return send(Number(query.get("page") ?? 0) > 0 || (query.get("target") && query.get("target") !== row.target_id) || (query.get("since") && new Date(query.get("since")!).getTime() > new Date(row.occurred_at).getTime()) ? [] : [row]);
        }
        if (url === "/admin/budget/trust") return send([{ tag: "sample-budget", generation: 3, state: "FENCED", activation: "PENDING" }]);
        if (url === "/admin/control/effective") return send(F.CONTROL_EFFECTIVE);
        if(url==="/admin/ops/decisions/page")return send({...F.DECISIONS,...envelope((scale?Array.from({length:250},(_,i)=>({...F.DECISIONS.items[0],decision_id:`decision-${String(i).padStart(3,"0")}`})):F.DECISIONS.items).filter(r=>!query.get("provenance")||r.provenance===query.get("provenance"))),items:envelope((scale?Array.from({length:250},(_,i)=>({...F.DECISIONS.items[0],decision_id:`decision-${String(i).padStart(3,"0")}`})):F.DECISIONS.items).filter(r=>!query.get("provenance")||r.provenance===query.get("provenance"))).items.map(r=>({...r,candidates:null,posteriors:null,reward_components:null,weights:null,candidate_count:null}))});
        if(url==="/admin/ops/decisions/entry")return send({...F.DECISIONS.items[0],decision_id:query.get("id"),posteriors:Object.fromEntries(arms.map(a=>[a.arm,{alpha:a.alpha,beta:a.beta}]))});
        if (url === "/admin/ops/decisions") return send(F.DECISIONS);
        if (url === "/admin/bandit/state") return send(F.BANDIT_STATE);
        if (url === "/admin/bandit/cost-state") return send(F.COST_STATE);
        if (url === "/admin/ops/convergence") return send(F.CONVERGENCE);
        if (url === "/admin/registry/models/availability") {
          let body = "";
          req.on("data", chunk => { body += chunk; });
          req.on("end", () => { const ids = JSON.parse(body) as string[]; send([...new Set(models.filter(m => m.enabled && ids.includes(m.model_id)).map(m => m.model_id))]); });
          return;
        }
        if (url === "/admin/registry/providers/page" || url === "/admin/registry/models/page") {
          const params = new URL(req.url!, "http://localhost").searchParams;
          const page = Number(params.get("page") ?? 0), size = Number(params.get("size") ?? 25);
          const search = (params.get("search") ?? "").trim().toLowerCase();
          const isProvider = url.includes("/providers/");
          const filtered = isProvider
            ? providers.filter(p => `${p.name} ${p.adapter_type} ${p.base_url ?? ""}`.toLowerCase().includes(search)).sort((a, b) => a.name.localeCompare(b.name))
            : models.filter(m => (params.get("enabledOnly") !== "true" || m.enabled) && `${m.model_id} ${m.provider_name} ${m.family ?? ""}`.toLowerCase().includes(search)).sort((a, b) => a.provider_name.localeCompare(b.provider_name) || a.model_id.localeCompare(b.model_id));
          const items = filtered.slice(page * size, (page + 1) * size);
          const modelCounts = Object.fromEntries(providers.filter(p => items.some(item => item.id === p.id)).map(p => [p.name, models.filter(m => m.provider_name === p.name).length]));
          return send({ items, total: filtered.length, page, size, modelCounts });
        }
        if (url === "/admin/registry/providers") return send(providers);
        if (url === "/admin/registry/models") return send(models);
        if (url === "/admin/registry/export") {
          return send({ providers, models });
        }
        if (url === "/admin/observe/metrics/overview") return send(F.METRICS_OVERVIEW);
        if (/^\/admin\/observe\/requests\/\d+\/dispatches$/.test(url)) return send({request_id:null,correlation_available:false,page:0,has_next:false,items:[]});
        if (/^\/admin\/observe\/requests\/\d+$/.test(url)) {
          const found = F.REQUESTS.items.find(r => r.id === Number(url.split("/").at(-1)));
          return found ? send(found) : send({error:{message:"No sample request with that ID",type:"not_found_error"}},404);
        }
        if (/^\/admin\/apps\/[^/]+\/members$/.test(url) && req.method === "GET") return send([]);
        if (/^\/admin\/apps\/[^/]+$/.test(url) && req.method === "GET") return send({id:url.split("/").at(-1),org_id:"org-acme",name:"Sample workspace",status:"ACTIVE"});
        if ((/^\/admin\/users\/[^/]+$/.test(url) && req.method === "PATCH") || url.endsWith("/attest") || (/^\/admin\/apps\/[^/]+\/members/.test(url) && req.method !== "GET")) return send({error:{message:"This visual preview does not persist account, membership or recovery changes. Use a disposable integration instance to test mutations.",type:"mock_not_implemented"}},501);
        if (url === "/admin/observe/requests") return send(F.REQUESTS);
        if (url === "/admin/observe/analytics/overview") return send(F.ANALYTICS_OVERVIEW);
        if (url === "/admin/observe/analytics/groupby") return send(F.ANALYTICS_GROUPBY);
        if (url === "/admin/observe/analytics/cache") return send(F.ANALYTICS_CACHE);
        if (url === "/admin/observe/analytics/errors") return send(F.ANALYTICS_ERRORS);

        // The data-plane catalog. With an Authorization header the real gateway narrows this to
        // that key's allowed set; the mock narrows a token ending in "-narrow" so the two readings
        // can both be seen without a running gateway.
        if (url === "/v1/chat/completions" && req.method === "POST") {
          // A second identical prompt answers from cache, so the page's own cache demo works
          // without a Redis. Keyed on the body, which is what the real cache keys on too.
          const bypass = String(req.headers["x-cache-control"] ?? "");
          res.setHeader("X-Request-ID", "req-synthetic-preview");
          res.setHeader("X-Pointsman-Request-ID", "00000000-0000-4000-8000-000000000001");
          res.setHeader("X-Requested-Model", "chat-balanced");
          res.setHeader("X-Resolved-Model", "gpt-4o-mini");
          res.setHeader("X-Model-Resolution", "group chat-balanced");
          res.setHeader("X-Served-Provider", "openai");
          res.setHeader("X-Route-Mode", "weighted-random");
          const seenKey = JSON.stringify(req.headers["x-task-type"] ?? "") + (req.url ?? "");
          const hit = !bypass && mockSeen.has(seenKey);
          mockSeen.add(seenKey);
          res.setHeader("X-Cache", hit ? "HIT" : "MISS");
          if (hit) {
            res.setHeader("X-Cache-Semantic", "true");
            res.setHeader("X-Cache-Similarity", "0.964");
            res.setHeader("X-Cache-Threshold", "0.920");
          }
          res.setHeader("X-Decision-Id", "d-" + Math.random().toString(36).slice(2, 10));
          res.setHeader("X-Guardrail-Result", "passed - 3 rules ran");
          res.setHeader("X-RateLimit-Remaining-Requests", "238");
          res.setHeader("X-RateLimit-Remaining-Tokens", "39412");
          res.setHeader("X-RateLimit-Scope", "organization");
          res.setHeader("X-RateLimit-Dimension", "requests_per_minute");
          res.setHeader("X-Provider-Model", "gpt-4o-mini-2026-07-18");
          res.setHeader("X-Trace-Id", "trace-" + Math.random().toString(36).slice(2, 14));
          return send({
            id: "chatcmpl-mock", object: "chat.completion", model: "gpt-4o-mini",
            choices: [{ index: 0, finish_reason: "stop", message: { role: "assistant",
              content: "A gateway sits between your code and the model providers, so routing, "
                + "limits and logging live in one place instead of in every service." } }],
            usage: { prompt_tokens: 18, completion_tokens: 27, total_tokens: 45 },
          });
        }

        if (["/v1/catalog/page","/v1/catalog/entry","/admin/catalog/page","/admin/catalog/entry","/admin/catalog/lookup"].includes(url)) {
          const query = new URL(req.url ?? "/", "http://localhost").searchParams;
          const narrow = (req.headers.authorization ?? "").trim().endsWith("-narrow");
          const source = narrow ? F.CATALOG_NARROWED.data : scale
            ? [...F.CATALOG.data, ...models.map(m => ({ id: m.model_id, object: "model", created: 0, owned_by: m.provider_name }))] : F.CATALOG.data;
          const defined = source.filter((m): m is NonNullable<typeof m> => !!m);
          if(url.endsWith("/lookup")){let raw="";req.on("data",c=>raw+=c);req.on("end",()=>{const ids=JSON.parse(raw) as string[];send(defined.filter(m=>ids.includes(m.id)));});return;}
          if (url.endsWith("/entry")) { const item = defined.find(m => m.id === query.get("id")); return item ? send(item) : send({ error: { message: "Unavailable to this caller" } }, 404); }
          const search = (query.get("search") ?? "").toLowerCase();
          const rows = defined.filter(m => m.id.toLowerCase().includes(search));
          const page = Number(query.get("page") ?? 0), size = Number(query.get("size") ?? 25);
          return send({ items: rows.slice(page * size, (page + 1) * size), total: rows.length, page, size });
        }
        if (url.startsWith("/admin/registry/group-drafts/")) {
          let raw = "";
          req.on("data", chunk => { raw += chunk; });
          req.on("end", () => {
            const body: unknown = JSON.parse(raw || "null");
            const draft = body as { name?: string; candidates?: { modelId: string; weight: string }[] };
            const ids = Array.isArray(body) ? body : (draft.candidates ?? []).map(c => c.modelId);
            const refs = models.filter(m => ids.includes(m.id));
            if (url.endsWith("/references")) return send(refs);
            const errors = ids.some(id => !refs.some(m => m.id === id && m.enabled)) ? ["A selected provider/model is missing or disabled"] : [];
            send({ models: refs, errors });
          }); return;
        }
        if (url === "/v1/models") {
          const auth = req.headers.authorization ?? "";
          return send(auth.trim().endsWith("-narrow") ? F.CATALOG_NARROWED : F.CATALOG);
        }
        // ── quality-guarded routing ──
        if(url==="/admin/quality/status/summary")return send({...F.QUALITY_STATUS,profiles:undefined,profile_total:scale?250:F.QUALITY_STATUS.profiles.length});
        if(url==="/admin/quality/profiles/page") {
          const source=scale?Array.from({length:250},(_,i)=>({...F.QUALITY_STATUS.profiles[0],id:`profile-${String(i).padStart(3,"0")}`})):F.QUALITY_STATUS.profiles;
          return send(envelope(source.filter(p=>`${p.id} ${p.group} ${p.rubric}`.toLowerCase().includes(search)).map(p=>({...p,qualified:[],qualified_total:scale?2000:p.qualified.length,policy_version:F.QUALITY_STATUS.policy_version}))));
        }
        if(url==="/admin/quality/profiles/qualified/page")return send(envelope((scale?arms.map(a=>({model:a.arm,model_version:"preview",epoch_id:"epoch-preview",evidence_expires_at:"2027-01-01T00:00:00Z",state:"qualified"})):F.QUALITY_STATUS.profiles[0].qualified).filter(q=>q.model.toLowerCase().includes(search))));
        if (url === "/admin/quality/status") return send(F.QUALITY_STATUS);
        if (url === "/admin/quality/epochs/page" || url === "/admin/quality/policy/versions/page") {
          const query = new URL(req.url ?? "/", "http://localhost").searchParams;
          const page = Number(query.get("page") ?? 0), size = Number(query.get("size") ?? 25);
          const search = (query.get("search") ?? "").trim().toLowerCase();
          const source = url.includes("epochs") ? (scale?Array.from({length:250},(_,i)=>({...F.QUALITY_EPOCHS[0],id:`epoch-${i}`,name:`Sample epoch ${String(i).padStart(3,"0")}`})):F.QUALITY_EPOCHS).map(row=>({...row,latency_gate:undefined})) : F.QUALITY_VERSIONS;
          const matches = source.filter(row => JSON.stringify(row).toLowerCase().includes(search));
          return send({ items: matches.slice(page * size, (page + 1) * size), total_items: matches.length, page, size, total_pages: Math.ceil(matches.length / size) });
        }
        if (url === "/admin/quality/epochs") return send(F.QUALITY_EPOCHS);
        if (url === "/admin/quality/policy/versions") return send(F.QUALITY_VERSIONS);
        if (url === "/admin/quality/auxiliary") return send(F.QUALITY_AUX);
        if (url === "/admin/quality/audit") return send(F.QUALITY_AUDIT);
        if (url === "/admin/quality/policy/preview" && req.method === "POST") {
          return send({ valid: false, activeVersion: 2, warnings: [], diff: {},
            errors: ["mock: the preview needs the real gateway; nothing was validated"] });
        }
        // ── the control canvas ──
        if (url === "/admin/guardrails/dry-run" && req.method === "POST") return send(F.DRY_RUN);

        // The routing explain, COMPUTED from the registry fixtures (rungs 1/1.5/2 like the
        // engine's walk; tier rungs empty - the mock has no tier groups) so the what-if drawer
        // is drivable in dev. Breaker/cooldown read healthy here; the down hypothesis composes
        // into standing exactly as the real endpoint's contract says.
        if (url === "/admin/routing/explain") {
          const params = new URLSearchParams((req.url ?? "").split("?")[1] ?? "");
          const modelId = params.get("model") ?? "";
          const down = new Set((params.get("down") ?? "").split(",").filter(Boolean));
          const providerOk = new Map(F.PROVIDERS.map((p) => [p.name, p.enabled]));
          const live = F.MODELS.filter((m) => m.enabled && (providerOk.get(m.provider_name) ?? false));
          const rows = (id: string) => live.filter((m) => m.model_id === id);
          if (rows(modelId).length === 0) {
            return send({ error: { type: "invalid_request_error",
              message: `Model '${modelId}' has no registry record - the ladder never walks for it` } }, 404);
          }
          const entry = (m: { provider_name: string; model_id: string }) => ({
            provider: m.provider_name, model: m.model_id,
            deployment: `${m.provider_name}:${m.model_id}`,
            breaker: "CLOSED", on_cooldown: false,
            hypothetically_down: down.has(m.provider_name),
            standing: !down.has(m.provider_name),
          });
          const listed = new Set<string>();
          const take = (ms: { provider_name: string; model_id: string }[]) =>
            ms.filter((m) => {
              const id = `${m.provider_name}:${m.model_id}`;
              if (listed.has(id)) return false;
              listed.add(id);
              return true;
            }).map(entry);

          const chainIds: string[] = [];
          const seen = new Set([modelId]);
          let cursor = rows(modelId).map((m) => m.fallback_model).find((f) => f != null) ?? null;
          while (cursor && !seen.has(cursor)) {
            seen.add(cursor);
            chainIds.push(cursor);
            cursor = rows(cursor).map((m) => m.fallback_model).find((f) => f != null) ?? null;
          }
          const family = rows(modelId).find((m) => m.family != null)?.family ?? null;
          const rungs = [
            { label: "1", name: "the same model, elsewhere", allowed: true, entries: take(rows(modelId)) },
            { label: "1.5", name: "the chain you declared", allowed: true,
              entries: take(chainIds.flatMap(rows)) },
            { label: "2", name: "the same family", allowed: true,
              entries: family ? take(live.filter((m) => m.family === family && m.model_id !== modelId)) : [] },
            { label: "3", name: "the same tier", allowed: true, entries: [] },
            { label: "4", name: "one tier up", allowed: true, entries: [] },
            { label: "5", name: "one tier down", allowed: true, entries: [] },
          ];
          const reaches = rungs.find((r) => r.allowed && r.entries.some((e) => e.standing));
          return send({ model: modelId, view: "serviceable", down_hypothesis: [...down].sort(),
            reaches_rung: reaches?.label ?? null, exhausted: !reaches, rungs });
        }

        // The cache pair-probe, COMPUTED from the posted texts (not a canned fixture) so the
        // panel is actually drivable in dev: identical texts read 1.0, and word overlap maps
        // into a plausible cosine range with the real endpoint's gates and wire shape. The
        // arithmetic here imitates the hashing embedder's character, it does not claim to be it.
        if (url === "/admin/cache/probe" && req.method === "POST") {
          let raw = "";
          req.on("data", (c) => { raw += c; });
          req.on("end", () => {
            let a = "", b = "";
            try {
              const body = JSON.parse(raw || "{}");
              a = String(body.text_a ?? ""); b = String(body.text_b ?? "");
            } catch { /* fall through to the short-gate */ }
            const threshold = 0.92;
            const gated = a.length < 20 ? "a" : b.length < 20 ? "b" : null;
            let semantic;
            if (gated) {
              semantic = { outcome: "skipped-short", gated_text: gated, similarity: null,
                clears_threshold: null, verifier_accepts: null, would_hit: null };
            } else {
              const tokens = (s: string) => new Set(s.toLowerCase().match(/[a-z0-9]+/g) ?? []);
              const ta = tokens(a); const tb = tokens(b);
              let shared = 0; ta.forEach((t) => { if (tb.has(t)) shared += 1; });
              const union = ta.size + tb.size - shared;
              const jaccard = union === 0 ? 1 : shared / union;
              const similarity = a === b ? 1 : Math.round((0.55 + 0.45 * jaccard) * 1e4) / 1e4;
              const clears = similarity >= threshold;
              const accepts = jaccard >= 0.4;
              semantic = { outcome: "consulted", gated_text: null, similarity,
                clears_threshold: clears, verifier_accepts: accepts,
                would_hit: clears && accepts };
            }
            send({ cache_enabled: true, identical: a === b, threshold,
              verification: "lexical", embedder: "text:minilm-all-MiniLM-L6-v2:384:w256",
              semantic });
          });
          return;
        }
        if (url.endsWith("/keys/browse") || url === "/admin/users/page") {
          const query = new URL(req.url ?? "/", "http://localhost").searchParams;
          const page = Number(query.get("page") ?? 0), size = Number(query.get("size") ?? 25);
          const search = (query.get("search") ?? "").trim().toLowerCase();
          if (url === "/admin/users/page") {
            const source = scale ? Array.from({ length: 250 }, (_, i) => ({ ...F.ACCOUNTS[0], id: `account-${i}`, username: `operator-${String(i).padStart(3, "0")}` })) : F.ACCOUNTS;
            const matches = source.filter(a => `${a.username} ${a.id}`.toLowerCase().includes(search));
            return send({ items: matches.slice(page * size, (page + 1) * size), page, size, total_items: matches.length, total_pages: Math.ceil(matches.length / size) });
          }
          const source = scale ? Array.from({ length: 250 }, (_, i) => ({ ...F.CANVAS_KEYS.items[0], id: `key-${i}`, key_prefix: `preview-${String(i).padStart(3, "0")}`, label: `Sample key ${i}`, kind: i % 5 === 0 ? "UNCLASSIFIED" : "SERVICE" })) : F.CANVAS_KEYS.items;
          const matches = source.filter(k => `${k.key_prefix ?? ""} ${k.label ?? ""}`.toLowerCase().includes(search)
            && (query.get("unclassified") !== "true" || k.kind === "UNCLASSIFIED"));
          return send({ items: matches.slice(page * size, (page + 1) * size), total: matches.length, page, size,
            unclassified_total: source.filter(k => k.kind === "UNCLASSIFIED").length });
        }
        // key model resolution + the tenant default (16 Oct 2026), and the keys drill they live in
        if (url.startsWith("/admin/keys/") && url.endsWith("/resolution")) return send(F.KEY_RESOLUTION);
        if (url.startsWith("/admin/keys/") && url.endsWith("/policy")) return send({});
        if (url.startsWith("/admin/organizations/") && url.endsWith("/default-model")) {
          return req.method === "PUT" ? send(F.HIER_ORG) : send(F.ORG_DEFAULT_MODEL);
        }
        if (/^\/admin\/apps\/[^/]+\/keys$/.test(url)) return send(F.HIER_KEYS);
        if (/^\/admin\/apps\/[^/]+$/.test(url)) return send(F.HIER_APP);
        if (/^\/admin\/organizations\/[^/]+$/.test(url)) return send(F.HIER_ORG);
        if (url.startsWith("/admin/organizations/") && url.includes("/keys")) return send(F.CANVAS_KEYS);
        if (url.startsWith("/admin/keys/") && url.endsWith("/effective-limits")) return send(F.KEY_EFFECTIVE_LIMITS);

        if (url === "/admin/ops/spend") return send(F.OPS_SPEND);
        if (url === "/admin/ops/guardrails/health") return send(F.GUARDRAIL_HEALTH);
        if (url === "/admin/control/guardrails/tenant") return send(F.TENANT_GUARDRAILS);
        if (url === "/admin/control/guardrails/workspace-effective") return send(F.TENANT_GUARDRAILS);

        // ── the scope tree ──
        if (url === "/admin/users") {
          // POST creates; the mock echoes an account so the page can grant against its id.
          if (req.method === "POST") {
            return send({ id: `acc-${Math.random().toString(36).slice(2, 8)}`,
              username: "created", role: "VIEWER", enabled: true }, 201);
          }
          return send(F.ACCOUNTS);
        }
        if (url === "/admin/organizations") return send(envelope((scale?[...F.ORGANIZATIONS.items,...Array.from({length:248},(_,i)=>({...F.ORGANIZATIONS.items[0],id:`org-${i}`,name:`Sample organization ${String(i).padStart(3,"0")}`}))]:F.ORGANIZATIONS.items).filter(o=>o.name.toLowerCase().includes(search))));
        if (/^\/admin\/scopes\/[^/]+\/grants$/.test(url) && req.method === "POST") {
          return send({ id: "g-new", principal_id: "acc-new", scope_id: "sc-acme",
            role: "VIEWER", expires_at: null, granted_by: "acc-dev",
            created_at: new Date().toISOString() }, 201);
        }
        if (url === "/admin/scopes/root") return send(F.SCOPE_ROOT);
        if (/^\/admin\/scopes\/[^/]+\/tree$/.test(url)) return send(F.SCOPE_TREE);
        if (/^\/admin\/scopes\/[^/]+\/grants$/.test(url)) {
          return send(F.grantsFor(url.split("/")[3]));
        }
        if (/^\/admin\/scopes\/[^/]+\/limits\/preview$/.test(url)) {
          return send(F.limitsPreviewFor(url.split("/")[3]));
        }
        if (/^\/admin\/scopes\/[^/]+\/policy$/.test(url)) {
          return send(F.policyFor(url.split("/")[3]));
        }
        if (/^\/admin\/scopes\/[^/]+\/policy\/preview$/.test(url)) {
          const preview: Record<string,unknown> = {...F.policyPreviewFor(url.split("/")[3])};
          if(previewScenario === "tree-on") preview.enforced_on_request_path = true;
          if(previewScenario === "mode-unknown") delete (preview as {enforced_on_request_path?:boolean}).enforced_on_request_path;
          return send(preview);
        }

        // The import dry-run: enough of a plan to exercise all four row states.
        if (url === "/admin/registry/import") {
          return send({
            dry_run: true, applied: false, registry_version: 41,
            plan: {
              creates: 1, updates: 1, unchanged: 1, errors: 1,
              entries: [
                { kind: "provider", key: "openai", action: "UNCHANGED", diff: null,
                  message: null, suggestion: null, warnings: null },
                { kind: "model", key: "openai/gpt-4o", action: "UPDATE",
                  diff: { input_per1k: { from: 0.005, to: 0.0045 } },
                  message: null, suggestion: null, warnings: null },
                { kind: "model", key: "openai/gpt-4o-nano", action: "CREATE", diff: null,
                  message: null, suggestion: null, warnings: null },
                { kind: "model", key: "mystery/x", action: "ERROR", diff: null,
                  message: "unknown provider_name 'mystery'",
                  suggestion: "declare the provider in this file, or create it under Connect first",
                  warnings: null },
              ],
            },
          });
        }

        // An unmatched path 404s and NAMES ITSELF rather than returning a plausible-looking empty
        // page envelope. That envelope was the wrong default: it is a valid shape for a list
        // endpoint and a lie for every other one, so a missing mock reached the page as data and
        // died there instead. /observe/analytics threw "Cannot read properties of undefined
        // (reading 'requests')" for exactly this reason - the page asked for an overview and got a
        // page of nothing. A named 404 puts the gap in the console and in the network tab, where
        // it takes seconds rather than a debugging session.
        res.statusCode = 404;
        res.setHeader("Content-Type", "application/json");
        return res.end(JSON.stringify({
          error: {
            type: "mock_not_implemented",
            message: `No dev-mock fixture for ${req.method ?? "GET"} ${url}. `
              + "Add one in dashboard/mock/plugin.ts (this is the mock, not the gateway).",
          },
        }));
      });
    },
  };
}
