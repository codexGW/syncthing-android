package com.nutomic.syncthingandroid.model;

import java.util.List;

public class Device {
    public String deviceID;
    public String name = "";
    public List<String> addresses;
    public String compression;
    public String certName;
    public boolean introducer;
    public boolean paused;
    public List<IgnoredFolder> ignoredFolders;

    /**
     * Returns the device name, or the first characters of the ID if the name is empty.
     */
    public String getDisplayName() {
        if (name != null && !name.isEmpty()) {
            return name;
        }
        if (deviceID == null) {
            return "";
        }
        return deviceID.substring(0, Math.min(7, deviceID.length()));
    }
}
