package dev.pointsman.gateway.api.admin;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.jdbc.core.JdbcTemplate;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@JdbcTest(properties = "spring.flyway.enabled=false")
class BudgetTrustBrowseTest {
    @Autowired JdbcTemplate jdbc;
    @Test void filtersAndPagesMetadataBeforeMaterializationAndPreservesExactGeneration() {
        jdbc.execute("create table budget_trust(tag varchar(255) primary key,generation bigint,state varchar(32),activation_state varchar(32),fence_reason varchar(255))");
        for(int i=0;i<250;i++) jdbc.update("insert into budget_trust values(?,3,?,'PENDING',null)","tag-"+String.format("%03d",i),i%5==0?"FENCED":"TRUSTED");
        jdbc.update("insert into budget_trust values('日本_%',7,'RECOVERING','PENDING',null)");
        jdbc.update("insert into budget_trust values('uninitialized',3,'UNINITIALIZED','NONE',null)");
        var controller=new BudgetTrustBrowseController(jdbc,mock(ControlPlaneAuthz.class));
        var page=controller.page(1,25,"tag","");
        assertThat(page.items()).hasSize(25); assertThat(page.total()).isEqualTo(250);
        assertThat(page.inventory_total()).isEqualTo(252); assertThat(page.fenced_total()).isEqualTo(50);
        assertThat(controller.page(0,25,"_%","").items()).extracting(r->r.tag()).containsExactly("日本_%");
        assertThat(controller.page(0,25,"","FENCED").total()).isEqualTo(50);
        assertThat(controller.page(0,25,"","UNINITIALIZED").total()).isEqualTo(1);
        assertThatThrownBy(()->controller.page(0,25,"","NEEDS_RECOVERY")).hasMessageContaining("state");
        assertThat(controller.entry("tag-249").generation()).isEqualTo(3);
        assertThatThrownBy(()->controller.page(0,101,"","")).hasMessageContaining("size");
        assertThatThrownBy(()->controller.page(0,25,"","made-up")).hasMessageContaining("state");
    }
}
