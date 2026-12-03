package com.nutomic.syncthingandroid.model;

import com.google.gson.Gson;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class FolderModelTest {

    private final Gson gson = new Gson();

    @Test
    public void deserializesFractionalFsWatcherDelayS() {
        String json = "{"
                + "\"id\":\"docs\","
                + "\"label\":\"Documents\","
                + "\"path\":\"/storage/emulated/0/Docs\","
                + "\"fsWatcherEnabled\":true,"
                + "\"fsWatcherDelayS\":0.5"
                + "}";
        Folder folder = gson.fromJson(json, Folder.class);
        assertNotNull(folder);
        assertEquals("docs", folder.id);
        assertTrue(folder.fsWatcherEnabled);
        assertEquals(0.5d, folder.fsWatcherDelayS, 1e-9);
    }

    @Test
    public void roundTripsFractionalAndIntegerFsWatcherDelayS() {
        for (double delay : new double[]{0.5d, 1.5d, 10.0d}) {
            Folder input = new Folder();
            input.id = "folder-" + delay;
            input.fsWatcherDelayS = delay;

            String serialized = gson.toJson(input);
            Folder output = gson.fromJson(serialized, Folder.class);
            assertNotNull(output);
            assertEquals(delay, output.fsWatcherDelayS, 1e-9);
        }
    }

    @Test
    public void deserializesIntegerFsWatcherDelayS() {
        String json = "{\"id\":\"photos\",\"fsWatcherDelayS\":10}";
        Folder folder = gson.fromJson(json, Folder.class);
        assertNotNull(folder);
        assertEquals(10.0d, folder.fsWatcherDelayS, 1e-9);
    }
}
