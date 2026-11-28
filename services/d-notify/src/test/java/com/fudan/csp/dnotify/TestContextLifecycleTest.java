package com.fudan.csp.dnotify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestContextManager;

class TestContextLifecycleTest {
    @Test
    void req_p_026_contextSwitchClosesPreviousHttpResourcesBeforeNextSuite() throws Exception {
        var firstManager = new TestContextManager(FirstSuite.class);
        var secondManager = new TestContextManager(SecondSuite.class);
        try {
            var firstContext = firstManager.getTestContext().getApplicationContext();
            var first = firstContext.getBean(Endpoint.class);
            assertThat(read(first.uri())).isEqualTo("first");
            var secondContext = secondManager.getTestContext().getApplicationContext();
            var second = secondContext.getBean(Endpoint.class);
            assertThat(read(second.uri())).isEqualTo("second");
            assertThat(first.closed.get()).as("旧上下文必须及时释放HTTP和后台资源").isTrue();
            assertThatThrownBy(() -> read(first.uri())).isInstanceOf(java.io.IOException.class);
            assertThat(second.closed.get()).isFalse();
        } finally {
            secondManager.getTestContext().markApplicationContextDirty(HierarchyMode.EXHAUSTIVE);
            firstManager.getTestContext().markApplicationContextDirty(HierarchyMode.EXHAUSTIVE);
        }
    }

    private static String read(URI uri) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    @ContextConfiguration(classes = FirstConfiguration.class)
    static class FirstSuite { }
    @ContextConfiguration(classes = SecondConfiguration.class)
    static class SecondSuite { }
    @Configuration(proxyBeanMethods = false)
    static class FirstConfiguration {
        @Bean(destroyMethod = "close") Endpoint endpoint() throws Exception { return new Endpoint("first"); }
    }
    @Configuration(proxyBeanMethods = false)
    static class SecondConfiguration {
        @Bean(destroyMethod = "close") Endpoint endpoint() throws Exception { return new Endpoint("second"); }
    }

    static final class Endpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicBoolean closed = new AtomicBoolean();
        final URI address;
        Endpoint(String value) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            server.createContext("/", exchange -> {
                byte[] body = value.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) { output.write(body); }
            });
            server.start();
        }
        URI uri() { return address; }
        @Override public void close() { server.stop(0); closed.set(true); }
    }
}
