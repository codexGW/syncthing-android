package com.nutomic.syncthingandroid.model;

public class IgnoredFolder {
    public String time = "";
    public String id = "";
    public String label = "";

    /**
     * Returns the folder label, or the first characters of the ID if the label is empty.
     */
    public String getDisplayLabel() {
        if (label != null && !label.isEmpty()) {
            return label;
        }
        if (id == null) {
            return "";
        }
        return id.substring(0, Math.min(7, id.length()));
    }
}
