package com.fudan.csp.quality;

import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;

/** Tool-only cleanup: no business test or production Spring configuration is changed. */
public final class PitContextIsolationListener extends AbstractTestExecutionListener {
    @Override public int getOrder() { return Integer.MIN_VALUE; }
    @Override public void beforeTestClass(TestContext context) {
        context.markApplicationContextDirty(HierarchyMode.EXHAUSTIVE);
    }
    @Override public void afterTestClass(TestContext context) {
        context.markApplicationContextDirty(HierarchyMode.EXHAUSTIVE);
    }
}
