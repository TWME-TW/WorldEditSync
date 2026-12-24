package dev.twme.worldeditsync.paper.update;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdateCheckerTest {

    @Test
    public void reportsOnlyHigherVersions() {
        assertTrue(UpdateChecker.isNewer("0.1.2", "0.1.1"));
        assertTrue(UpdateChecker.isNewer("0.1.10", "0.1.9"));
        assertTrue(UpdateChecker.isNewer("1.0", "0.9.9"));
        assertFalse(UpdateChecker.isNewer("0.1.1", "0.1.1"));
        assertFalse(UpdateChecker.isNewer("0.1", "0.1.0"));
        assertFalse("the update service can lag behind GitHub", UpdateChecker.isNewer("0.1.0", "0.1.1"));
        assertFalse(UpdateChecker.isNewer("unknown", "0.1.1"));
    }
}
