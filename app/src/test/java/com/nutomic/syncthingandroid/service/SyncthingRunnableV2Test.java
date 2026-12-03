package com.nutomic.syncthingandroid.service;

import org.junit.Test;

import java.security.InvalidParameterException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SyncthingRunnableV2Test {

    private static final String BIN = "/data/app/~~abc/io.github.codexgw.syncthingandroid-1/lib/arm64/libsyncthing.so";
    private static final String HOME = "/data/user/0/io.github.codexgw.syncthingandroid/files";

    private static void assertNoLegacyFlags(String[] args) {
        for (String arg : args) {
            assertFalse("Legacy -home flag must not appear: " + arg, "-home".equals(arg));
            assertFalse("Legacy -generate flag must not appear: " + arg, "-generate".equals(arg));
            assertFalse("Legacy -logflags flag must not appear: " + arg, arg.startsWith("-logflags"));
            assertFalse("Legacy --logflags flag must not appear: " + arg, arg.startsWith("--logflags"));
            assertFalse("Legacy -no-browser flag must not appear: " + arg, "-no-browser".equals(arg));
            assertFalse("Legacy -reset-database flag must not appear: " + arg, "-reset-database".equals(arg));
            assertFalse("Legacy -reset-deltas flag must not appear: " + arg, "-reset-deltas".equals(arg));
        }
    }

    @Test
    public void buildCommandArgs_deviceId() {
        String[] args = SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.deviceid, false);
        assertArrayEquals(new String[]{BIN, "device-id", "--home", HOME}, args);
        assertNoLegacyFlags(args);
    }

    @Test
    public void buildCommandArgs_generate() {
        String[] args = SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.generate, false);
        assertArrayEquals(new String[]{BIN, "generate", "--home", HOME}, args);
        assertNoLegacyFlags(args);
    }

    @Test
    public void buildCommandArgs_mainDefault() {
        String[] args = SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.main, false);
        assertArrayEquals(new String[]{BIN, "serve", "--home", HOME, "--no-browser"}, args);
        assertNoLegacyFlags(args);
    }

    @Test
    public void buildCommandArgs_mainResetDeltaIdxs() {
        String[] args = SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.main, true);
        assertArrayEquals(
                new String[]{BIN, "serve", "--home", HOME, "--no-browser", "--debug-reset-delta-idxs"},
                args);
        assertNoLegacyFlags(args);
    }

    @Test
    public void buildCommandArgs_resetDatabase() {
        String[] args = SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.resetdatabase, false);
        assertArrayEquals(new String[]{BIN, "debug", "reset-database", "--home", HOME}, args);
        assertNoLegacyFlags(args);
    }

    @Test
    public void buildCommandArgs_rejectsResetDeltaIdxsForNonMainCommands() {
        for (SyncthingRunnable.Command cmd : new SyncthingRunnable.Command[]{
                SyncthingRunnable.Command.deviceid,
                SyncthingRunnable.Command.generate,
                SyncthingRunnable.Command.resetdatabase
        }) {
            try {
                SyncthingRunnable.buildCommandArgs(BIN, HOME, cmd, true);
                fail("Expected InvalidParameterException for resetDeltaIdxs=true on " + cmd);
            } catch (InvalidParameterException expected) {
                // expected
            }
        }
    }

    @Test(expected = InvalidParameterException.class)
    public void buildCommandArgs_rejectsNullCommand() {
        SyncthingRunnable.buildCommandArgs(BIN, HOME, null, false);
    }

    @Test
    public void joinSttraceFacilities_joinsWithCommasDeterministically() {
        assertEquals("", SyncthingRunnable.joinSttraceFacilities(null));
        assertEquals("", SyncthingRunnable.joinSttraceFacilities(Collections.emptyList()));
        assertEquals("model", SyncthingRunnable.joinSttraceFacilities(Collections.singletonList("model")));
        assertEquals(
                "api,db,model",
                SyncthingRunnable.joinSttraceFacilities(Arrays.asList("model", "api", "db")));
        assertEquals(
                "api,model",
                SyncthingRunnable.joinSttraceFacilities(Arrays.asList(" model ", "", "   ", null, "api")));
        assertFalse(
                SyncthingRunnable.joinSttraceFacilities(Arrays.asList("model", "protocol")).contains(" "));
    }

    @Test
    public void classifyExitCode_matchesSyncthingV2Svcutil() {
        assertEquals(SyncthingRunnable.ExitAction.STOP, SyncthingRunnable.classifyExitCode(0));
        assertEquals(SyncthingRunnable.ExitAction.STOP, SyncthingRunnable.classifyExitCode(137));
        assertEquals(SyncthingRunnable.ExitAction.RESTART, SyncthingRunnable.classifyExitCode(3));
        assertEquals(SyncthingRunnable.ExitAction.NO_RESTART, SyncthingRunnable.classifyExitCode(5));
        assertEquals(SyncthingRunnable.ExitAction.CRASH, SyncthingRunnable.classifyExitCode(1));
        assertEquals(SyncthingRunnable.ExitAction.CRASH, SyncthingRunnable.classifyExitCode(2));
        assertEquals(SyncthingRunnable.ExitAction.CRASH, SyncthingRunnable.classifyExitCode(4));
        assertEquals(SyncthingRunnable.ExitAction.CRASH, SyncthingRunnable.classifyExitCode(80));
        assertEquals(SyncthingRunnable.ExitAction.CRASH, SyncthingRunnable.classifyExitCode(-1));
    }

    @Test
    public void restartRateLimiter_capsThreeRestartsPerFiveMinutesAndRecovers() {
        SyncthingRunnable.RestartRateLimiter limiter = new SyncthingRunnable.RestartRateLimiter();
        long t0 = 1_000_000L;

        assertTrue(limiter.allowRestart(t0));
        assertTrue(limiter.allowRestart(t0 + 60_000L));
        assertTrue(limiter.allowRestart(t0 + 120_000L));

        // 4th restart inside rolling 5-minute window is blocked -> escalates to crash notification.
        assertFalse(limiter.allowRestart(t0 + 180_000L));
        assertFalse(limiter.allowRestart(t0 + SyncthingRunnable.DEFAULT_RESTART_WINDOW_MS));

        // 5 minutes + 1 ms after t0: the first restart expires, allowing one more restart.
        assertTrue(limiter.allowRestart(t0 + SyncthingRunnable.DEFAULT_RESTART_WINDOW_MS + 1L));
        // Immediately after, window again contains 3 restarts (t0+60s, t0+120s, t0+300s+1ms).
        assertFalse(limiter.allowRestart(t0 + SyncthingRunnable.DEFAULT_RESTART_WINDOW_MS + 2L));

        limiter.reset();
        assertTrue(limiter.allowRestart(t0 + SyncthingRunnable.DEFAULT_RESTART_WINDOW_MS + 2L));
    }

    @Test
    public void matchesThisPackage_acceptsAllV2CommandsAndRejectsForeignOrConflictingArgs() {
        List<String[]> ownV2Commands = Arrays.asList(
                SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.main, false),
                SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.main, true),
                SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.generate, false),
                SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.deviceid, false),
                SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.resetdatabase, false)
        );
        for (String[] argv : ownV2Commands) {
            assertEquals(HOME, SyncthingRunnable.extractHomeOptionValue(Arrays.asList(argv)));
            assertTrue(SyncthingRunnable.matchesThisPackage(BIN, Arrays.asList(argv), BIN, BIN, HOME, HOME));
        }

        // Reject different Android user profile home
        List<String> otherProfile = Arrays.asList(
                BIN, "serve", "--home", "/data/user/10/io.github.codexgw.syncthingandroid/files", "--no-browser");
        assertFalse(SyncthingRunnable.matchesThisPackage(BIN, otherProfile, BIN, BIN, HOME, HOME));

        // Reject official app binary
        String otherBin = "/data/app/~~xyz/com.nutomic.syncthingandroid-1/lib/arm64/libsyncthing.so";
        List<String> ownServe = Arrays.asList(
                SyncthingRunnable.buildCommandArgs(BIN, HOME, SyncthingRunnable.Command.main, false));
        assertFalse(SyncthingRunnable.matchesThisPackage(otherBin, ownServe, BIN, BIN, HOME, HOME));

        // Reject conflicting ownership options
        List<String> conflicting = Arrays.asList(
                BIN, "serve", "--home", "/data/user/10/other/files", "--home", HOME);
        assertNull(SyncthingRunnable.extractHomeOptionValue(conflicting));
        assertFalse(SyncthingRunnable.matchesThisPackage(BIN, conflicting, BIN, BIN, HOME, HOME));

        // Reject --home placed after "--" option terminator
        List<String> afterTerminator = Arrays.asList(BIN, "serve", "--", "--home", HOME);
        assertNull(SyncthingRunnable.extractHomeOptionValue(afterTerminator));
        assertFalse(SyncthingRunnable.matchesThisPackage(BIN, afterTerminator, BIN, BIN, HOME, HOME));
    }
}
