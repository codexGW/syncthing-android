package com.nutomic.syncthingandroid.service;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;
import android.util.Log;

import com.google.common.base.Charsets;
import com.google.common.io.Files;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.util.Util;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.LineNumberReader;
import java.io.OutputStream;
import java.security.InvalidParameterException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import javax.inject.Inject;

import eu.chainfire.libsuperuser.Shell;

/**
 * Runs the syncthing binary from command line, and prints its output to logcat.
 *
 * @see <a href="http://docs.syncthing.net/users/syncthing.html">Command Line Docs</a>
 */
public class SyncthingRunnable implements Runnable {

    private static final String TAG = "SyncthingRunnable";
    private static final String TAG_NATIVE = "SyncthingNativeCode";
    private static final int LOG_FILE_MAX_LINES = 10;
    private static final long SIGINT_WAIT_MS = 1000;
    private static final long SIGKILL_WAIT_MS = 3000;
    private static final long EXIT_POLL_STEP_MS = 100;
    private static final long ROOT_IO_TIMEOUT_MS = 5000;
    static final int DEFAULT_MAX_RESTARTS = 3;
    static final long DEFAULT_RESTART_WINDOW_MS = 300_000L;

    private static final RestartRateLimiter sMainRestartLimiter = new RestartRateLimiter();

    static RestartRateLimiter getMainRestartLimiter() {
        return sMainRestartLimiter;
    }

    interface OnMainProcessExitListener {
        void onMainProcessExit(SyncthingRunnable source, int exitCode);
    }

    private final Object mProcessLock = new Object();
    private Process mProcess;
    private boolean mStopRequested;
    private boolean mStopCleanupFailed;
    private int mLaunchGeneration;

    private final Context mContext;
    private final Command mCommandType;
    private final OnMainProcessExitListener mMainExitListener;
    private final File mSyncthingBinary;
    private String[] mCommand;
    private final File mLogFile;
    @Inject SharedPreferences mPreferences;
    private final boolean mUseRoot;
    @Inject NotificationHandler mNotificationHandler;

    public enum Command {
        deviceid,           // Output the device ID to the command line.
        generate,           // Generate keys, a config file and immediately exit.
        main,               // Run the main Syncthing application.
        resetdatabase,      // Reset Syncthing's database
    }

    enum ExitAction {
        STOP,
        RESTART,
        NO_RESTART,
        CRASH,
    }

    static final class RestartRateLimiter {
        private final int mMaxRestarts;
        private final long mWindowMs;
        private final Deque<Long> mRestartTimestamps = new ArrayDeque<>();

        RestartRateLimiter() {
            this(DEFAULT_MAX_RESTARTS, DEFAULT_RESTART_WINDOW_MS);
        }

        RestartRateLimiter(int maxRestarts, long windowMs) {
            if (maxRestarts < 0) {
                throw new IllegalArgumentException("maxRestarts must be >= 0");
            }
            if (windowMs <= 0) {
                throw new IllegalArgumentException("windowMs must be > 0");
            }
            mMaxRestarts = maxRestarts;
            mWindowMs = windowMs;
        }

        synchronized boolean allowRestart(long nowMs) {
            while (!mRestartTimestamps.isEmpty()) {
                Long oldest = mRestartTimestamps.peekFirst();
                if (oldest != null && nowMs - oldest > mWindowMs) {
                    mRestartTimestamps.removeFirst();
                } else {
                    break;
                }
            }
            if (mRestartTimestamps.size() >= mMaxRestarts) {
                return false;
            }
            mRestartTimestamps.addLast(nowMs);
            return true;
        }

        synchronized void reset() {
            mRestartTimestamps.clear();
        }
    }

    static final class VerifiedProcess {
        final String pid;
        final String exe;
        final String startTime;

        VerifiedProcess(String pid, String exe, String startTime) {
            this.pid = pid;
            this.exe = exe;
            this.startTime = startTime;
        }
    }

    static String[] buildCommandArgs(String binaryPath, String homePath, Command command, boolean resetDeltaIdxs) {
        if (command == null) {
            throw new InvalidParameterException("Unknown command option");
        }
        if (resetDeltaIdxs && command != Command.main) {
            throw new InvalidParameterException("resetDeltaIdxs is only supported for Command.main");
        }
        switch (command) {
            case deviceid:
                return new String[]{ binaryPath, "device-id", "--home", homePath };
            case generate:
                return new String[]{ binaryPath, "generate", "--home", homePath };
            case main:
                if (resetDeltaIdxs) {
                    return new String[]{
                            binaryPath, "serve", "--home", homePath, "--no-browser", "--debug-reset-delta-idxs"
                    };
                }
                return new String[]{ binaryPath, "serve", "--home", homePath, "--no-browser" };
            case resetdatabase:
                return new String[]{ binaryPath, "debug", "reset-database", "--home", homePath };
            default:
                throw new InvalidParameterException("Unknown command option");
        }
    }

    static String joinSttraceFacilities(Collection<String> facilities) {
        if (facilities == null || facilities.isEmpty()) {
            return "";
        }
        List<String> normalized = new ArrayList<>();
        for (String facility : facilities) {
            if (facility == null) {
                continue;
            }
            String trimmed = facility.trim();
            if (!trimmed.isEmpty()) {
                normalized.add(trimmed);
            }
        }
        Collections.sort(normalized);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < normalized.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(normalized.get(i));
        }
        return sb.toString();
    }

    static ExitAction classifyExitCode(int exitCode) {
        switch (exitCode) {
            case 0:
            case 137:
                return ExitAction.STOP;
            case 3:
                return ExitAction.RESTART;
            case 5:
                return ExitAction.NO_RESTART;
            case 1:
            default:
                return ExitAction.CRASH;
        }
    }

    /**
     * Constructs instance.
     *
     * @param command Which type of Syncthing command to execute.
     */
    public SyncthingRunnable(Context context, Command command) {
        this(context, command, false);
    }

    /**
     * Constructs instance with optional one-shot delta index reset for {@link Command#main}.
     *
     * @param command Which type of Syncthing command to execute.
     * @param resetDeltaIdxs If true (only valid for {@link Command#main}), pass --debug-reset-delta-idxs.
     */
    public SyncthingRunnable(Context context, Command command, boolean resetDeltaIdxs) {
        this(context, command, resetDeltaIdxs, null);
    }

    SyncthingRunnable(
            Context context,
            Command command,
            boolean resetDeltaIdxs,
            OnMainProcessExitListener mainExitListener) {
        ((SyncthingApp) context.getApplicationContext()).component().inject(this);
        mContext = context;
        mCommandType = command;
        mMainExitListener = mainExitListener;
        mSyncthingBinary = Constants.getSyncthingBinary(mContext);
        mLogFile = Constants.getLogFile(mContext);

        // Get preferences relevant to starting syncthing core.
        mUseRoot = isRootModeEnabled(mPreferences);
        mCommand = buildCommandArgs(
                mSyncthingBinary.getPath(),
                mContext.getFilesDir().toString(),
                command,
                resetDeltaIdxs);
    }

    private static boolean isRootModeEnabled(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(Constants.PREF_USE_ROOT, false)
                && Shell.SU.available();
    }

    @Override
    public void run() {
        run(false);
    }

    @SuppressLint("WakelockTimeout")
    public String run(boolean returnStdOut) {
        trimLogFile();
        int ret;
        String capturedStdOut = "";
        synchronized (mProcessLock) {
            if (mStopRequested) {
                Log.i(TAG, "Stop requested before Syncthing launch; aborting start");
                return capturedStdOut;
            }
        }
        // Make sure Syncthing is executable
        try {
            ProcessBuilder pb = new ProcessBuilder("chmod", "500", mSyncthingBinary.getPath());
            Process p = pb.start();
            p.waitFor();
        } catch (IOException|InterruptedException e) {
            Log.w(TAG, "Failed to chmod Syncthing", e);
        }
        // Loop Syncthing
        Process process = null;
        // Potential fix for #498, keep the CPU running while native binary is running
        PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wakeLock = useWakeLock()
                ? pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, mContext.getString(R.string.app_name) + ":" + TAG)
                : null;
        boolean notifyMainExit = false;
        int mainExitCode = 1;
        try {
            if (wakeLock != null)
                wakeLock.acquire();
            increaseInotifyWatches();

            synchronized (mProcessLock) {
                if (mStopRequested) {
                    Log.i(TAG, "Stop requested before Syncthing process launch; aborting");
                    return capturedStdOut;
                }
            }

            HashMap<String, String> targetEnv = buildEnvironment();
            process = setupAndLaunch(targetEnv);

            boolean stopNow;
            synchronized (mProcessLock) {
                mLaunchGeneration++;
                mProcess = process;
                stopNow = mStopRequested;
            }
            if (stopNow) {
                Log.i(TAG, "Stop requested during Syncthing launch; terminating newly launched process");
                boolean stopped = stopManagedAndOrphans(process);
                if (!stopped) {
                    synchronized (mProcessLock) {
                        mStopCleanupFailed = true;
                    }
                }
                return capturedStdOut;
            }

            Thread lInfo = null;
            Thread lWarn = null;
            if (returnStdOut) {
                BufferedReader br = null;
                try {
                    br = new BufferedReader(new InputStreamReader(process.getInputStream(), Charsets.UTF_8));
                    String line;
                    while ((line = br.readLine()) != null) {
                        Log.println(Log.INFO, TAG_NATIVE, line);
                        capturedStdOut = capturedStdOut + line + "\n";
                    }
                } catch (IOException e) {
                    Log.w(TAG, "Failed to read Syncthing's command line output", e);
                } finally {
                    if (br != null)
                        br.close();
                }
            } else {
                lInfo = log(process.getInputStream(), Log.INFO, true);
                lWarn = log(process.getErrorStream(), Log.WARN, true);
            }

            ret = process.waitFor();
            Log.i(TAG, "Syncthing exited with code " + ret);
            if (lInfo != null)
                lInfo.join();
            if (lWarn != null)
                lWarn.join();

            boolean wasStopped;
            synchronized (mProcessLock) {
                wasStopped = mStopRequested;
            }
            if (wasStopped) {
                return capturedStdOut;
            }

            if (mCommandType != Command.main) {
                if (ret != 0) {
                    Log.w(TAG, "Syncthing command " + mCommandType + " exited with code " + ret);
                }
                return capturedStdOut;
            }

            if (mMainExitListener != null) {
                notifyMainExit = true;
                mainExitCode = ret;
            } else {
                switch (classifyExitCode(ret)) {
                    case STOP:
                        // Syncthing was shut down (via API or SIGKILL), do nothing.
                        break;
                    case NO_RESTART:
                        // Syncthing exited with ExitNoRestart (5); do not restart or crash-loop.
                        Log.w(TAG, "Syncthing requested no restart (exit code " + ret + ")");
                        break;
                    case RESTART:
                        // Restart was requested via Rest API call (exit code 3).
                        if (sMainRestartLimiter.allowRestart(SystemClock.elapsedRealtime())) {
                            Log.i(TAG, "Restarting syncthing");
                            mContext.startService(new Intent(mContext, SyncthingService.class)
                                    .setAction(SyncthingService.ACTION_RESTART));
                        } else {
                            Log.e(TAG, "Syncthing restart rate limit exceeded; showing crash notification");
                            mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, true);
                        }
                        break;
                    case CRASH:
                    default:
                        Log.w(TAG, "Syncthing has crashed (exit code " + ret + ")");
                        mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, true);
                        break;
                }
            }
        } catch (IOException | InterruptedException e) {
            Log.e(TAG, "Failed to execute syncthing binary or read output", e);
            boolean wasStopped;
            synchronized (mProcessLock) {
                wasStopped = mStopRequested;
            }
            if (!wasStopped && mCommandType == Command.main) {
                if (mMainExitListener != null) {
                    notifyMainExit = true;
                    mainExitCode = 1;
                } else {
                    mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, true);
                }
            }
        } finally {
            synchronized (mProcessLock) {
                if (mProcess == process) {
                    mProcess = null;
                }
            }
            if (wakeLock != null)
                wakeLock.release();
            if (process != null)
                destroyManagedProcess(process, false);
        }
        if (notifyMainExit && mMainExitListener != null) {
            mMainExitListener.onMainProcessExit(this, mainExitCode);
        }
        return capturedStdOut;
    }

    private void putCustomEnvironmentVariables(Map<String, String> environment, SharedPreferences sp) {
        String customEnvironment = sp.getString("environment_variables", null);
        if (TextUtils.isEmpty(customEnvironment))
            return;

        for (String e : customEnvironment.split(" ")) {
            String[] e2 = e.split("=");
            environment.put(e2[0], e2[1]);
        }
    }

    /**
     * Returns true if the experimental setting for using wake locks has been enabled in settings.
     */
    private boolean useWakeLock() {
        return mPreferences.getBoolean(Constants.PREF_USE_WAKE_LOCK, false);
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    private static String shellQuote(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    static boolean isNumericPid(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesPath(String candidate, String raw, String canon) {
        if (candidate == null || candidate.isEmpty()) {
            return false;
        }
        return candidate.equals(raw) || candidate.equals(canon);
    }

    /**
     * Extracts the single unambiguous Syncthing ownership home directory passed via
     * -home, --home, -generate (or their =VALUE forms), stopping at "--".
     * Rejects missing/empty/"--" values and rejects any command line containing
     * multiple or conflicting ownership options.
     */
    static String extractHomeOptionValue(List<String> cmdlineArgs) {
        if (cmdlineArgs == null || cmdlineArgs.size() < 2) {
            return null;
        }
        String homeValue = null;
        for (int i = 1; i < cmdlineArgs.size(); i++) {
            String arg = cmdlineArgs.get(i);
            if (arg == null) {
                return null;
            }
            if ("--".equals(arg)) {
                break;
            }
            String parsed = null;
            boolean isOwnershipOption = false;
            if ("-home".equals(arg) || "--home".equals(arg)
                    || "-generate".equals(arg) || "--generate".equals(arg)
                    || "-config".equals(arg) || "--config".equals(arg)) {
                isOwnershipOption = true;
                if (i + 1 >= cmdlineArgs.size()) {
                    return null;
                }
                parsed = cmdlineArgs.get(++i);
            } else if (arg.startsWith("-home=")) {
                isOwnershipOption = true;
                parsed = arg.substring("-home=".length());
            } else if (arg.startsWith("--home=")) {
                isOwnershipOption = true;
                parsed = arg.substring("--home=".length());
            } else if (arg.startsWith("-generate=")) {
                isOwnershipOption = true;
                parsed = arg.substring("-generate=".length());
            } else if (arg.startsWith("--generate=")) {
                isOwnershipOption = true;
                parsed = arg.substring("--generate=".length());
            } else if (arg.startsWith("-config=")) {
                isOwnershipOption = true;
                parsed = arg.substring("-config=".length());
            } else if (arg.startsWith("--config=")) {
                isOwnershipOption = true;
                parsed = arg.substring("--config=".length());
            }

            if (isOwnershipOption) {
                if (parsed == null || parsed.isEmpty() || "--".equals(parsed)) {
                    return null;
                }
                if (homeValue != null) {
                    // Reject multiple/conflicting ownership options (e.g. -generate OTHER -home OURS).
                    return null;
                }
                homeValue = parsed;
            }
        }
        return homeValue;
    }

    /**
     * Verifies that a candidate process belongs strictly to BOTH this package's binary
     * executable AND this Android user profile's unambiguous Syncthing home option.
     * Skips candidates whenever either identity check is unavailable.
     */
    static boolean matchesThisPackage(
            String exe,
            List<String> cmdlineArgs,
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        if (!matchesPath(exe, targetBin, targetBinCanon)) {
            return false;
        }
        if (cmdlineArgs == null || cmdlineArgs.isEmpty()) {
            return false;
        }
        String homeOption = extractHomeOptionValue(cmdlineArgs);
        return matchesPath(homeOption, targetHome, targetHomeCanon);
    }

    /**
     * Splits raw NUL-delimited /proc/<pid>/cmdline bytes into argument tokens,
     * preserving empty arguments (e.g. "a\0\0b\0" -> ["a", "", "b"]) and exact NUL boundaries.
     */
    static List<String> parseNullDelimitedArgs(byte[] data, int offset, int length) {
        if (data == null || length <= 0 || offset < 0 || offset + length > data.length) {
            return Collections.emptyList();
        }
        List<String> args = new ArrayList<>();
        int end = offset + length;
        int start = offset;
        for (int i = offset; i < end; i++) {
            if (data[i] == 0) {
                args.add(new String(data, start, i - start, Charsets.UTF_8));
                start = i + 1;
            }
        }
        if (start < end) {
            args.add(new String(data, start, end - start, Charsets.UTF_8));
        }
        return args;
    }

    /**
     * Extracts field 22 (starttime, clock ticks since boot) from /proc/<pid>/stat,
     * anchoring after the last ')' so spaces or parentheses in comm cannot shift fields.
     */
    static String extractProcStartTime(String statContent) {
        if (statContent == null || statContent.isEmpty()) {
            return null;
        }
        int lastParen = statContent.lastIndexOf(')');
        if (lastParen < 0 || lastParen + 1 >= statContent.length()) {
            return null;
        }
        String rest = statContent.substring(lastParen + 1).trim();
        if (rest.isEmpty()) {
            return null;
        }
        String[] fields = rest.split("\\s+");
        if (fields.length <= 19 || !isNumericPid(fields[19])) {
            return null;
        }
        return fields[19];
    }

    private static byte[] readFileBytes(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int read;
            while ((read = fis.read(buf)) != -1) {
                baos.write(buf, 0, read);
            }
            return baos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static String readProcExe(String pid) {
        try {
            return Os.readlink("/proc/" + pid + "/exe");
        } catch (ErrnoException e) {
            return null;
        }
    }

    private static List<String> readProcCmdline(String pid) {
        byte[] data = readFileBytes(new File("/proc/" + pid + "/cmdline"));
        if (data == null || data.length == 0) {
            return Collections.emptyList();
        }
        return parseNullDelimitedArgs(data, 0, data.length);
    }

    private static String readProcStartTime(String pid) {
        byte[] data = readFileBytes(new File("/proc/" + pid + "/stat"));
        if (data == null || data.length == 0) {
            return null;
        }
        return extractProcStartTime(new String(data, Charsets.UTF_8));
    }

    private static Set<String> collectPsCandidatePIDs() {
        Set<String> candidates = new LinkedHashSet<>();
        Process ps = null;
        DataOutputStream psOut = null;
        BufferedReader br = null;
        try {
            ps = Runtime.getRuntime().exec("sh");
            psOut = new DataOutputStream(ps.getOutputStream());
            psOut.writeBytes("if ps -Af >/dev/null 2>&1; then ps -Af 2>/dev/null; "
                    + "elif ps -A >/dev/null 2>&1; then ps -A 2>/dev/null; "
                    + "else ps 2>/dev/null; fi\n");
            psOut.writeBytes("exit\n");
            psOut.flush();
            psOut.close();
            psOut = null;
            br = new BufferedReader(new InputStreamReader(ps.getInputStream(), Charsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains("libsyncthing")) {
                    String[] cols = line.trim().split("\\s+");
                    if (cols.length >= 2 && isNumericPid(cols[1])) {
                        candidates.add(cols[1]);
                    }
                }
            }
            ps.waitFor();
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "Failed to list candidate Syncthing processes", e);
        } finally {
            try {
                if (br != null) {
                    br.close();
                }
                if (psOut != null) {
                    psOut.close();
                }
            } catch (IOException e) {
                Log.w(TAG, "Failed to close ps stream", e);
            }
            if (ps != null) {
                ps.destroy();
            }
        }
        return candidates;
    }

    private static List<VerifiedProcess> findOwnedProcessesNonRoot(
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        List<VerifiedProcess> matches = new ArrayList<>();
        String selfPid = String.valueOf(android.os.Process.myPid());
        Set<String> candidates = new LinkedHashSet<>(collectPsCandidatePIDs());

        String[] procEntries = new File("/proc").list();
        if (procEntries != null) {
            for (String entry : procEntries) {
                if (isNumericPid(entry)) {
                    candidates.add(entry);
                }
            }
        }

        for (String pid : candidates) {
            if (!isNumericPid(pid) || pid.equals(selfPid)) {
                continue;
            }
            String exe = readProcExe(pid);
            List<String> cmdlineArgs = readProcCmdline(pid);
            String startTime = readProcStartTime(pid);
            if (startTime != null
                    && matchesThisPackage(exe, cmdlineArgs, targetBin, targetBinCanon, targetHome, targetHomeCanon)) {
                Log.v(TAG, "findOwnedProcessesNonRoot: Found owned process PID [" + pid + "]");
                matches.add(new VerifiedProcess(pid, exe, startTime));
            }
        }
        return matches;
    }

    private static boolean verifyAndSignalNonRoot(
            VerifiedProcess proc,
            int signal,
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        String currentExe = readProcExe(proc.pid);
        String currentStartTime = readProcStartTime(proc.pid);
        List<String> currentArgs = readProcCmdline(proc.pid);
        if (!proc.exe.equals(currentExe)
                || !proc.startTime.equals(currentStartTime)
                || !matchesThisPackage(currentExe, currentArgs, targetBin, targetBinCanon, targetHome, targetHomeCanon)) {
            Log.d(TAG, "Skipping signal for PID " + proc.pid + "; process exited or identity changed");
            return false;
        }
        try {
            Os.kill(Integer.parseInt(proc.pid), signal);
            Log.d(TAG, "Sent signal " + signal + " to verified Syncthing PID " + proc.pid);
            return true;
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ESRCH) {
                Log.w(TAG, "Failed to signal Syncthing PID " + proc.pid + " (errno=" + e.errno + ")");
            }
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isVerifiedProcessAliveNonRoot(VerifiedProcess proc) {
        String currentExe = readProcExe(proc.pid);
        String currentStartTime = readProcStartTime(proc.pid);
        return proc.exe.equals(currentExe) && proc.startTime.equals(currentStartTime);
    }

    /**
     * Gracefully sends verified SIGINT first (including to the managed child so API 21
     * Process.destroy() does not immediately SIGKILL it), waits for exit, then escalates
     * to SIGKILL / forced destroy and confirms zero owned processes remain.
     */
    private static boolean killProcessesNonRoot(
            Process managed,
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        List<VerifiedProcess> targets = findOwnedProcessesNonRoot(
                targetBin, targetBinCanon, targetHome, targetHomeCanon);

        for (VerifiedProcess proc : targets) {
            verifyAndSignalNonRoot(proc, OsConstants.SIGINT, targetBin, targetBinCanon, targetHome, targetHomeCanon);
        }

        // Only call Process.destroy() before the grace period on API 26+ (on API 21-25
        // Android's ProcessImpl.destroy() sends SIGKILL immediately instead of SIGTERM).
        if (managed != null && targets.isEmpty() && isProcessAlive(managed)
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            destroyManagedProcess(managed, false);
        }

        long intDeadline = SystemClock.uptimeMillis() + SIGINT_WAIT_MS;
        while (SystemClock.uptimeMillis() < intDeadline) {
            boolean anyAlive = isProcessAlive(managed);
            if (!anyAlive) {
                for (VerifiedProcess proc : targets) {
                    if (isVerifiedProcessAliveNonRoot(proc)) {
                        anyAlive = true;
                        break;
                    }
                }
            }
            if (!anyAlive) {
                break;
            }
            SystemClock.sleep(EXIT_POLL_STEP_MS);
        }

        List<VerifiedProcess> remaining = findOwnedProcessesNonRoot(
                targetBin, targetBinCanon, targetHome, targetHomeCanon);
        for (VerifiedProcess proc : remaining) {
            verifyAndSignalNonRoot(proc, OsConstants.SIGKILL, targetBin, targetBinCanon, targetHome, targetHomeCanon);
        }
        if (isProcessAlive(managed)) {
            Log.w(TAG, "killProcessesNonRoot: Managed Syncthing process still alive after grace period; force-destroying");
            destroyManagedProcess(managed, true);
        }

        long killDeadline = SystemClock.uptimeMillis() + SIGKILL_WAIT_MS;
        while (SystemClock.uptimeMillis() < killDeadline) {
            if (!isProcessAlive(managed)
                    && findOwnedProcessesNonRoot(targetBin, targetBinCanon, targetHome, targetHomeCanon).isEmpty()) {
                return true;
            }
            SystemClock.sleep(EXIT_POLL_STEP_MS);
        }

        boolean managedDead = !isProcessAlive(managed);
        List<VerifiedProcess> survivors = findOwnedProcessesNonRoot(
                targetBin, targetBinCanon, targetHome, targetHomeCanon);
        if (!managedDead || !survivors.isEmpty()) {
            Log.w(TAG, "killProcessesNonRoot: Failed to confirm daemon exit (managedDead="
                    + managedDead + ", survivors=" + survivors.size() + ")");
            return false;
        }
        return true;
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle, int fromIndex) {
        if (needle.length == 0 || haystack.length < needle.length || fromIndex > haystack.length - needle.length) {
            return -1;
        }
        outer:
        for (int i = Math.max(0, fromIndex); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /**
     * Reads from the root shell stream until endMarker is observed, enforcing a strict timeout
     * and throwing IOException if EOF occurs before the completion marker arrives.
     */
    static byte[] readUntilMarkerStrict(final InputStream in, final byte[] endMarker, long timeoutMs) throws IOException {
        final AtomicReference<byte[]> resultRef = new AtomicReference<>();
        final AtomicReference<IOException> errorRef = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int matchOffset = 0;
                while (true) {
                    int read = in.read(chunk);
                    if (read == -1) {
                        errorRef.set(new IOException("Root shell reached EOF before completion marker"));
                        return;
                    }
                    buffer.write(chunk, 0, read);
                    byte[] current = buffer.toByteArray();
                    int idx = indexOfBytes(current, endMarker, matchOffset);
                    if (idx >= 0) {
                        resultRef.set(Arrays.copyOf(current, idx));
                        return;
                    }
                    matchOffset = Math.max(0, current.length - endMarker.length);
                }
            } catch (IOException e) {
                errorRef.set(e);
            }
        }, "SyncthingRootRead");
        reader.setDaemon(true);
        reader.start();
        try {
            reader.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for root shell marker", e);
        }
        if (reader.isAlive()) {
            throw new IOException("Timed out after " + timeoutMs + "ms waiting for root shell marker");
        }
        if (errorRef.get() != null) {
            throw errorRef.get();
        }
        byte[] result = resultRef.get();
        if (result == null) {
            throw new IOException("Root shell did not produce completion marker");
        }
        return result;
    }

    /**
     * Parses raw NUL-preserving inspection output emitted by the root shell session.
     * Uses echo-framed markers (compatible with stock API 21 mksh without printf) and
     * preserves raw /proc/<pid>/cmdline bytes verbatim between CMD_BEGIN and CMD_END.
     */
    static List<VerifiedProcess> parseRootScanOutput(
            byte[] rawOutput,
            String nonce,
            String selfPid,
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        List<VerifiedProcess> matches = new ArrayList<>();
        if (rawOutput == null || rawOutput.length == 0) {
            return matches;
        }
        byte[] recStart = ("__REC_" + nonce + "_START__\n").getBytes(Charsets.UTF_8);
        byte[] exeTag = ("__REC_" + nonce + "_EXE_BEGIN__\n").getBytes(Charsets.UTF_8);
        byte[] statTag = ("__REC_" + nonce + "_STAT_BEGIN__\n").getBytes(Charsets.UTF_8);
        byte[] cmdBegin = ("__REC_" + nonce + "_CMD_BEGIN__\n").getBytes(Charsets.UTF_8);
        byte[] cmdEnd = ("\n__REC_" + nonce + "_CMD_END__\n").getBytes(Charsets.UTF_8);

        int pos = 0;
        while (true) {
            int startIdx = indexOfBytes(rawOutput, recStart, pos);
            if (startIdx < 0) {
                break;
            }
            int pidStart = startIdx + recStart.length;
            int exeIdx = indexOfBytes(rawOutput, exeTag, pidStart);
            if (exeIdx < 0) {
                break;
            }
            String pid = new String(rawOutput, pidStart, exeIdx - pidStart, Charsets.UTF_8).trim();

            int exeValStart = exeIdx + exeTag.length;
            int statIdx = indexOfBytes(rawOutput, statTag, exeValStart);
            if (statIdx < 0) {
                break;
            }
            String exe = new String(rawOutput, exeValStart, statIdx - exeValStart, Charsets.UTF_8).trim();

            int statValStart = statIdx + statTag.length;
            int cmdBeginIdx = indexOfBytes(rawOutput, cmdBegin, statValStart);
            if (cmdBeginIdx < 0) {
                break;
            }
            String statLine = new String(rawOutput, statValStart, cmdBeginIdx - statValStart, Charsets.UTF_8).trim();

            int cmdValStart = cmdBeginIdx + cmdBegin.length;
            int cmdEndIdx = indexOfBytes(rawOutput, cmdEnd, cmdValStart);
            if (cmdEndIdx < 0) {
                break;
            }
            List<String> cmdlineArgs = parseNullDelimitedArgs(rawOutput, cmdValStart, cmdEndIdx - cmdValStart);
            String startTime = extractProcStartTime(statLine);

            if (isNumericPid(pid)
                    && !pid.equals(selfPid)
                    && startTime != null
                    && matchesThisPackage(exe, cmdlineArgs, targetBin, targetBinCanon, targetHome, targetHomeCanon)) {
                matches.add(new VerifiedProcess(pid, exe, startTime));
            }
            pos = cmdEndIdx + cmdEnd.length;
        }
        return matches;
    }

    private static List<VerifiedProcess> scanOwnedProcessesInSu(
            OutputStream suOut,
            InputStream suIn,
            String nonce,
            String selfPid,
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) throws IOException {
        // Uses only stock Android API 21+ shell builtins/utilities (echo, readlink, cat — no printf, tr, awk, or grep).
        String scanDone = "__SCAN_DONE_" + nonce + "__\n";
        String script = ""
                + "inspect_pid() {\n"
                + "  p=\"$1\"\n"
                + "  case \"$p\" in ''|*[!0-9]*) return ;; esac\n"
                + "  [ \"$p\" = \"$$\" ] && return\n"
                + "  [ -d \"/proc/$p\" ] || return\n"
                + "  exe=$(readlink \"/proc/$p/exe\" 2>/dev/null || true)\n"
                + "  [ -n \"$exe\" ] || return\n"
                + "  stat=$(cat \"/proc/$p/stat\" 2>/dev/null || true)\n"
                + "  [ -n \"$stat\" ] || return\n"
                + "  echo '__REC_" + nonce + "_START__'\n"
                + "  echo \"$p\"\n"
                + "  echo '__REC_" + nonce + "_EXE_BEGIN__'\n"
                + "  readlink \"/proc/$p/exe\" 2>/dev/null || true\n"
                + "  echo '__REC_" + nonce + "_STAT_BEGIN__'\n"
                + "  cat \"/proc/$p/stat\" 2>/dev/null || true\n"
                + "  echo ''\n"
                + "  echo '__REC_" + nonce + "_CMD_BEGIN__'\n"
                + "  cat \"/proc/$p/cmdline\" 2>/dev/null || true\n"
                + "  echo ''\n"
                + "  echo '__REC_" + nonce + "_CMD_END__'\n"
                + "}\n"
                + "seen=\" \"\n"
                + "for d in /proc/[0-9]*; do\n"
                + "  [ -d \"$d\" ] || continue\n"
                + "  p=${d#/proc/}\n"
                + "  case \"$p\" in ''|*[!0-9]*) continue ;; esac\n"
                + "  exe=$(readlink \"$d/exe\" 2>/dev/null || true)\n"
                + "  case \"$exe\" in\n"
                + "    *" + Constants.FILENAME_SYNCTHING_BINARY + "*)\n"
                + "      case \"$seen\" in *\" $p \"*) continue ;; esac\n"
                + "      seen=\"$seen$p \"\n"
                + "      inspect_pid \"$p\"\n"
                + "      ;;\n"
                + "  esac\n"
                + "done\n"
                + "echo '__SCAN_DONE_" + nonce + "__'\n";
        suOut.write(script.getBytes(Charsets.UTF_8));
        suOut.flush();
        byte[] raw = readUntilMarkerStrict(suIn, scanDone.getBytes(Charsets.UTF_8), ROOT_IO_TIMEOUT_MS);
        return parseRootScanOutput(
                raw, nonce, selfPid, targetBin, targetBinCanon, targetHome, targetHomeCanon);
    }

    private static void signalVerifiedProcessesInSu(
            OutputStream suOut,
            InputStream suIn,
            String nonce,
            List<VerifiedProcess> targets,
            String signalFlag) throws IOException {
        // Re-verify BOTH /proc/$p/exe AND /proc/$p/stat starttime (field 22) inside the same
        // root shell immediately before sending the signal, using stock API 21+ utilities only.
        String sigDone = "__SIG_DONE_" + nonce + "__\n";
        StringBuilder script = new StringBuilder();
        script.append("verify_and_signal() {\n")
                .append("  p=\"$1\"; expected_exe=\"$2\"; expected_st=\"$3\"\n")
                .append("  cur_exe=$(readlink \"/proc/$p/exe\" 2>/dev/null || true)\n")
                .append("  [ \"$cur_exe\" = \"$expected_exe\" ] || return\n")
                .append("  cur_stat=$(cat \"/proc/$p/stat\" 2>/dev/null || true)\n")
                .append("  case \"$cur_stat\" in *') '*) ;; *) return ;; esac\n")
                .append("  cur_rest=${cur_stat##*') '}\n")
                .append("  set -f\n")
                .append("  set -- $cur_rest\n")
                .append("  set +f\n")
                .append("  shift 19 2>/dev/null || return\n")
                .append("  [ \"${1:-}\" = \"$expected_st\" ] || return\n")
                .append("  kill ").append(signalFlag).append(" \"$p\" 2>/dev/null || true\n")
                .append("}\n");
        for (VerifiedProcess proc : targets) {
            if (!isNumericPid(proc.pid) || !isNumericPid(proc.startTime)) {
                continue;
            }
            script.append("verify_and_signal ")
                    .append(shellQuote(proc.pid)).append(' ')
                    .append(shellQuote(proc.exe)).append(' ')
                    .append(shellQuote(proc.startTime)).append('\n');
        }
        script.append("echo '__SIG_DONE_").append(nonce).append("__'\n");
        suOut.write(script.toString().getBytes(Charsets.UTF_8));
        suOut.flush();
        readUntilMarkerStrict(suIn, sigDone.getBytes(Charsets.UTF_8), ROOT_IO_TIMEOUT_MS);
    }

    /**
     * Runs orphan discovery, NUL-safe identity verification, in-session re-verified signalling,
     * and post-kill exit confirmation inside a single persistent root shell session.
     * Returns true only when zero verified owned processes are confirmed running.
     */
    private static boolean killOrphanProcessesAsRoot(
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        String selfPid = String.valueOf(android.os.Process.myPid());
        Process su = null;
        OutputStream suOut = null;
        InputStream suIn = null;
        try {
            su = new ProcessBuilder("su").start();
            suOut = su.getOutputStream();
            suIn = su.getInputStream();

            String scan1Nonce = UUID.randomUUID().toString().replace("-", "");
            List<VerifiedProcess> targets = scanOwnedProcessesInSu(
                    suOut, suIn, scan1Nonce, selfPid,
                    targetBin, targetBinCanon, targetHome, targetHomeCanon);
            if (targets.isEmpty()) {
                Log.d(TAG, "killOrphanProcessesAsRoot: Found no running instances of " + Constants.FILENAME_SYNCTHING_BINARY);
                return true;
            }

            String sigIntNonce = UUID.randomUUID().toString().replace("-", "");
            signalVerifiedProcessesInSu(suOut, suIn, sigIntNonce, targets, "-INT");

            long intDeadline = SystemClock.uptimeMillis() + SIGINT_WAIT_MS;
            List<VerifiedProcess> remaining = targets;
            while (SystemClock.uptimeMillis() < intDeadline) {
                SystemClock.sleep(EXIT_POLL_STEP_MS);
                String pollNonce = UUID.randomUUID().toString().replace("-", "");
                remaining = scanOwnedProcessesInSu(
                        suOut, suIn, pollNonce, selfPid,
                        targetBin, targetBinCanon, targetHome, targetHomeCanon);
                if (remaining.isEmpty()) {
                    return true;
                }
            }

            if (!remaining.isEmpty()) {
                String sigKillNonce = UUID.randomUUID().toString().replace("-", "");
                signalVerifiedProcessesInSu(suOut, suIn, sigKillNonce, remaining, "-KILL");

                long killDeadline = SystemClock.uptimeMillis() + SIGKILL_WAIT_MS;
                while (SystemClock.uptimeMillis() < killDeadline) {
                    SystemClock.sleep(EXIT_POLL_STEP_MS);
                    String pollNonce = UUID.randomUUID().toString().replace("-", "");
                    remaining = scanOwnedProcessesInSu(
                            suOut, suIn, pollNonce, selfPid,
                            targetBin, targetBinCanon, targetHome, targetHomeCanon);
                    if (remaining.isEmpty()) {
                        return true;
                    }
                }
                Log.w(TAG, "killOrphanProcessesAsRoot: " + remaining.size() + " owned process(es) still running after SIGKILL");
                return false;
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Failed to verify/signal Syncthing processes via root", e);
            return false;
        } finally {
            if (suOut != null) {
                try {
                    suOut.write("exit\n".getBytes(Charsets.UTF_8));
                    suOut.flush();
                    suOut.close();
                } catch (IOException e) {
                    Log.w(TAG, "Failed to close su output stream", e);
                }
            }
            if (suIn != null) {
                try {
                    suIn.close();
                } catch (IOException e) {
                    Log.w(TAG, "Failed to close su input stream", e);
                }
            }
            if (su != null) {
                su.destroy();
            }
        }
    }

    /**
     * Finds and terminates any verified orphan Syncthing daemon owned by this package and
     * Android user profile. Safe to call even when no {@link SyncthingRunnable} instance exists.
     *
     * @return true only when zero verified owned processes are confirmed running.
     */
    public static boolean killOrphanSyncthing(Context context, SharedPreferences preferences) {
        boolean rootConfigured = preferences != null
                && preferences.getBoolean(Constants.PREF_USE_ROOT, false);
        if (rootConfigured) {
            if (!Shell.SU.available()) {
                Log.e(TAG, "Root mode is enabled in preferences but su is unavailable; cannot confirm root orphan cleanup");
                return false;
            }
            return killOrphanSyncthing(context, true);
        }
        return killOrphanSyncthing(context, false);
    }

    private static boolean killOrphanSyncthing(Context context, boolean useRoot) {
        File syncthingBinary = Constants.getSyncthingBinary(context);
        File filesDir = context.getFilesDir();
        String targetBin = syncthingBinary.getPath();
        String targetBinCanon = canonicalPath(syncthingBinary);
        String targetHome = filesDir.getAbsolutePath();
        String targetHomeCanon = canonicalPath(filesDir);

        if (useRoot) {
            return killOrphanProcessesAsRoot(targetBin, targetBinCanon, targetHome, targetHomeCanon);
        } else {
            return killProcessesNonRoot(null, targetBin, targetBinCanon, targetHome, targetHomeCanon);
        }
    }

    /**
     * Root-only: Temporarily increase "fs.inotify.max_user_watches"
     * as Android has a default limit of 8192 watches.
     * Manually run "sysctl fs.inotify" in a root shell terminal to check current limit.
     */
    private void increaseInotifyWatches() {
        if (!mUseRoot || !Shell.SU.available()) {
            Log.i(TAG, "increaseInotifyWatches: Root is not available. Cannot increase inotify limit.");
            return;
        }
        int exitCode = Util.runShellCommand("sysctl -n -w fs.inotify.max_user_watches=131072\n", true);
        Log.i(TAG, "increaseInotifyWatches: sysctl returned " + Integer.toString(exitCode));
    }

    public interface OnSyncthingKilled {
        void onKilled();
    }

    private static boolean isProcessAlive(Process process) {
        if (process == null) {
            return false;
        }
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static void destroyManagedProcess(Process process, boolean force) {
        if (process == null) {
            return;
        }
        if (force && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.destroyForcibly();
        } else {
            process.destroy();
        }
    }

    private static boolean waitForProcessExit(Process process, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (isProcessAlive(process) && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(EXIT_POLL_STEP_MS);
        }
        return !isProcessAlive(process);
    }

    private boolean stopManagedAndOrphans(Process managed) {
        File filesDir = mContext.getFilesDir();
        String targetBin = mSyncthingBinary.getPath();
        String targetBinCanon = canonicalPath(mSyncthingBinary);
        String targetHome = filesDir.getAbsolutePath();
        String targetHomeCanon = canonicalPath(filesDir);

        boolean rootRequired = mUseRoot
                || (mPreferences != null && mPreferences.getBoolean(Constants.PREF_USE_ROOT, false));
        if (!rootRequired) {
            return killProcessesNonRoot(managed, targetBin, targetBinCanon, targetHome, targetHomeCanon);
        }

        if (!Shell.SU.available()) {
            Log.e(TAG, "Root mode is required for shutdown cleanup but su is unavailable");
            if (!mUseRoot) {
                // Preserve graceful SIGINT shutdown for this instance's non-root managed daemon,
                // while still returning false because root orphan cleanup remains unverified.
                killProcessesNonRoot(managed, targetBin, targetBinCanon, targetHome, targetHomeCanon);
            } else if (managed != null && isProcessAlive(managed)) {
                destroyManagedProcess(managed, true);
            }
            return false;
        }

        // In root mode, su may fork or exec; terminate verified root daemon first, then ensure
        // the su client handle itself has exited.
        boolean orphansCleared = killOrphanProcessesAsRoot(
                targetBin, targetBinCanon, targetHome, targetHomeCanon);
        if (managed != null && isProcessAlive(managed)) {
            destroyManagedProcess(managed, false);
            if (!waitForProcessExit(managed, SIGINT_WAIT_MS)) {
                destroyManagedProcess(managed, true);
                waitForProcessExit(managed, SIGKILL_WAIT_MS);
            }
        }
        return orphansCleared && !isProcessAlive(managed);
    }

    /**
     * Returns true only when a stop was requested, no launch-thread cleanup failure occurred,
     * and no managed process remains alive.
     */
    public boolean isStopConfirmed() {
        synchronized (mProcessLock) {
            return mStopRequested && !mStopCleanupFailed && !isProcessAlive(mProcess);
        }
    }

    /**
     * Stops this instance's managed Syncthing process (or records a pending stop if launch
     * is still in progress) and confirms any verified orphan owned by this package/profile
     * has exited before returning.
     *
     * @return true only when managed process exit and zero owned processes are confirmed.
     */
    public boolean killSyncthing() {
        Process managed;
        int launchGenBefore;
        synchronized (mProcessLock) {
            mStopRequested = true;
            managed = mProcess;
            launchGenBefore = mLaunchGeneration;
        }

        boolean stopped = stopManagedAndOrphans(managed);

        Process currentManaged;
        synchronized (mProcessLock) {
            currentManaged = mProcess;
        }
        if (currentManaged != null && currentManaged != managed) {
            stopped = stopManagedAndOrphans(currentManaged) && stopped;
        }
        synchronized (mProcessLock) {
            if (!stopped) {
                mStopCleanupFailed = true;
            } else if (mLaunchGeneration == launchGenBefore && !isProcessAlive(mProcess)) {
                mStopCleanupFailed = false;
            }
        }
        return stopped;
    }

    /**
     * Logs the outputs of a stream to logcat and mNativeLog.
     *
     * @param is The stream to log.
     * @param priority The priority level.
     * @param saveLog True if the log should be stored to {@link #mLogFile}.
     */
    private Thread log(final InputStream is, final int priority, final boolean saveLog) {
        Thread t = new Thread(() -> {
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(is, Charsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) {
                    Log.println(priority, TAG_NATIVE, line);

                    if (saveLog) {
                        Files.append(line + "\n", mLogFile, Charsets.UTF_8);
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "Failed to read Syncthing's command line output", e);
            }
            if (br != null) {
                try {
                    br.close();
                } catch (IOException e) {
                    Log.w(TAG, "log: Failed to close bufferedReader", e);
                }
            }
        });
        t.start();
        return t;
    }

    /**
     * Only keep last {@link #LOG_FILE_MAX_LINES} lines in log file, to avoid bloat.
     */
    private void trimLogFile() {
        if (!mLogFile.exists())
            return;

        try {
            LineNumberReader lnr = new LineNumberReader(new FileReader(mLogFile));
            lnr.skip(Long.MAX_VALUE);

            int lineCount = lnr.getLineNumber();
            lnr.close();

            File tempFile = new File(mContext.getExternalFilesDir(null), "syncthing.log.tmp");

            BufferedReader reader = new BufferedReader(new FileReader(mLogFile));
            BufferedWriter writer = new BufferedWriter(new FileWriter(tempFile));

            String currentLine;
            int startFrom = lineCount - LOG_FILE_MAX_LINES;
            for (int i = 0; (currentLine = reader.readLine()) != null; i++) {
                if (i > startFrom) {
                    writer.write(currentLine + "\n");
                }
            }
            writer.close();
            reader.close();
            tempFile.renameTo(mLogFile);
        } catch (IOException e) {
            Log.w(TAG, "Failed to trim log file", e);
        }
    }

    private HashMap<String, String> buildEnvironment() {
        HashMap<String, String> targetEnv = new HashMap<>();
        // Set home directory to data folder for web GUI folder picker.
        targetEnv.put("HOME", Environment.getExternalStorageDirectory().getAbsolutePath());
        targetEnv.put("STTRACE", joinSttraceFacilities(
                        mPreferences.getStringSet(Constants.PREF_DEBUG_FACILITIES_ENABLED, new HashSet<>())));
        File externalFilesDir = mContext.getExternalFilesDir(null);
        if (externalFilesDir != null)
            targetEnv.put("STGUIASSETS", externalFilesDir.getAbsolutePath() + "/gui");
        targetEnv.put("STMONITORED", "1");
        targetEnv.put("STNOUPGRADE", "1");
        if (mPreferences.getBoolean(Constants.PREF_USE_TOR, false)) {
            targetEnv.put("all_proxy", "socks5://localhost:9050");
            targetEnv.put("ALL_PROXY_NO_FALLBACK", "1");
        } else {
            String socksProxyAddress = mPreferences.getString(Constants.PREF_SOCKS_PROXY_ADDRESS, "");
            if (!socksProxyAddress.equals("")) {
                targetEnv.put("all_proxy", socksProxyAddress);
            }

            String httpProxyAddress = mPreferences.getString(Constants.PREF_HTTP_PROXY_ADDRESS, "");
            if (!httpProxyAddress.equals("")) {
                targetEnv.put("http_proxy", httpProxyAddress);
                targetEnv.put("https_proxy", httpProxyAddress);
            }
        }
        putCustomEnvironmentVariables(targetEnv, mPreferences);
        return targetEnv;
    }

    private Process setupAndLaunch(HashMap<String, String> env) throws IOException {
        if (mUseRoot) {
            ProcessBuilder pb = new ProcessBuilder("su");
            Process process = pb.start();
            // The su binary prohibits the inheritance of environment variables.
            // Even with --preserve-environment the environment gets messed up.
            // We therefore start a root shell, and set all the environment variables manually.
            DataOutputStream suOut = new DataOutputStream(process.getOutputStream());
            for (Map.Entry<String, String> entry : env.entrySet()) {
                String exportLine = "export " + entry.getKey() + "=" + shellQuote(entry.getValue()) + "\n";
                suOut.write(exportLine.getBytes(Charsets.UTF_8));
            }
            // Apply best-effort low I/O priority to the current shell PID immediately before exec,
            // preferring Toybox iorenice with legacy toolbox ionice fallback (no post-launch PID scan).
            suOut.write(("if command -v iorenice >/dev/null 2>&1; then iorenice \"$$\" be 7 >/dev/null 2>&1 || true; "
                    + "elif [ -x /system/bin/ionice ]; then /system/bin/ionice \"$$\" be 7 >/dev/null 2>&1 || true; fi\n")
                    .getBytes(Charsets.UTF_8));
            suOut.flush();
            // Exec will replace the su process image by Syncthing as execlp in C does.
            // Without using exec, the process will drop to the root shell as soon as Syncthing terminates like a normal shell does.
            // If we did not use exec, we would wait infinitely for the process to terminate (ret = process.waitFor(); in run()).
            // With exec the whole process terminates when Syncthing exits.
            StringBuilder execCmd = new StringBuilder("exec");
            for (String arg : mCommand) {
                execCmd.append(' ').append(shellQuote(arg));
            }
            execCmd.append('\n');
            suOut.write(execCmd.toString().getBytes(Charsets.UTF_8));
            // suOut.flush has to be called to fix issue - #1005 Endless loader after enabling "Superuser mode"
            suOut.flush();
            return process;
        } else {
            ProcessBuilder pb = new ProcessBuilder(mCommand);
            pb.environment().putAll(env);
            return pb.start();
        }
    }
}
