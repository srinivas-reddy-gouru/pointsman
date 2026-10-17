package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.registry.admin.*;
import dev.pointsman.gateway.tenancy.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Deferred real-PostgreSQL read contract: runs only against this disposable container, never a host gateway. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="pointsman.test.context-fork=dashboard-pg")
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker=true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class DashboardBrowsePostgresTest {
    @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16");
    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",POSTGRES::getJdbcUrl);r.add("spring.datasource.username",POSTGRES::getUsername);r.add("spring.datasource.password",POSTGRES::getPassword);
        r.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");r.add("spring.jpa.database-platform",()->"org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",()->"TIMESTAMP_WITH_TIMEZONE");
        r.add("spring.jpa.hibernate.ddl-auto",()->"validate");r.add("spring.flyway.enabled",()->"true");
    }
    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcTemplate jdbc;
    @Autowired RegistryProviderRepository providers;
    @Autowired RegistryModelRepository models;
    @Autowired dev.pointsman.gateway.guardrail.GuardrailEventRepository events;
    private String url(String path){return "http://localhost:"+port+path;}
    @Test void migratedPostgresBoundsRegistryScopePolicyTrustAndHealthReads() {
        accounts.save(new AdminAccount("pg-scale",passwords.encode("pw"),Role.ADMIN));
        var client=rest.withBasicAuth("pg-scale","pw");
        var registrations=new ArrayList<RegistryModel>();
        for(int n=0;n<200;n++) {
            var provider=providers.saveAndFlush(new RegistryProvider("pg-scale-provider-"+String.format("%03d",n),"openai_compatible"));
            for(int m=0;m<10;m++)registrations.add(new RegistryModel(provider.getId(),"pg-scale-model-"+String.format("%04d",n*10+m)));
        }
        models.saveAllAndFlush(registrations);
        assertThat(models.browse("pg-scale-",false,PageRequest.of(79,25)).getContent()).hasSize(25);
        assertThat(models.browse("pg-scale-",false,PageRequest.of(0,25)).getTotalElements()).isEqualTo(2000);
        assertThat(models.browse("pg-scale-model-1999",false,PageRequest.of(0,25)).getTotalElements()).isEqualTo(1);
        assertThat(providers.browse("pg-scale-",PageRequest.of(7,25)).getContent()).hasSize(25);
        assertThat(models.browse("%",false,PageRequest.of(0,25)).getContent()).isEmpty();
        String root=client.getForObject(url("/admin/scopes/root"),Map.class).get("id").toString();
        var created=client.postForEntity(url("/admin/scopes"),Map.of("parent_id",root,"name","日本_%","slug","pg-scale"),Map.class);
        assertThat(created.getStatusCode().value()).isEqualTo(201);String scope=created.getBody().get("id").toString();
        String path="/admin/scopes/"+scope;
        var rule=client.postForEntity(url(path+"/rules"),Map.of("amount","cost","budget",100,"action","block","window",Map.of("kind","calendar","count",1,"unit","month","anchor_zone","UTC","anchor_reset_time","00:00","anchor_day",1)),Map.class);
        assertThat(rule.getStatusCode().value()).isEqualTo(201);
        for(int n=0;n<61;n++)jdbc.update("insert into limit_rules(id,scope_id,applies_when,count_by,amount,budget,window_kind,window_count,window_unit,anchor_zone,anchor_reset_time,anchor_day,action,action_applies_to,action_duration_seconds,degrade_to) select ?,scope_id,?,count_by,amount,budget,window_kind,window_count,window_unit,anchor_zone,anchor_reset_time,anchor_day,action,action_applies_to,action_duration_seconds,degrade_to from limit_rules where scope_id=? limit 1",UUID.randomUUID(),"{\"model\":\"sample-"+n+"\"}",UUID.fromString(scope));
        var rows=client.getForObject(url(path+"/rules/page?size=25&page=2"),Map.class);assertThat((List<?>)rows.get("items")).hasSize(12);
        assertThat((List<?>)client.getForObject(url(path+"/limits/summary"),Map.class).get("binding")).hasSize(1);
        assertThat(client.getForEntity(url(path+"/grants/page?size=1"),Map.class).getStatusCode().value()).isEqualTo(200);
        var policy=client.postForEntity(url(path+"/policy"),Map.of("subject_kind","SCOPE","key","allowed_models","value",List.of("gpt-4o-mini")),Map.class);
        assertThat(policy.getStatusCode().value()).isEqualTo(201);
        var policies=client.getForObject(url(path+"/policy/page"),Map.class);
        assertThat((Map)((List<?>)policies.get("items")).getFirst()).doesNotContainKey("value");
        assertThat(client.getForObject(url(path+"/policy/entry/"+policy.getBody().get("id")),Map.class).get("value")).isEqualTo(List.of("gpt-4o-mini"));
        for(int n=0;n<251;n++)jdbc.update("insert into budget_trust(tag,generation,state) values(?,3,'FENCED')","pg-tag-"+String.format("%03d",n));
        var trust=client.getForObject(url("/admin/budget/trust/page?size=25&page=10&search=pg-tag-"),Map.class);assertThat((List<?>)trust.get("items")).hasSize(1);assertThat(trust.get("total")).isEqualTo(251);
        for(int n=0;n<50;n++)jdbc.update("insert into guardrail_events(occurred_at,tenant_id,guardrail_name,stage,action,mode,detail) values(now(),?,'pii','input','flag','monitor','{}'::jsonb)","pg-org-"+String.format("%03d",n));
        assertThat(events.flagCountsByRuleAndTenant(java.time.Instant.now().minusSeconds(3600),List.of("pii"))).hasSize(3);
    }
}
