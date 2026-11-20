package dev.pointsman.gateway.identity;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The migration pin: a key that existed BEFORE the kind distinction is stamped UNCLASSIFIED by
 * V34 — deliberately not SERVICE. Service is a declaration somebody made; unclassified is the
 * honest record that nobody was asked, and it is what lets a surface show what still needs
 * classifying. Proven the only honest way: migrate a real Postgres to V33, insert a
 * pre-distinction key, migrate to head, and read back what the stamp says.
 *
 * <p>No Spring context — plain Flyway + JDBC, the same artifacts production boots with.
 */
@Testcontainers(disabledWithoutDocker = true)
class V34UnclassifiedStampTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    @Test
    void keysThatPredateTheDistinctionAreStampedUnclassified_neverService() throws Exception {
        Flyway toV33 = Flyway.configure()
                .dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration")
                .target("33")
                .load();
        toV33.migrate();


        try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             Statement s = c.createStatement()) {
            // a key issued in the pre-distinction world: nothing about it claims a kind
            s.execute("insert into api_keys (key_hash, key_prefix) values ('pre-v34-hash', 'sk-pointsman-')");

            // to V34 exactly: the stamp under test (V35 is the clean break, proven after)
            Flyway.configure()
                    .dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                    .locations("classpath:db/migration")
                    .target("34")
                    .load()
                    .migrate();

            try (ResultSet rs = s.executeQuery(
                    "select kind, owner_account_id from api_keys where key_hash = 'pre-v34-hash'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("kind")).isEqualTo("UNCLASSIFIED");
                assertThat(rs.getString("owner_account_id")).isNull();
            }
            try (ResultSet rs = s.executeQuery("select count(*) from api_keys where kind = 'SERVICE'")) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("the migration must not launder nobody-was-asked into a declaration")
                        .isZero();
            }

            // …and V35 is the clean break: migrating to head VOIDS the pre-format key entirely.
            Flyway.configure()
                    .dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();
            try (ResultSet rs = s.executeQuery("select count(*) from api_keys")) {
                rs.next();
                assertThat(rs.getInt(1))
                        .as("every key issued before the format change is void - rows deleted, not kept")
                        .isZero();
            }
        }
    }
}
