package com.fudan.csp.quality;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestExecutionListener;

/** REQ-P-026: real Spring contexts must close and reload between repeated PIT launches. */
@ContextConfiguration(classes = PitContextIsolationProbe.Config.class)
public final class PitContextIsolationProbe {
    @Configuration static class Config { }

    public static void main(String[] args) throws Exception {
        var manager = new TestContextManager(PitContextIsolationProbe.class);
        var testContext = manager.getTestContext();
        var first = (ConfigurableApplicationContext) testContext.getApplicationContext();
        var listener = (TestExecutionListener) Class.forName(
                "com.fudan.csp.quality.PitContextIsolationListener").getConstructor().newInstance();
        listener.beforeTestClass(testContext);
        if (first.isActive()) throw new AssertionError("Previous cached context was not closed");
        var second = (ConfigurableApplicationContext) testContext.getApplicationContext();
        if (first == second || !second.isActive()) throw new AssertionError("Fresh context was not loaded");
        listener.afterTestClass(testContext);
        if (second.isActive()) throw new AssertionError("Completed context was not closed");
        System.out.println("REQ-P-026 real Spring context close/reload/close passed");
    }
}
