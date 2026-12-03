package com.nutomic.syncthingandroid.model;

import android.text.TextUtils;

import com.nutomic.syncthingandroid.service.Constants;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

public class Folder {

    public String id;
    public String label;
    public String filesystemType = "basic";
    public String path;
    public String type = Constants.FOLDER_TYPE_SEND_RECEIVE;
    public boolean fsWatcherEnabled = true;
    public double fsWatcherDelayS = 10;
    private List<Folder.Device> devices = new ArrayList<>();
    public int rescanIntervalS;
    public final boolean ignorePerms = true;
    public boolean autoNormalize = true;
    public MinDiskFree minDiskFree;
    public Versioning versioning;
    public int copiers;
    public int pullerMaxPendingKiB;
    public int hashers;
    public String order;
    public boolean ignoreDelete;
    public int scanProgressIntervalS;
    public int pullerPauseS;
    public int maxConflicts = 10;
    public boolean disableSparseFiles;
    public boolean disableTempIndexes;
    public boolean paused;
    public boolean useLargeBlocks;
    public int weakHashThresholdPct = 25;
    public String markerName = ".stfolder";
    public String invalid;

    public static class Versioning implements Serializable {
        /** Syncthing core default from {@code lib/versioner/simple.go}. */
        public static final int DEFAULT_SIMPLE_KEEP = 5;
        /** Syncthing core default (~1 year) from {@code lib/versioner/staggered.go}. */
        public static final long DEFAULT_STAGGERED_MAX_AGE_SECONDS = 31536000L;
        /** Syncthing core default from {@code lib/versioner/trashcan.go}. */
        public static final int DEFAULT_TRASHCAN_CLEANOUT_DAYS = 0;

        public String type;
        public Map<String, String> params = new HashMap<>();

        private static boolean isSignedAsciiDecimal(String s) {
            if (s == null || s.isEmpty()) {
                return false;
            }
            int i = 0;
            char first = s.charAt(0);
            if (first == '+' || first == '-') {
                if (s.length() == 1) {
                    return false;
                }
                i = 1;
            }
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            return true;
        }

        public static int parseSimpleKeep(String raw) {
            if (!isSignedAsciiDecimal(raw)) {
                return DEFAULT_SIMPLE_KEEP;
            }
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                return DEFAULT_SIMPLE_KEEP;
            }
        }

        public static long parseStaggeredMaxAgeSeconds(String raw) {
            if (!isSignedAsciiDecimal(raw)) {
                return DEFAULT_STAGGERED_MAX_AGE_SECONDS;
            }
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                return DEFAULT_STAGGERED_MAX_AGE_SECONDS;
            }
        }

        public static int parseTrashcanCleanoutDays(String raw) {
            if (!isSignedAsciiDecimal(raw)) {
                return DEFAULT_TRASHCAN_CLEANOUT_DAYS;
            }
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                return DEFAULT_TRASHCAN_CLEANOUT_DAYS;
            }
        }
    }

    public static class MinDiskFree {
        public float value;
        public String unit;
    }

    public void addDevice(String deviceId) {
        Device d = new Device();
        d.deviceID = deviceId;
        devices.add(d);
    }

    public Device getDevice(String deviceId) {
        for (Device d : devices) {
            if (d.deviceID.equals(deviceId)) {
                return d;
            }
        }
        return null;
    }

    public List<Device> getDevices() {
        return devices;
    }

    public void removeDevice(String deviceId) {
        for (Iterator<Device> it = devices.iterator(); it.hasNext();) {
            String currentId = it.next().deviceID;
            if (currentId.equals(deviceId)) {
                it.remove();
            }
        }
    }

    @Override
    public String toString() {
        return !TextUtils.isEmpty(label) ? label : id;
    }

    public class Device {
        public String deviceID;
        public String introducedBy;
        public String encryptionPassword;
    }
}
