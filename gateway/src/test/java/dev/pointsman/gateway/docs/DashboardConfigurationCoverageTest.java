package dev.pointsman.gateway.docs;
import org.junit.jupiter.api.Test;
import java.nio.file.*;import java.util.*;import java.util.regex.*;
import static org.assertj.core.api.Assertions.*;
class DashboardConfigurationCoverageTest {
 @Test void boundFamiliesAreEnumeratedFromAuthoritativeSources() throws Exception {
  var root=Path.of("src/main/java");var rows=new TreeSet<String>();var pattern=Pattern.compile("@ConfigurationProperties\\(\\s*(?:prefix\\s*=\\s*)?\"([^\"]+)\"");
  try(var paths=Files.walk(root)){for(var p:paths.filter(x->x.toString().endsWith(".java")).toList()){var m=pattern.matcher(Files.readString(p));while(m.find())rows.add("| `"+m.group(1)+"` | `gateway/"+p.toString().replace('\\','/')+"` | Deployment/API ownership above; no inferred editor |\n");}}
  assertThat(rows.size()).isGreaterThan(30);String generated="\n| Bound prefix | Authoritative declaration | Treatment |\n|---|---|---|\n"+String.join("",rows)+"\n";
  var page=Path.of("../docs/reference/dashboard-configuration.md");var source=Files.readString(page);String start="<!-- bound-sources:begin -->",end="<!-- bound-sources:end -->";int a=source.indexOf(start)+start.length(),b=source.indexOf(end);assertThat(a).isGreaterThan(start.length());assertThat(b).isGreaterThan(a);
  if(Boolean.getBoolean("pointsman.docs.write"))Files.writeString(page,source.substring(0,a)+generated+source.substring(b));else assertThat(source.substring(a,b)).as("Regenerate with -Dtest=DashboardConfigurationCoverageTest -Dpointsman.docs.write=true").isEqualTo(generated);
 }
 @Test void studioExportAllowlistHasReviewedBackendContracts() throws Exception {
  var ui=Files.readString(Path.of("../dashboard/src/lib/configStudio.ts"));var matcher=Pattern.compile("^  \"(pointsman[^\"]+)\": ",Pattern.MULTILINE).matcher(ui);var keys=new TreeSet<String>();while(matcher.find())keys.add(matcher.group(1));
  assertThat(keys).containsExactlyInAnyOrder("pointsman.cache.enabled","pointsman.cache.min-prompt-chars","pointsman.cache.l1.max-size","pointsman.cache.l1.ttl-minutes","pointsman.cache.l2.ttl-hours","pointsman.cache.modalities.text.threshold","pointsman.cache.refresh-on-hit","pointsman.fallback.max-attempts","pointsman.fallback.allow-tier-up","pointsman.routing.smart-routing-enabled","pointsman.guardrails.enabled");
  var projection=Files.readString(Path.of("src/main/java/dev/pointsman/gateway/api/admin/ControlEffectiveService.java"));for(var key:keys)assertThat(projection).contains("\""+key+"\"");
  // A new export requires changing this reviewed contract set; derived values never acquire a writer from projection alone.
  assertThat(ui).doesNotContain("strategy-availability\": {","allowed-tenant-count\": {","question-version\": {");
 }
 @Test void modelAdvancedChoicesMatchTheServerVocabulary() throws Exception {
  var ui=Files.readString(Path.of("../dashboard/src/components/registry/ModelAdvanced.tsx"));
  for(var item:dev.pointsman.gateway.registry.CapabilityVector.Modality.values())assertThat(ui).contains("'"+item.name().toLowerCase(java.util.Locale.ROOT)+"'");
  for(var item:dev.pointsman.gateway.registry.CapabilityVector.Feature.values())assertThat(ui).contains("'"+item.name().toLowerCase(java.util.Locale.ROOT)+"'");
  for(var effort:dev.pointsman.gateway.registry.GenerationControls.REASONING_EFFORTS)assertThat(ui).contains("'"+effort+"'");
  assertThat(ui).contains("reasoningAllowed", "cl100k_base", "o200k_base", "Maximum input", "TRUNCATE", "REFUSE");
  assertThat(Files.readString(Path.of("../dashboard/src/pages/connect/ModelForm.tsx"))).contains("provider.data?.adapter_type===\"openai_compatible\"");
 }

}
