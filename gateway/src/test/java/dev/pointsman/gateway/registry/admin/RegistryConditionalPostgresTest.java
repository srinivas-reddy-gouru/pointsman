package dev.pointsman.gateway.registry.admin;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
/** Same preservation, race, import and readout regressions on migrated PostgreSQL; skipped without an existing daemon. */
@Testcontainers(disabledWithoutDocker=true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class RegistryConditionalPostgresTest extends RegistryConditionalEditTest {
 @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("postgres:16");
 @DynamicPropertySource static void database(DynamicPropertyRegistry r){
  r.add("spring.datasource.url",POSTGRES::getJdbcUrl);r.add("spring.datasource.username",POSTGRES::getUsername);r.add("spring.datasource.password",POSTGRES::getPassword);
  r.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");r.add("spring.jpa.database-platform",()->"org.hibernate.dialect.PostgreSQLDialect");
  r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",()->"TIMESTAMP_WITH_TIMEZONE");r.add("spring.jpa.hibernate.ddl-auto",()->"validate");r.add("spring.flyway.enabled",()->"true");
 }
}
