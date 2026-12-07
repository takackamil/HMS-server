package hms;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class PostgresTestDatabase implements AutoCloseable {
    private final EmbeddedPostgres postgres = EmbeddedPostgres.start();

    PostgresTestDatabase() throws IOException {}

    ConfigurableApplicationContext start(WebApplicationType type, String... options) {
        var args = new ArrayList<>(List.of("--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"),
                "--spring.datasource.username=postgres", "--spring.datasource.password=",
                "--server.address=127.0.0.1", "--server.port=0", "--spring.main.banner-mode=off"));
        args.addAll(List.of(options));
        return new SpringApplicationBuilder(Main.class).web(type).run(args.toArray(String[]::new));
    }

    @Override
    public void close() throws IOException {
        postgres.close();
    }
}
