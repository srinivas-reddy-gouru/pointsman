package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.IdentityAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

// SCHEMA: entity-generated on Postgres (create-drop), NOT migrations. Proves row-lock
// serialization through the real repository/service; not projection or HTTP authorization.
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(AdminAccountService.class)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdminAccountSafetyPostgresTest {
 @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");
 @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
  r.add("spring.datasource.url",PG::getJdbcUrl);r.add("spring.datasource.username",PG::getUsername);r.add("spring.datasource.password",PG::getPassword);
  r.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");r.add("spring.jpa.database-platform",()->"org.hibernate.dialect.PostgreSQLDialect");
  r.add("spring.jpa.hibernate.ddl-auto",()->"create-drop");r.add("spring.flyway.enabled",()->"false");
 }
 @Autowired AdminAccountRepository users;
 @Autowired AdminAccountService service;
 @MockitoBean PasswordEncoder encoder;
 @MockitoBean AdminAuditor auditor;
 @MockitoBean IdentityAdminService identity;
 @Test void concurrentDisablesCannotRemoveBothGlobalAdministrators() throws Exception {
  var first=users.save(new AdminAccount("first", "hash", Role.ADMIN));
  var second=users.save(new AdminAccount("second", "hash", Role.ADMIN));
  var gate=new CyclicBarrier(2);
  try(var workers=Executors.newVirtualThreadPerTaskExecutor()) {
   var a=workers.submit(()->disable(first,gate));var b=workers.submit(()->disable(second,gate));
   assertThat(java.util.List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder("disabled","refused");
  }
  assertThat(users.findAll().stream().filter(AdminAccount::isEnabled).count()).isEqualTo(1);
 }
 String disable(AdminAccount account,CyclicBarrier gate) throws Exception {
  gate.await(5,TimeUnit.SECONDS);
  try { service.updateUser(account.getId(),false,null);return "disabled"; }
  catch(AdminException e){assertThat(e.getMessage()).contains("At least one");return "refused";}
 }
}
