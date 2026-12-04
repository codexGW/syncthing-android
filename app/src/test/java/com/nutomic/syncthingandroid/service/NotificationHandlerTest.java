package com.nutomic.syncthingandroid.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class NotificationHandlerTest {

    @Test
    public void consentNotificationIdForHash_normalizesNegativeAndBoundaryValuesInto1000To1999() {
        int[] hashes = new int[]{
                Integer.MIN_VALUE,
                -1000001,
                -1000,
                -999, // previously yielded 1 (ID_PERSISTENT)
                -996, // previously yielded 4 (ID_PERSISTENT_WAITING)
                -990, // previously yielded 10 (ID_MISSING_PERM)
                -1,
                0,
                1,
                999,
                1000,
                Integer.MAX_VALUE
        };

        for (int hash : hashes) {
            int id = NotificationHandler.consentNotificationIdForHash(hash);
            assertTrue("Expected ID in [1000, 1999] for hash " + hash + ", got " + id,
                    id >= 1000 && id <= 1999);
        }

        assertEquals(1352, NotificationHandler.consentNotificationIdForHash(Integer.MIN_VALUE));
        assertEquals(1000, NotificationHandler.consentNotificationIdForHash(-1000));
        assertEquals(1001, NotificationHandler.consentNotificationIdForHash(-999));
        assertEquals(1004, NotificationHandler.consentNotificationIdForHash(-996));
        assertEquals(1010, NotificationHandler.consentNotificationIdForHash(-990));
        assertEquals(1999, NotificationHandler.consentNotificationIdForHash(-1));
        assertEquals(1000, NotificationHandler.consentNotificationIdForHash(0));
        assertEquals(1999, NotificationHandler.consentNotificationIdForHash(999));
        assertEquals(1647, NotificationHandler.consentNotificationIdForHash(Integer.MAX_VALUE));
    }

    @Test
    public void consentNotificationIdFromText_handlesNegativeStringHashCodes() {
        String minValueText = "polygenelubricants";
        assertEquals(Integer.MIN_VALUE, minValueText.hashCode());
        assertEquals(1352, NotificationHandler.consentNotificationIdFromText(minValueText));

        String negativeText = "Device ABCDEFG wants to share folder Photos";
        assertTrue("Expected sample string with negative hashCode", negativeText.hashCode() < 0);
        int id = NotificationHandler.consentNotificationIdFromText(negativeText);
        assertTrue("Expected ID in [1000, 1999], got " + id, id >= 1000 && id <= 1999);
        assertEquals(id, NotificationHandler.consentNotificationIdFromText(negativeText));
    }
}
