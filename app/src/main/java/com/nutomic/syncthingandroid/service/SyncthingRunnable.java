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
import android.text.TextUtils;
import android.util.Log;

import com.google.common.base.Charsets;
import com.google.common.io.Files;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.service.Constants;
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
import java.security.InvalidParameterException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final String TAG_NICE = "SyncthingRunnableIoNice";
    private static final int LOG_FILE_MAX_LINES = 10;

    private static final AtomicReference<Process> mSyncthing = new AtomicReference<>();
    private final Context mContext;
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
        resetdeltas,        // Reset Syncthing's delta indexes
    }

    /**
     * Constructs instance.
     *
     * @param command Which type of Syncthing command to execute.
     */
    public SyncthingRunnable(Context context, Command command) {
        ((SyncthingApp) context.getApplicationContext()).component().inject(this);
        mContext = context;
        mSyncthingBinary = Constants.getSyncthingBinary(mContext);
        mLogFile = Constants.getLogFile(mContext);

        // Get preferences relevant to starting syncthing core.
        mUseRoot = mPreferences.getBoolean(Constants.PREF_USE_ROOT, false) && Shell.SU.available();
        switch (command) {
            case deviceid:
                mCommand = new String[]{ mSyncthingBinary.getPath(), "-home", mContext.getFilesDir().toString(), "--device-id" };
                break;
            case generate:
                mCommand = new String[]{ mSyncthingBinary.getPath(), "-generate", mContext.getFilesDir().toString(), "-logflags=0" };
                break;
            case main:
                mCommand = new String[]{ mSyncthingBinary.getPath(), "-home", mContext.getFilesDir().toString(), "-no-browser", "-logflags=0" };
                break;
            case resetdatabase:
                mCommand = new String[]{ mSyncthingBinary.getPath(), "-home", mContext.getFilesDir().toString(), "-reset-database", "-logflags=0" };
                break;
            case resetdeltas:
                mCommand = new String[]{ mSyncthingBinary.getPath(), "-home", mContext.getFilesDir().toString(), "-reset-deltas", "-logflags=0" };
                break;
            default:
                throw new InvalidParameterException("Unknown command option");
        }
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
                ? pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,  mContext.getString(R.string.app_name) + ":" + TAG)
                : null;
        try {
            if (wakeLock != null)
                wakeLock.acquire();
            increaseInotifyWatches();

            HashMap<String, String> targetEnv = buildEnvironment();
            process = setupAndLaunch(targetEnv);

            mSyncthing.set(process);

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

            niceSyncthing();

            ret = process.waitFor();
            Log.i(TAG, "Syncthing exited with code " + ret);
            mSyncthing.set(null);
            if (lInfo != null)
                lInfo.join();
            if (lWarn != null)
                lWarn.join();

            switch (ret) {
                case 0:
                case 137:
                    // Syncthing was shut down (via API or SIGKILL), do nothing.
                    break;
                case 1:
                    Log.w(TAG, "Another Syncthing instance is already running, requesting restart via SyncthingService intent");
                    //fallthrough
                case 3:
                    // Restart was requested via Rest API call.
                    Log.i(TAG, "Restarting syncthing");
                    mContext.startService(new Intent(mContext, SyncthingService.class)
                            .setAction(SyncthingService.ACTION_RESTART));
                    break;
                default:
                    Log.w(TAG, "Syncthing has crashed (exit code " + ret + ")");
                    mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, false);
            }
        } catch (IOException | InterruptedException e) {
            Log.e(TAG, "Failed to execute syncthing binary or read output", e);
        } finally {
            if (wakeLock != null)
                wakeLock.release();
            if (process != null)
                process.destroy();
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

    private static boolean isNumericPid(String value) {
        if (TextUtils.isEmpty(value)) {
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
        if (TextUtils.isEmpty(candidate)) {
            return false;
        }
        return candidate.equals(raw) || candidate.equals(canon);
    }

    private static boolean matchesHomeArg(String arg, String targetHome, String targetHomeCanon) {
        if (matchesPath(arg, targetHome, targetHomeCanon)) {
            return true;
        }
        final String[] prefixes = new String[]{"-home=", "--home=", "-generate="};
        for (String prefix : prefixes) {
            if (arg.startsWith(prefix)
                    && matchesPath(arg.substring(prefix.length()), targetHome, targetHomeCanon)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Verifies that a candidate process belongs strictly to this package and Android user's
     * data directory, using exact path matching rather than basename or substring matching.
     */
    private static boolean matchesThisPackage(
            String exe,
            List<String> cmdlineArgs,
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        boolean binMatches = matchesPath(exe, targetBin, targetBinCanon);
        if (cmdlineArgs != null && !cmdlineArgs.isEmpty()) {
            String argv0 = cmdlineArgs.get(0);
            if (matchesPath(argv0, targetBin, targetBinCanon)) {
                binMatches = true;
            }
            boolean argv0IsSyncthingBinary = argv0.equals(Constants.FILENAME_SYNCTHING_BINARY)
                    || argv0.endsWith("/" + Constants.FILENAME_SYNCTHING_BINARY);
            boolean homeMatches = false;
            for (String arg : cmdlineArgs) {
                if (matchesHomeArg(arg, targetHome, targetHomeCanon)) {
                    homeMatches = true;
                    break;
                }
            }
            return homeMatches && (binMatches || argv0IsSyncthingBinary);
        }
        return binMatches;
    }

    private static String readProcExe(String pid) {
        try {
            return Os.readlink("/proc/" + pid + "/exe");
        } catch (ErrnoException e) {
            return null;
        }
    }

    private static List<String> readProcCmdline(String pid) {
        File cmdlineFile = new File("/proc/" + pid + "/cmdline");
        try (FileInputStream fis = new FileInputStream(cmdlineFile);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int read;
            while ((read = fis.read(buf)) != -1) {
                baos.write(buf, 0, read);
            }
            byte[] data = baos.toByteArray();
            if (data.length == 0) {
                return Collections.emptyList();
            }
            List<String> args = new ArrayList<>();
            int start = 0;
            for (int i = 0; i < data.length; i++) {
                if (data[i] == 0) {
                    if (i > start) {
                        args.add(new String(data, start, i - start, Charsets.UTF_8));
                    }
                    start = i + 1;
                }
            }
            if (start < data.length) {
                args.add(new String(data, start, data.length - start, Charsets.UTF_8));
            }
            return args;
        } catch (IOException e) {
            return Collections.emptyList();
        }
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

    private List<String> getSyncthingPIDsAsRoot(
            String targetBin,
            String targetBinCanon,
            String targetHome,
            String targetHomeCanon) {
        List<String> syncthingPIDs = new ArrayList<>();
        String selfPid = String.valueOf(android.os.Process.myPid());
        Process su = null;
        DataOutputStream suOut = null;
        BufferedReader br = null;
        try {
            su = Runtime.getRuntime().exec("su");
            suOut = new DataOutputStream(su.getOutputStream());
            String script = ""
                    + "inspect_pid() {\n"
                    + "  p=\"$1\"\n"
                    + "  case \"$p\" in ''|*[!0-9]*) return ;; esac\n"
                    + "  [ \"$p\" = \"$$\" ] && return\n"
                    + "  [ -d \"/proc/$p\" ] || return\n"
                    + "  printf 'PID:%s\\n' \"$p\"\n"
                    + "  exe=$(readlink \"/proc/$p/exe\" 2>/dev/null || true)\n"
                    + "  printf 'EXE:%s\\n' \"$exe\"\n"
                    + "  if [ -r \"/proc/$p/cmdline\" ]; then\n"
                    + "    tr '\\0' '\\n' < \"/proc/$p/cmdline\" 2>/dev/null | while IFS= read -r arg || [ -n \"$arg\" ]; do\n"
                    + "      printf 'ARG:%s\\n' \"$arg\"\n"
                    + "    done\n"
                    + "  fi\n"
                    + "  printf 'END:%s\\n' \"$p\"\n"
                    + "}\n"
                    + "candidates=$(\n"
                    + "  (\n"
                    + "    if ps -Af >/dev/null 2>&1; then ps -Af 2>/dev/null; "
                    + "elif ps -A >/dev/null 2>&1; then ps -A 2>/dev/null; "
                    + "else ps 2>/dev/null; fi\n"
                    + "  ) | (\n"
                    + "    set -f\n"
                    + "    while IFS= read -r line; do\n"
                    + "      case \"$line\" in\n"
                    + "        *libsyncthing*)\n"
                    + "          set -- $line\n"
                    + "          case \"$2\" in ''|*[!0-9]*) ;; *) printf '%s\\n' \"$2\" ;; esac\n"
                    + "          ;;\n"
                    + "      esac\n"
                    + "    done\n"
                    + "  )\n"
                    + "  for d in /proc/[0-9]*; do\n"
                    + "    [ -d \"$d\" ] || continue\n"
                    + "    p=${d#/proc/}\n"
                    + "    case \"$p\" in ''|*[!0-9]*) continue ;; esac\n"
                    + "    if [ -r \"$d/comm\" ]; then\n"
                    + "      IFS= read -r comm < \"$d/comm\" 2>/dev/null || comm=\"\"\n"
                    + "      case \"$comm\" in *libsyncthing*) printf '%s\\n' \"$p\" ;; esac\n"
                    + "    fi\n"
                    + "  done\n"
                    + ")\n"
                    + "seen=\" \"\n"
                    + "for p in $candidates; do\n"
                    + "  case \"$seen\" in *\" $p \"*) continue ;; esac\n"
                    + "  seen=\"$seen$p \"\n"
                    + "  inspect_pid \"$p\"\n"
                    + "done\n"
                    + "exit\n";
            suOut.writeBytes(script);
            suOut.flush();
            suOut.close();
            suOut = null;

            br = new BufferedReader(new InputStreamReader(su.getInputStream(), Charsets.UTF_8));
            String currentPid = null;
            String currentExe = null;
            List<String> currentArgs = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("PID:")) {
                    currentPid = line.substring(4);
                    currentExe = null;
                    currentArgs = new ArrayList<>();
                } else if (line.startsWith("EXE:") && currentPid != null) {
                    currentExe = line.substring(4);
                } else if (line.startsWith("ARG:") && currentPid != null) {
                    currentArgs.add(line.substring(4));
                } else if (line.startsWith("END:") && currentPid != null) {
                    if (isNumericPid(currentPid)
                            && !currentPid.equals(selfPid)
                            && matchesThisPackage(
                                    currentExe, currentArgs,
                                    targetBin, targetBinCanon,
                                    targetHome, targetHomeCanon)) {
                        Log.v(TAG, "getSyncthingPIDs: Found owned process PID [" + currentPid + "]");
                        syncthingPIDs.add(currentPid);
                    }
                    currentPid = null;
                    currentExe = null;
                    currentArgs = new ArrayList<>();
                }
            }
            su.waitFor();
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "Failed to list Syncthing processes via root", e);
        } finally {
            try {
                if (br != null) {
                    br.close();
                }
                if (suOut != null) {
                    suOut.close();
                }
            } catch (IOException e) {
                Log.w(TAG, "Failed to close su stream", e);
            }
            if (su != null) {
                su.destroy();
            }
        }
        return syncthingPIDs;
    }

    /**
     * Look for running libsyncthing.so processes owned by this package and return an array
     * containing the verified PIDs of found instances.
     */
    private List<String> getSyncthingPIDs() {
        String targetBin = mSyncthingBinary.getPath();
        String targetBinCanon = canonicalPath(mSyncthingBinary);
        File filesDir = mContext.getFilesDir();
        String targetHome = filesDir.getAbsolutePath();
        String targetHomeCanon = canonicalPath(filesDir);

        if (mUseRoot) {
            return getSyncthingPIDsAsRoot(targetBin, targetBinCanon, targetHome, targetHomeCanon);
        }

        List<String> syncthingPIDs = new ArrayList<>();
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
            if (matchesThisPackage(exe, cmdlineArgs, targetBin, targetBinCanon, targetHome, targetHomeCanon)) {
                Log.v(TAG, "getSyncthingPIDs: Found owned process PID [" + pid + "]");
                syncthingPIDs.add(pid);
            }
        }
        return syncthingPIDs;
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

    /**
     * Look for a running libsyncthing.so process and nice its IO.
     */
    private void niceSyncthing() {
        if (!mUseRoot || !Shell.SU.available()) {
            Log.i(TAG_NICE, "Root is not available. Cannot nice syncthing.");
            return;
        }

        List<String> syncthingPIDs = getSyncthingPIDs();
        if (syncthingPIDs.isEmpty()) {
            Log.i(TAG_NICE, "Found no running instances of " + Constants.FILENAME_SYNCTHING_BINARY);
            return;
        }

        // Ionice all running syncthing processes owned by this package.
        for (String syncthingPID : syncthingPIDs) {
            if (!isNumericPid(syncthingPID)) {
                continue;
            }
            // Set best-effort, low priority using ionice.
            int exitCode = Util.runShellCommand("/system/bin/ionice " + syncthingPID + " be 7\n", true);
            Log.i(TAG_NICE, "ionice returned " + Integer.toString(exitCode) +
                " on " + Constants.FILENAME_SYNCTHING_BINARY);
        }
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

    /**
     * Look for running libsyncthing.so processes owned by this package and kill them.
     * Try a SIGINT first, then try again with SIGKILL.
     */
    public void killSyncthing() {
        Process managed = mSyncthing.get();
        for (int i = 0; i < 2; i++) {
            List<String> syncthingPIDs = getSyncthingPIDs();
            if (syncthingPIDs.isEmpty()) {
                if (isProcessAlive(managed)) {
                    if (i > 0) {
                        SystemClock.sleep(3000);
                        if (isProcessAlive(managed)) {
                            Log.d(TAG, "killSyncthing: Force-destroying managed Syncthing process");
                            destroyManagedProcess(managed, true);
                        }
                    } else {
                        Log.d(TAG, "killSyncthing: Destroying managed Syncthing process");
                        destroyManagedProcess(managed, false);
                        SystemClock.sleep(1000);
                        continue;
                    }
                } else {
                    Log.d(TAG, "killSyncthing: Found no more running instances of " + Constants.FILENAME_SYNCTHING_BINARY);
                }
                break;
            }

            if (i > 0) {
                // Force termination of remaining processes by sending SIGKILL.
                SystemClock.sleep(3000);
                syncthingPIDs = getSyncthingPIDs();
                if (syncthingPIDs.isEmpty()) {
                    break;
                }
            }

            for (String syncthingPID : syncthingPIDs) {
                if (!isNumericPid(syncthingPID)) {
                    continue;
                }
                int exitCode;
                if (i > 0) {
                    exitCode = Util.runShellCommand("kill -SIGKILL " + syncthingPID + "\n", mUseRoot);
                } else {
                    exitCode = Util.runShellCommand("kill -SIGINT " + syncthingPID + "\n", mUseRoot);
                }
                if (exitCode == 0) {
                    Log.d(TAG, "Killed Syncthing process " + syncthingPID);
                } else {
                    Log.w(TAG, "Failed to kill Syncthing process " + syncthingPID +
                        " exit code " + Integer.toString(exitCode));
                }
            }
            if (i == 0) {
                SystemClock.sleep(1000);
            }
        }
        if (isProcessAlive(managed)) {
            Log.w(TAG, "killSyncthing: Managed Syncthing process still alive after signaling; destroying");
            destroyManagedProcess(managed, true);
        }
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
        targetEnv.put("STTRACE", TextUtils.join(" ",
                        mPreferences.getStringSet(Constants.PREF_DEBUG_FACILITIES_ENABLED, new HashSet<>())));
        File externalFilesDir = mContext.getExternalFilesDir(null);
        if (externalFilesDir != null)
            targetEnv.put("STGUIASSETS", externalFilesDir.getAbsolutePath() + "/gui");
        targetEnv.put("STMONITORED", "1");
        targetEnv.put("STNOUPGRADE", "1");
        // Disable hash benchmark for faster startup.
        // https://github.com/syncthing/syncthing/issues/4348
        targetEnv.put("STHASHING", "minio");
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
        if (mPreferences.getBoolean("use_legacy_hashing", false))
            targetEnv.put("STHASHING", "standard");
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
