package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="pointsman.test.context-fork=decision-browse")
@ActiveProfiles("test")
class OpsDecisionBrowseTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwords;
    @LocalServerPort int port;
    private UUID org=UUID.randomUUID();
    @BeforeEach void seed() {
        accounts.deleteAll();String hash=passwords.encode("pw");
        accounts.save(new AdminAccount("operator",hash,Role.ADMIN));
        accounts.save(new AdminAccount("viewer",hash,Role.VIEWER,org));
        accounts.save(new AdminAccount("unscoped",hash,Role.VIEWER));
        jdbc.execute("drop table if exists decision_log");
        // the migrated shape of the columns the feed reads, V67's feedback revision/state/operation included (closure batch,
        // 18 Oct 2026: this hand-made table lacked them and the feed's select failed with 502)
        jdbc.execute("create table decision_log(decision_id varchar(255) primary key,ts timestamp,tenant varchar(255),task_type varchar(255),strategy varchar(255),provenance varchar(255),action varchar(255),served_arm varchar(255),propensity double precision,params_version bigint,reward double precision,latency_ms bigint,cost_usd double precision,feedback_score double precision,feedback_revision bigint,feedback_state varchar(16),feedback_operation varchar(64),reward_at timestamp,candidates text,posteriors text,reward_components text)");
        for(int n=0;n<61;n++)jdbc.update("insert into decision_log(decision_id,ts,tenant,task_type,strategy,provenance,action,candidates,posteriors) values(?,timestamp '2026-10-17 00:00:00',?,'日本_%','bandit','cost','model','[\"one\",\"two\"]','{\"one\":{\"alpha\":9,\"beta\":1}}')","decision-"+String.format("%03d",n),org.toString());
        jdbc.update("insert into decision_log(decision_id,ts,tenant,task_type,action) values('foreign',timestamp '2026-10-17 00:00:00',?,'foreign','secret')",UUID.randomUUID().toString());
    }
    private String url(String path){return "http://localhost:"+port+path;}
    @Test void metadataPageIsBoundedScopedAndExactDetailIsSeparatelyAuthorized() {
        var page=rest.withBasicAuth("viewer","pw").getForEntity(url("/admin/ops/decisions/page?size=25&page=2"),Map.class);
        assertThat(page.getStatusCode().value()).isEqualTo(200);
        assertThat(page.getBody().get("total_items")).isEqualTo(61);
        var rows=(List<Map>)page.getBody().get("items");assertThat(rows).hasSize(11);
        assertThat(rows.getFirst().get("decision_id")).isEqualTo("decision-010");
        assertThat(rows.getFirst().get("posteriors")).isNull();assertThat(rows.getFirst().get("candidates")).isNull();
        var detail=rest.withBasicAuth("viewer","pw").getForEntity(url("/admin/ops/decisions/entry?id=decision-060"),Map.class);
        assertThat(detail.getBody().get("posteriors")).isNotNull();
        assertThat(rest.withBasicAuth("viewer","pw").getForEntity(url("/admin/ops/decisions/entry?id=foreign"),Map.class).getStatusCode().value()).isEqualTo(404);
        assertThat(rest.withBasicAuth("unscoped","pw").getForEntity(url("/admin/ops/decisions/page"),Map.class).getStatusCode().value()).isEqualTo(403);
        for(String query:List.of("size=101","page=-1","provenance=unknown","strategy=unknown"))assertThat(rest.withBasicAuth("operator","pw").getForEntity(url("/admin/ops/decisions/page?"+query),Map.class).getStatusCode().value()).isEqualTo(400);
    }
    @Test void metadataQueryDoesNotSelectSealedColumns() {
        jdbc.execute("alter table decision_log drop column candidates");jdbc.execute("alter table decision_log drop column posteriors");jdbc.execute("alter table decision_log drop column reward_components");
        var page=rest.withBasicAuth("viewer","pw").getForEntity(url("/admin/ops/decisions/page?size=1"),Map.class);
        assertThat(page.getStatusCode().value()).as("%s",page.getBody()).isEqualTo(200);
        assertThat((List<?>)page.getBody().get("items")).hasSize(1);
    }
}
