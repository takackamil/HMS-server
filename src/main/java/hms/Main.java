package hms;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.Console;
import java.net.URI;
import java.util.Arrays;

@SpringBootApplication
public class Main {
    public static void main(String[] args) throws Exception {
        if (args.length == 0 || !args[0].equals("bootstrap-admin")) {
            SpringApplication.run(Main.class, args);
            return;
        }
        try {
            if (args.length != 3) {
                throw new ApiException(400, "Usage: java -jar hms-server-1.0.0.jar [bootstrap-admin <email> <display name>]");
            }
            String password = readPassword();
            try (var context = new SpringApplicationBuilder(Main.class).web(WebApplicationType.NONE).run()) {
                Accounts.User admin = context.getBean(Accounts.class).bootstrap(args[1], args[2], password);
                System.out.printf("Created administrator %s (ID %d)%n", admin.email, admin.id);
            }
        } catch (ApiException | IllegalArgumentException error) {
            System.err.println(error.getMessage());
            System.exit(1);
        }
    }

    @Bean
    WebMvcConfigurer browserCors(@Value("${hms.browser-origin}") String origin) {
        if (!origin.isEmpty()) validateOrigin(origin);
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                if (!origin.isEmpty()) {
                    registry.addMapping("/api/**").allowedOrigins(origin)
                            .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                            .allowedHeaders("Authorization", "Content-Type", "Idempotency-Key").exposedHeaders("Location");
                }
            }
        };
    }

    @Bean
    FilterRegistrationBean<Filter> apiResponseHeaders() {
        var registration = new FilterRegistrationBean<Filter>((request, response, chain) -> {
            var http = (HttpServletResponse) response;
            http.setHeader("Cache-Control", "no-store");
            http.setHeader("X-Content-Type-Options", "nosniff");
            chain.doFilter(request, response);
        });
        registration.addUrlPatterns("/api/*");
        return registration;
    }

    private static void validateOrigin(String origin) {
        URI uri = URI.create(origin);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null ||
                !origin.equals(uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort()))) {
            throw new IllegalArgumentException("HMS_BROWSER_ORIGIN must be an HTTP(S) origin without a trailing slash");
        }
    }

    private static String readPassword() {
        String password = System.getenv("HMS_ADMIN_PASSWORD");
        if (password != null) return password;
        Console console = System.console();
        char[] input = console == null ? null : console.readPassword("Initial administrator password: ");
        if (input == null) throw new ApiException(400, "Set HMS_ADMIN_PASSWORD when running without an interactive console");
        try {
            return new String(input);
        } finally {
            Arrays.fill(input, '\0');
        }
    }
}
