package com.nutomic.syncthingandroid.service;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RestApiLogLevelsTest {

    private static final class InMemoryLogLevelStore implements RestApi.LogLevelCacheStore {
        Set<String> packages;
        String lastBinaryVersion;
        int saveCount;

        InMemoryLogLevelStore(Set<String> initialPackages, String initialVersion) {
            this.packages = new HashSet<>(initialPackages);
            this.lastBinaryVersion = initialVersion;
        }

        @Override
        public String getLastBinaryVersion() {
            return lastBinaryVersion;
        }

        @Override
        public void save(Set<String> packages, String binaryVersion) {
            this.packages = new HashSet<>(packages);
            this.lastBinaryVersion = binaryVersion;
            this.saveCount++;
        }
    }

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
    public void parseLogLevelPackages_rejectsEmptyLenientAndInvalidEntries() {
        assertNull(RestApi.parseLogLevelPackages("{\"levels\":{},\"packages\":{}}"));
        assertNull(RestApi.parseLogLevelPackages("{packages:{}}"));
        assertNull(RestApi.parseLogLevelPackages("{packages:{api:desc}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"\":null}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"\":\"empty key\"}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\" api \":\"padded key\"}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":null}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":123}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":{}}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":\"REST API\",\"\":null}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":\"line1\nline2\"}}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":\"REST API\"},\"extra\":TRUE}"));
        assertNull(RestApi.parseLogLevelPackages("{\"packages\":{\"api\":\"REST API\"}} trailing"));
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

    @Test
    public void applyLogLevelPackagesIfValid_preservesPreviousCacheAndVersionOnRejection() {
        Set<String> existing = new HashSet<>(Arrays.asList("api", "model"));
        InMemoryLogLevelStore store = new InMemoryLogLevelStore(existing, "v2.1.6");

        assertFalse(RestApi.applyLogLevelPackagesIfValid("{packages:{}}", "v2.1.7", store));
        assertFalse(RestApi.applyLogLevelPackagesIfValid("{\"packages\":{\"\":null}}", "v2.1.7", store));
        assertFalse(RestApi.applyLogLevelPackagesIfValid("{\"packages\":{}}", "v2.1.7", store));
        assertFalse(RestApi.applyLogLevelPackagesIfValid("{\"packages\":{\"model\":\"line1\nline2\"}}", "v2.1.7", store));
        assertFalse(RestApi.applyLogLevelPackagesIfValid("{\"packages\":{\"model\":\"ok\"},\"extra\":TRUE}", "v2.1.7", store));
        assertEquals(0, store.saveCount);
        assertEquals(existing, store.packages);
        assertEquals("v2.1.6", store.lastBinaryVersion);

        String valid = "{\"packages\":{\"api\":\"REST API\",\"db\":\"Database\"}}";
        // Shutdown / superseded owner must never write SharedPreferences even on a valid payload.
        assertFalse(RestApi.applyLogLevelPackagesIfValid(valid, "v2.1.7", store, () -> false));
        assertEquals(0, store.saveCount);
        assertEquals(existing, store.packages);
        assertEquals("v2.1.6", store.lastBinaryVersion);

        assertTrue(RestApi.applyLogLevelPackagesIfValid(valid, "v2.1.7", store, () -> true));
        assertEquals(1, store.saveCount);
        assertEquals(new HashSet<>(Arrays.asList("api", "db")), store.packages);
        assertEquals("v2.1.7", store.lastBinaryVersion);
    }
}
