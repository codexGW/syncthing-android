package com.nutomic.syncthingandroid.http;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PollWebGuiAvailableTaskTest {

    @Test
    public void uriHealthConstantPointsToV2NoAuthHealth() {
        assertEquals("/rest/noauth/health", PollWebGuiAvailableTask.URI_HEALTH);
    }

    @Test
    public void isHealthResponseOk_acceptsOnlyStrictJsonStatusOk() {
        assertTrue(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\"}"));
        assertTrue(PollWebGuiAvailableTask.isHealthResponseOk("  { \"status\" : \"OK\" } \n"));
        assertTrue(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"note\":\"line1\\nline2\"}"));
    }

    @Test
    public void isHealthResponseOk_rejectsMigrationPlainTextAndHtml() {
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("*** Database migration in progress ***\n\n"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("Database migration in progress..."));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("<html><body>Syncthing</body></html>"));
    }

    @Test
    public void isHealthResponseOk_rejectsLenientAndTrailingGarbageJson() {
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{status:OK}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{'status':'OK'}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"extra\":TRUE}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"extra\":FALSE}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"extra\":NULL}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"note\":\"line1\nline2\"}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"note\":\"tab\there\"}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",\"extra\":01}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\",}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"OK\"} trailing"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("/* comment */ {\"status\":\"OK\"}"));
    }

    @Test
    public void isHealthResponseOk_rejectsNonOkOrMalformedPayloads() {
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"Starting\"}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"ok\"}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":\"\"}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":true}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{\"status\":200}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{}"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("[]"));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk(""));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("   "));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk(null));
        assertFalse(PollWebGuiAvailableTask.isHealthResponseOk("{malformed"));
    }
}
