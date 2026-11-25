package com.fudan.csp.dnotify;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Existing behavior assertions run through authenticated HTTP, without disabling security. */
abstract class NotifyHttpTest {
    static final NotifyIdentityFixture IDENTITY = new NotifyIdentityFixture();
    @Autowired(required = false) TestRestTemplate authenticatedHttp;
    @Autowired(required = false) org.springframework.jdbc.core.JdbcTemplate cleanupJdbc;

    @DynamicPropertySource
    static void identity(DynamicPropertyRegistry registry) { IDENTITY.properties(registry); }

    @BeforeEach
    void credentials() {
        if (cleanupJdbc != null) {
            cleanupJdbc.update("DELETE FROM notify_delivery_attempt");
            cleanupJdbc.update("DELETE FROM notify_message_read");
        }
        if (authenticatedHttp == null) return;
        authenticatedHttp.getRestTemplate().setInterceptors(java.util.List.of((request, body, execution) -> {
            boolean send = request.getMethod() == HttpMethod.POST
                    && request.getURI().getPath().endsWith("/messages");
            request.getHeaders().setBearerAuth(IDENTITY.token(send ? 71 : 90, send ? "m1-seat" : null));
            if (send) request.getHeaders().set("X-Caller-Service", "m1-seat");
            return execution.execute(request, body);
        }));
    }
}
