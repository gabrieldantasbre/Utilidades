package br.plannerpro;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.web.filter.OncePerRequestFilter;

@SpringBootApplication
public class PlannerApplication {
    public static void main(String[] args) {
        var context = SpringApplication.run(PlannerApplication.class, args);
        Thread.ofPlatform().daemon().name("desktop-lifecycle").start(() -> {
            try {
                // The desktop process owns the write end of this pipe.
                while (System.in.read() != -1) {
                    // Wait for the desktop to close the channel.
                }
            } catch (IOException ignored) {
                // A closed pipe also means the desktop has exited.
            }
            context.close();
        });
    }

    @Bean
    Clock clock() {
        return Clock.systemDefaultZone();
    }

    @EventListener
    void publishPort(WebServerInitializedEvent event) {
        System.out.println("PLANNER_PORT=" + event.getWebServer().getPort());
        System.out.flush();
    }

    @Bean
    OncePerRequestFilter desktopToken(@Value("${planner.token}") String token) {
        if (token.isBlank()) {
            throw new IllegalArgumentException("O token local do Planner é obrigatório.");
        }
        byte[] expected = token.getBytes(StandardCharsets.UTF_8);
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                String header = request.getHeader("X-Planner-Token");
                if (header == null || !MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))) {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }
}
