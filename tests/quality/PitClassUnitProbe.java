package com.fudan.csp.quality;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.pitest.testapi.*;

/** REQ-P-026: whole-class execution must retain all original tests and lifecycle. */
public final class PitClassUnitProbe {
    private static int assertions, closures;
    public static final class Passing {
        @Test void req_p_026_first() { assertions++; }
        @Test void req_p_026_second() { assertions++; }
        @AfterAll static void close() { closures++; }
    }
    public static final class Failing {
        @Test void req_p_026_failureIsReported() { throw new AssertionError("deliberate behavioral failure"); }
    }
    private static final class Collector implements ResultCollector {
        final List<Throwable> failures = new ArrayList<>();
        int started, ended;
        public void notifyStart(Description d) { started++; }
        public void notifyEnd(Description d) { ended++; }
        public void notifyEnd(Description d, Throwable t) { ended++; failures.add(t); }
        public void notifySkipped(Description d) { throw new AssertionError("Test must not be skipped"); }
        public boolean shouldExit() { return false; }
    }
    public static void main(String[] args) throws Exception {
        var constructor = Class.forName("com.fudan.csp.quality.PitClassTestUnit").getConstructor(Class.class);
        var passed = new Collector();
        ((TestUnit) constructor.newInstance(Passing.class)).execute(passed);
        if (assertions != 2 || closures != 1 || passed.started != 1 || passed.ended != 1
                || !passed.failures.isEmpty()) throw new AssertionError("Class lifecycle or assertions omitted");
        var failed = new Collector();
        ((TestUnit) constructor.newInstance(Failing.class)).execute(failed);
        if (failed.started != 1 || failed.ended != 1 || failed.failures.size() != 1) {
            throw new AssertionError("Behavioral test failure did not reach PIT");
        }
        System.out.println("REQ-P-026 full class preserves assertions, lifecycle and failure reporting");
    }
}
