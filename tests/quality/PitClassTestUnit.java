package com.fudan.csp.quality;

import java.util.ArrayList;
import java.util.List;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.pitest.testapi.Description;
import org.pitest.testapi.ResultCollector;
import org.pitest.testapi.TestUnit;

/** Execute the original JUnit5 class, including every parameterized case and lifecycle. */
public final class PitClassTestUnit implements TestUnit {
    private final Class<?> testClass;
    private final Description description;
    public PitClassTestUnit(Class<?> testClass) {
        this.testClass = testClass;
        this.description = new Description("full-class", testClass);
    }
    @Override public Description getDescription() { return description; }
    @Override public void execute(ResultCollector collector) {
        collector.notifyStart(description);
        List<Throwable> failures = new ArrayList<>();
        int[] executed = {0};
        var listener = new TestExecutionListener() {
            @Override public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (id.isTest()) executed[0]++;
                if (result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {
                    failures.add(result.getThrowable().orElseGet(() -> new AssertionError("JUnit test aborted")));
                }
            }
            @Override public void executionSkipped(TestIdentifier id, String reason) {
                failures.add(new AssertionError("JUnit test skipped: " + reason));
            }
        };
        try {
            LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(testClass)).build(), listener);
        } catch (Throwable failure) {
            failures.add(failure);
        }
        if (executed[0] == 0) failures.add(new AssertionError("No original JUnit tests executed"));
        if (failures.isEmpty()) collector.notifyEnd(description);
        else {
            Throwable first = failures.get(0);
            failures.stream().skip(1).forEach(first::addSuppressed);
            collector.notifyEnd(description, first);
        }
    }
}
