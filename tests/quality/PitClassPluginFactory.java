package com.fudan.csp.quality;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.pitest.classinfo.ClassByteArraySource;
import org.pitest.help.PitHelpError;
import org.pitest.junit5.JUnit5TestPluginFactory;
import org.pitest.testapi.*;

/** Tool-only execution granularity; delegate JUnit5 1.2.1 environment and suite handling. */
public final class PitClassPluginFactory implements TestPluginFactory {
    @Override public String name() { return "csp-junit5-class-lifecycle"; }
    @Override public String description() { return "Original JUnit5 classes in isolated PIT mutation JVMs"; }
    @Override public Configuration createTestFrameworkConfiguration(TestGroupConfig groups,
            ClassByteArraySource source, Collection<String> excludedRunners, Collection<String> methods) {
        var delegate = new JUnit5TestPluginFactory()
                .createTestFrameworkConfiguration(groups, source, excludedRunners, methods);
        return new Configuration() {
            @Override public int priority() { return DEFAULT_PRIORITY + 1; }
            @Override public TestSuiteFinder testSuiteFinder() { return delegate.testSuiteFinder(); }
            @Override public Optional<PitHelpError> verifyEnvironment() { return delegate.verifyEnvironment(); }
            @Override public TestUnitFinder testUnitFinder() {
                return (clazz, listener) -> {
                    if (clazz.getEnclosingClass() != null) return List.of();
                    var plan = LauncherFactory.create().discover(LauncherDiscoveryRequestBuilder.request()
                            .selectors(DiscoverySelectors.selectClass(clazz)).build());
                    return plan.containsTests() ? List.of(new PitClassTestUnit(clazz)) : List.of();
                };
            }
        };
    }
}
