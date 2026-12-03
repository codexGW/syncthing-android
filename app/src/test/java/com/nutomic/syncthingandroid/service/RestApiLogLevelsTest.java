package com.nutomic.syncthingandroid.service;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class RestApiLogLevelsTest {

    @Test
    public void parseLogLevelPackages_extractsPackageNamesFromV2Payload() {
        String v2Response = "{"
                + "\"levels\":{\"api\":\"INFO\",\"db\":\"INFO\",\"model\":\"DEBUG\"},"
                + "\"packages\":{"
                + "\"api\":\"REST API\","
                + "\"db\":\"The database layer\","
                + "\"model\":\"The root hub\""
                + "}"
                + "}";

        Set<String> packages = RestApi.parseLogLevelPackages(v2Response);
        assertNotNull(packages);
        assertEquals(new HashSet<>(Arrays.asList("api", "db", "model")), packages);
    }

    @Test
    public void parseLogLevelPackages_handlesEmptyPackagesObject() {
        Set<String> packages = RestApi.parseLogLevelPackages("{\"levels\":{},\"packages\":{}}");
        assertNotNull(packages);
        assertEquals(0, packages.size());
    }

    @Test
    public void parseLogLevelPackages_returnsNullOnLegacyOrMissingPackages() {
        assertNull(RestApi.parseLogLevelPackages("{\"facilities\":{\"model\":\"The root hub\"}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"levels\":{\"model\":\"INFO\"}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":[\"api\",\"model\"]}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":null}"));
    }

    @Test
    public void parseLogLevelPackages_returnsNullOnMalformedOrEmptyPayload() {
        assertNull(RestApi.parseLogLevelPackages(null));
        assertNull(RestApi.parseLogLevelPackages(""));
        assertNull(RestApi.parseLogLevelPackages("   "));
        assertNull(RestApi.parseLogLevelPackages("not json"));
        assertNull(RestApi.parseLogLevelPackages("[]"));
        assertNull(RestApi.parseLogLevelPackages("{invalid"));
    }
}
