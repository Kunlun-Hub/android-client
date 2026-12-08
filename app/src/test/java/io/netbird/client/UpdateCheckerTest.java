package io.netbird.client;

import org.junit.Assert;
import org.junit.Test;

public class UpdateCheckerTest {
    @Test
    public void detectsNewerSemanticVersions() {
        Assert.assertTrue(UpdateChecker.isNewer("0.77.2", "v0.77.1"));
        Assert.assertTrue(UpdateChecker.isNewer("1.0.0", "0.99.9"));
        Assert.assertFalse(UpdateChecker.isNewer("0.77.1", "v0.77.1"));
        Assert.assertFalse(UpdateChecker.isNewer("0.77.0", "0.77.1"));
        Assert.assertFalse(UpdateChecker.isNewer("0.77.2-beta", "0.77.2"));
        Assert.assertTrue(UpdateChecker.isNewer("0.81.3.74", "0.81.3", 72));
        Assert.assertFalse(UpdateChecker.isNewer("0.81.3.74", "0.81.3", 74));
        Assert.assertFalse(UpdateChecker.isNewer("0.81.3.74", "0.81.3", 75));
        Assert.assertTrue(UpdateChecker.isNewer("0.81.3.72", "0.81.3"));
    }

    @Test
    public void evaluatesCachedUpdateState() {
        UpdateChecker.State available = UpdateChecker.State.evaluate("0.85.2", "0.85.1", 851);
        Assert.assertEquals(UpdateChecker.State.AVAILABLE, available.status);
        Assert.assertTrue(available.updateAvailable);
        Assert.assertEquals("0.85.2", available.latestVersion);

        UpdateChecker.State equal = UpdateChecker.State.evaluate("0.85.1", "0.85.1", 851);
        Assert.assertEquals(UpdateChecker.State.UP_TO_DATE, equal.status);
        Assert.assertFalse(equal.updateAvailable);

        UpdateChecker.State older = UpdateChecker.State.evaluate("0.85.0", "0.85.1", 851);
        Assert.assertEquals(UpdateChecker.State.UP_TO_DATE, older.status);
        Assert.assertFalse(older.updateAvailable);

        // A rebuild of the same versionName is newer until its build segment
        // matches the installed versionCode.
        UpdateChecker.State rebuilt = UpdateChecker.State.evaluate("0.85.1.852", "0.85.1", 851);
        Assert.assertEquals(UpdateChecker.State.AVAILABLE, rebuilt.status);
        Assert.assertEquals(UpdateChecker.State.UP_TO_DATE,
                UpdateChecker.State.evaluate("0.85.1.852", "0.85.1", 852).status);

        // No successful check has populated the cache yet.
        Assert.assertEquals(UpdateChecker.State.UNKNOWN,
                UpdateChecker.State.evaluate(null, "0.85.1", 851).status);
        Assert.assertEquals(UpdateChecker.State.UNKNOWN,
                UpdateChecker.State.evaluate("  ", "0.85.1", 851).status);
        Assert.assertEquals(UpdateChecker.State.UNKNOWN, UpdateChecker.State.unknown().status);
        Assert.assertFalse(UpdateChecker.State.unknown().updateAvailable);
    }
}
