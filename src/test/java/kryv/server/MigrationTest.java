package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A database of an earlier version, with something in it. */
class MigrationTest {
    @Test
    void whatWasThereStaysAndCounts() throws IOException {
        try (EmbeddedPostgres database = EmbeddedPostgres.builder().start()) {
            var source = database.getPostgresDatabase();
            Flyway.configure().dataSource(source).target("1").load().migrate();
            JdbcClient db = JdbcClient.create(source);
            db.sql("""
                    INSERT INTO account (id, plan, created_at, head)
                    VALUES ('00000000-0000-4000-8000-000000000001', 'free', now(), decode(repeat('00', 32), 'hex'))""")
                    .update();
            db.sql("""
                    INSERT INTO link (account_id, seq, contents, code, created_at)
                    SELECT id, 1, decode('0102', 'hex'), decode(repeat('00', 32), 'hex'), now() FROM account""")
                    .update();
            Flyway.configure().dataSource(source).load().migrate();
            assertThat(db.sql("SELECT link_bytes FROM account").query(Long.class).single()).isEqualTo(2 + 128);
            assertThat(db.sql("SELECT l.generation = a.generation FROM link l JOIN account a ON a.id = l.account_id")
                            .query(Boolean.class)
                            .single())
                    .isTrue();
            assertThat(db.sql("SELECT count(*) FROM login").query(Long.class).single()).isZero();
        }
    }
}
