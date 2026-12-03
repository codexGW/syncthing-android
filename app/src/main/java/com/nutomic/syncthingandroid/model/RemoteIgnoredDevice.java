package com.nutomic.syncthingandroid.model;

public class RemoteIgnoredDevice {
    public String time = "";
    public String deviceID = "";
    public String name = "";
    public String address = "";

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
