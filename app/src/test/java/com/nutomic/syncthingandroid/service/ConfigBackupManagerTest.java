package com.nutomic.syncthingandroid.service;

import com.google.common.io.BaseEncoding;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pure-JVM regression tests covering backup-set validation, Syncthing PEM private key formats
 * (Ed25519 PKCS#8, SEC1 EC, PKCS#1 RSA, EC/RSA PKCS#8), crash-recoverable export/import rollback,
 * and the fail-closed identity-scoped database preservation rule.
 */
public class ConfigBackupManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private enum KeyFormat {
        EC_SEC1,
        EC_PKCS8,
        RSA_PKCS1,
        RSA_PKCS8
    }

    private static final class GeneratedCertKey {
        final String certPem;
        final String keyPem;

        GeneratedCertKey(String certPem, String keyPem) {
            this.certPem = certPem;
            this.keyPem = keyPem;
        }
    }

    private static final String BASE_CONFIG_XML =
            "<configuration version=\"37\">\n"
                    + "  <folder id=\"folderA\" path=\"/sync/a\" type=\"sendreceive\"/>\n"
                    + "  <folder id=\"folderB\" path=\"/sync/b1\" type=\"sendreceive\"/>\n"
                    + "  <gui enabled=\"true\" tls=\"true\"><address>127.0.0.1:8384</address></gui>\n"
                    + "</configuration>\n";

    private static final String MODIFIED_FOLDER_B_CONFIG_XML =
            "<configuration version=\"37\">\n"
                    + "  <folder id=\"folderA\" path=\"/sync/a\" type=\"sendreceive\"/>\n"
                    + "  <folder id=\"folderB\" path=\"/sync/b2\" type=\"sendreceive\"/>\n"
                    + "  <gui enabled=\"true\" tls=\"true\"><address>127.0.0.1:8384</address></gui>\n"
                    + "</configuration>\n";

    @Test
    public void validatesAllThreePemKeyFormatsAndRejectsMismatchedOrMalformed() throws Exception {
        for (KeyFormat format : KeyFormat.values()) {
            File dir = tmp.newFolder("valid-" + format.name());
            GeneratedCertKey dev = generateSelfSigned(format);
            GeneratedCertKey https = generateSelfSigned(format);
            writeBackupSet(dir, BASE_CONFIG_XML, dev, https);
            assertTrue("Expected valid backup set for " + format, ConfigBackupManager.isValidBackupSet(dir));
        }

        // Missing 5th file (https-key.pem) rejected.
        File missing5th = tmp.newFolder("missing-5th");
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(missing5th, BASE_CONFIG_XML, devA, httpsA);
        assertTrue(new File(missing5th, Constants.HTTPS_KEY_FILE).delete());
        assertFalse(ConfigBackupManager.isValidBackupSet(missing5th));

        // Zero-byte truncated file rejected.
        File truncated = tmp.newFolder("truncated");
        writeBackupSet(truncated, BASE_CONFIG_XML, devA, httpsA);
        writeString(new File(truncated, Constants.PRIVATE_KEY_FILE), "");
        assertFalse(ConfigBackupManager.isValidBackupSet(truncated));

        // Mismatched (cert.pem, key.pem) rejected.
        File mismatchedDev = tmp.newFolder("mismatch-dev");
        GeneratedCertKey otherEc = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(mismatchedDev, BASE_CONFIG_XML,
                new GeneratedCertKey(devA.certPem, otherEc.keyPem), httpsA);
        assertFalse(ConfigBackupManager.isValidBackupSet(mismatchedDev));

        // Mismatched (https-cert.pem, https-key.pem) rejected.
        File mismatchedHttps = tmp.newFolder("mismatch-https");
        writeBackupSet(mismatchedHttps, BASE_CONFIG_XML, devA,
                new GeneratedCertKey(httpsA.certPem, otherEc.keyPem));
        assertFalse(ConfigBackupManager.isValidBackupSet(mismatchedHttps));

        // Malformed config.xml rejected.
        File badXml = tmp.newFolder("bad-xml");
        writeBackupSet(badXml, "<configuration><unclosed>", devA, httpsA);
        assertFalse(ConfigBackupManager.isValidBackupSet(badXml));

        // Wrong XML root element rejected.
        File wrongRoot = tmp.newFolder("wrong-root");
        writeBackupSet(wrongRoot, "<notconfig/>", devA, httpsA);
        assertFalse(ConfigBackupManager.isValidBackupSet(wrongRoot));

        // XXE / DOCTYPE rejected.
        File xxeXml = tmp.newFolder("xxe-xml");
        writeBackupSet(xxeXml,
                "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><configuration>&xxe;</configuration>",
                devA, httpsA);
        assertFalse(ConfigBackupManager.isValidBackupSet(xxeXml));
    }

    @Test
    public void exportConfigStagesValidatesAndPreservesPreviousBackupOnFailure() throws Exception {
        File home = tmp.newFolder("home-export");
        File exportDir = tmp.newFolder("export-dir");

        GeneratedCertKey dev1 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https1 = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, BASE_CONFIG_XML, dev1, https1);

        // Initial export succeeds and writes all 5 files.
        assertTrue(ConfigBackupManager.exportConfig(home, exportDir));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        byte[] exportedCert1 = ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE));

        // Update home to identity 2, then inject failure mid-staging -> previous export stays intact!
        GeneratedCertKey dev2 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https2 = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, MODIFIED_FOLDER_B_CONFIG_XML, dev2, https2);

        final AtomicInteger copyCount = new AtomicInteger();
        ConfigBackupManager.FileOps failOn3rdCopy = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                if (copyCount.incrementAndGet() == 3) {
                    throw new IOException("Simulated disk full during export staging");
                }
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.DEFAULT_FILE_OPS.deleteRecursively(target);
            }
        };

        assertFalse(ConfigBackupManager.exportConfig(home, exportDir, failOn3rdCopy));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        assertArrayEquals(exportedCert1,
                ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE)));

        // Inject failure mid-swap -> previous export rolled back intact!
        final AtomicInteger moveCount = new AtomicInteger();
        ConfigBackupManager.FileOps failMidSwap = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                // Rollback snapshot uses copies; 3rd move during install is 3rd staged -> exportDir.
                if (moveCount.incrementAndGet() == 3) {
                    return false;
                }
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.DEFAULT_FILE_OPS.deleteRecursively(target);
            }
        };

        assertFalse(ConfigBackupManager.exportConfig(home, exportDir, failMidSwap));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        assertArrayEquals(exportedCert1,
                ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE)));
    }

    @Test
    public void importDifferentIdentityResetsV2AndLegacyIndexAndRollsBackTogetherOnFailure() throws Exception {
        File home = tmp.newFolder("home-id-a");
        File importDir = tmp.newFolder("import-id-b");

        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, BASE_CONFIG_XML, devA, httpsA);
        File v2DbFile = createSentinelFile(new File(home, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "v2-identity-a");
        File legacyDbFile = createSentinelFile(new File(home, ConfigBackupManager.DATABASE_LEGACY_DIR), "CURRENT", "legacy-a");

        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsB = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(importDir, MODIFIED_FOLDER_B_CONFIG_XML, devB, httpsB);

        byte[] shaA = ConfigBackupManager.readCertificateSha256(new File(home, Constants.PUBLIC_KEY_FILE));
        byte[] shaB = ConfigBackupManager.readCertificateSha256(new File(importDir, Constants.PUBLIC_KEY_FILE));
        assertFalse(Arrays.equals(shaA, shaB));

        // 1. Interrupted copy during staging -> rejected, Identity A + both databases untouched!
        final AtomicInteger copyCount = new AtomicInteger();
        ConfigBackupManager.FileOps failStaging = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                if (copyCount.incrementAndGet() == 4) {
                    throw new IOException("Interrupted copy");
                }
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.DEFAULT_FILE_OPS.deleteRecursively(target);
            }
        };
        assertFalse(ConfigBackupManager.importConfig(home, importDir, failStaging));
        assertArrayEquals(shaA, ConfigBackupManager.readCertificateSha256(new File(home, Constants.PUBLIC_KEY_FILE)));
        assertEquals("v2-identity-a", readString(v2DbFile));
        assertEquals("legacy-a", readString(legacyDbFile));

        // 2. Interrupted commit after Identity A + index-v2 + legacy DB moved to rollback and 2/5 new files moved in ->
        // rollback MUST restore Identity A AND index-v2 AND legacy DB together as ONE intact set!
        final AtomicInteger moveCount = new AtomicInteger();
        ConfigBackupManager.FileOps failMidCommit = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                // Rollback snapshot copies live files; moves 1..2 = v2 + legacy DB -> rollback,
                // moves 3..4 = first 2 staged files -> home, move 5 = FAIL on 3rd staged file!
                if (moveCount.incrementAndGet() == 5) {
                    return false;
                }
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.DEFAULT_FILE_OPS.deleteRecursively(target);
            }
        };
        assertFalse(ConfigBackupManager.importConfig(home, importDir, failMidCommit));
        assertTrue(ConfigBackupManager.isValidBackupSet(home));
        assertArrayEquals(shaA, ConfigBackupManager.readCertificateSha256(new File(home, Constants.PUBLIC_KEY_FILE)));
        assertEquals("v2-identity-a", readString(v2DbFile));
        assertEquals("legacy-a", readString(legacyDbFile));
        assertFalse(new File(home, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER).exists());

        // 3. Clean import of Identity B -> Identity B installed AND both index-v2 and legacy DB removed!
        assertTrue(ConfigBackupManager.importConfig(home, importDir));
        assertTrue(ConfigBackupManager.isValidBackupSet(home));
        assertArrayEquals(shaB, ConfigBackupManager.readCertificateSha256(new File(home, Constants.PUBLIC_KEY_FILE)));
        assertFalse(new File(home, ConfigBackupManager.DATABASE_V2_DIR).exists());
        assertFalse(new File(home, ConfigBackupManager.DATABASE_LEGACY_DIR).exists());
    }

    @Test
    public void importIntoTrulyEmptyHomeSucceeds() throws Exception {
        File emptyHome = tmp.newFolder("empty-home");
        File importDir = tmp.newFolder("import-empty");

        GeneratedCertKey dev = generateSelfSigned(KeyFormat.RSA_PKCS1);
        GeneratedCertKey https = generateSelfSigned(KeyFormat.EC_PKCS8);
        writeBackupSet(importDir, BASE_CONFIG_XML, dev, https);

        assertTrue(ConfigBackupManager.importConfig(emptyHome, importDir));
        assertTrue(ConfigBackupManager.isValidBackupSet(emptyHome));
    }

    @Test
    public void importAbortsWhenPopulatedHomeHasMissingOrUnreadableCertificate() throws Exception {
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        File importDir = tmp.newFolder("import-fail-closed");
        writeBackupSet(importDir, MODIFIED_FOLDER_B_CONFIG_XML, devA, httpsA);

        // Case 1: Populated home with corrupt/unparseable cert.pem -> MUST abort without deleting index-v2!
        File corruptHome = tmp.newFolder("home-corrupt-cert");
        writeBackupSet(corruptHome, BASE_CONFIG_XML, devA, httpsA);
        writeString(new File(corruptHome, Constants.PUBLIC_KEY_FILE), "not-a-valid-certificate");
        File corruptDb = createSentinelFile(new File(corruptHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "keep-corrupt-home-db");

        assertFalse(ConfigBackupManager.importConfig(corruptHome, importDir));
        assertTrue(corruptDb.isFile());
        assertEquals("keep-corrupt-home-db", readString(corruptDb));
        assertTrue(readString(new File(corruptHome, Constants.CONFIG_FILE)).contains("/sync/b1"));

        // Case 2: Populated home with index-v2 + config.xml but MISSING cert.pem -> MUST abort!
        File missingCertHome = tmp.newFolder("home-missing-cert");
        writeString(new File(missingCertHome, Constants.CONFIG_FILE), BASE_CONFIG_XML);
        File missingCertDb = createSentinelFile(new File(missingCertHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "keep-missing-cert-db");

        assertFalse(ConfigBackupManager.importConfig(missingCertHome, importDir));
        assertTrue(missingCertDb.isFile());
        assertEquals("keep-missing-cert-db", readString(missingCertDb));

        // Case 3: Home containing ONLY index-v2 (no cert.pem) is populated, NOT empty -> MUST abort!
        File dbOnlyHome = tmp.newFolder("home-db-only");
        File dbOnlySentinel = createSentinelFile(new File(dbOnlyHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "keep-db-only");

        assertFalse(ConfigBackupManager.importConfig(dbOnlyHome, importDir));
        assertTrue(dbOnlySentinel.isFile());
        assertEquals("keep-db-only", readString(dbOnlySentinel));
    }

    @Test
    public void importSameIdentityWithUnchangedFoldersPreservesIndex() throws Exception {
        File home = tmp.newFolder("home-same-unchanged");
        File importDir = tmp.newFolder("import-same-unchanged");

        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, BASE_CONFIG_XML, devA, httpsA);
        writeBackupSet(importDir, BASE_CONFIG_XML, devA, httpsA);

        File v2Main = createSentinelFile(new File(home, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "keep-this-db");

        assertTrue(ConfigBackupManager.importConfig(home, importDir));
        assertTrue(v2Main.isFile());
        assertEquals("keep-this-db", readString(v2Main));
    }

    @Test
    public void importSameIdentityWithChangedFolderBPathPreservesIndex() throws Exception {
        File home = tmp.newFolder("home-same-id-moved-folder");
        File importDir = tmp.newFolder("import-same-id-moved-folder");

        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, BASE_CONFIG_XML, devA, httpsA);
        // Same certificate, Folder A unchanged (/sync/a), Folder B path changed (/sync/b1 -> /sync/b2).
        writeBackupSet(importDir, MODIFIED_FOLDER_B_CONFIG_XML, devA, httpsA);

        File v2Main = createSentinelFile(new File(home, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "same-id-main");
        File v2FolderA = createSentinelFile(new File(home, ConfigBackupManager.DATABASE_V2_DIR), "folder-a.db", "deletion-history");

        assertTrue(ConfigBackupManager.importConfig(home, importDir));
        assertTrue(readString(new File(home, Constants.CONFIG_FILE)).contains("/sync/b2"));
        assertTrue("index-v2/main.db must be preserved for same device certificate", v2Main.isFile());
        assertEquals("same-id-main", readString(v2Main));
        assertEquals("deletion-history", readString(v2FolderA));
    }

    @Test
    public void crashRecoveryRestoresOldIdentityAndIndexAfterMidCommitProcessDeath() throws Exception {
        File home = tmp.newFolder("home-crash-recovery");
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsB = generateSelfSigned(KeyFormat.EC_SEC1);

        // Simulate crash during install phase: all originals + manifest + index-v2 are in .import-rollback,
        // .import-in-progress exists, and 2 of 5 Identity B files were written to home.
        File rollbackDir = new File(home, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rollbackDir.mkdirs());
        writeBackupSet(rollbackDir, BASE_CONFIG_XML, devA, httpsA);
        createSentinelFile(new File(rollbackDir, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "pre-crash-db");
        writeManifest(rollbackDir, true, true);
        writeString(new File(home, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        // Partial new files in home before crash.
        writeString(new File(home, Constants.CONFIG_FILE), MODIFIED_FOLDER_B_CONFIG_XML);
        writeString(new File(home, Constants.PUBLIC_KEY_FILE), devB.certPem);

        byte[] shaA = ConfigBackupManager.readCertificateSha256(new File(rollbackDir, Constants.PUBLIC_KEY_FILE));

        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(home));
        assertTrue(ConfigBackupManager.isValidBackupSet(home));
        assertArrayEquals(shaA, ConfigBackupManager.readCertificateSha256(new File(home, Constants.PUBLIC_KEY_FILE)));
        assertTrue(readString(new File(home, Constants.CONFIG_FILE)).contains("/sync/b1"));
        assertEquals("pre-crash-db", readString(new File(new File(home, ConfigBackupManager.DATABASE_V2_DIR), "main.db")));
        assertFalse(new File(home, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER).exists());
        assertFalse(rollbackDir.exists());
    }

    @Test
    public void doubleInterruptedImportRecoveryIsIdempotentAndRestoresOriginalsIntact() throws Exception {
        File home = tmp.newFolder("home-double-interrupt");
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);

        File rollbackDir = new File(home, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rollbackDir.mkdirs());
        writeBackupSet(rollbackDir, BASE_CONFIG_XML, devA, httpsA);
        createSentinelFile(new File(rollbackDir, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "double-interrupt-db");
        writeManifest(rollbackDir, true, true);
        writeString(new File(home, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");
        writeString(new File(home, Constants.CONFIG_FILE), MODIFIED_FOLDER_B_CONFIG_XML);
        writeString(new File(home, Constants.PUBLIC_KEY_FILE), devB.certPem);

        byte[] shaA = ConfigBackupManager.readCertificateSha256(new File(rollbackDir, Constants.PUBLIC_KEY_FILE));

        // First recovery attempt restores config.xml and cert.pem, then crashes on the 3rd file!
        final AtomicInteger restoreMoves = new AtomicInteger();
        ConfigBackupManager.FileOps interruptAfterTwoFiles = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                if (restoreMoves.incrementAndGet() >= 3) {
                    return false;
                }
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.DEFAULT_FILE_OPS.deleteRecursively(target);
            }
        };

        // First attempt fails cleanly AND MUST retain both marker and complete rollback directory!
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(home, interruptAfterTwoFiles));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(home));
        assertTrue(rollbackDir.isDirectory());
        for (String name : ConfigBackupManager.REQUIRED_FILES) {
            assertTrue("Original rollback file must still exist: " + name,
                    new File(rollbackDir, name).isFile());
        }
        // Further import attempts MUST refuse to proceed while recovery is incomplete!
        File anotherImport = tmp.newFolder("blocked-import");
        writeBackupSet(anotherImport, BASE_CONFIG_XML, devA, httpsA);
        assertFalse(ConfigBackupManager.importConfig(home, anotherImport, interruptAfterTwoFiles));

        // Second recovery attempt succeeds completely and restores all 5 files + index-v2!
        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(home));
        assertFalse(ConfigBackupManager.hasUnrecoveredImport(home));
        assertFalse(rollbackDir.exists());
        assertTrue(ConfigBackupManager.isValidBackupSet(home));
        assertArrayEquals(shaA, ConfigBackupManager.readCertificateSha256(new File(home, Constants.PUBLIC_KEY_FILE)));
        assertTrue(readString(new File(home, Constants.CONFIG_FILE)).contains("/sync/b1"));
        assertEquals("double-interrupt-db",
                readString(new File(new File(home, ConfigBackupManager.DATABASE_V2_DIR), "main.db")));
    }

    @Test
    public void interruptedExportAndFailedExportRollbackPreservePreviousBackup() throws Exception {
        File home = tmp.newFolder("home-export-rec");
        File exportDir = tmp.newFolder("export-dir-rec");

        GeneratedCertKey dev1 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https1 = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, BASE_CONFIG_XML, dev1, https1);
        assertTrue(ConfigBackupManager.exportConfig(home, exportDir));
        byte[] sha1 = ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE));

        GeneratedCertKey dev2 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https2 = generateSelfSigned(KeyFormat.EC_SEC1);
        writeBackupSet(home, MODIFIED_FOLDER_B_CONFIG_XML, dev2, https2);

        // Fail 3rd install move AND also fail rollback moves -> rollback dir & marker MUST be retained!
        final AtomicInteger moves = new AtomicInteger();
        ConfigBackupManager.FileOps failInstallAndRollback = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                if (moves.incrementAndGet() >= 3) {
                    return false;
                }
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.DEFAULT_FILE_OPS.deleteRecursively(target);
            }
        };

        assertFalse(ConfigBackupManager.exportConfig(home, exportDir, failInstallAndRollback));
        assertTrue("Unrecovered export marker must be retained when rollback fails",
                ConfigBackupManager.hasUnrecoveredExport(exportDir));
        assertTrue("Rollback directory must NOT be deleted when rollback fails",
                new File(exportDir, ConfigBackupManager.EXPORT_ROLLBACK_DIR).isDirectory());
        // Direct validation rejects unrecovered in-progress export set.
        assertFalse(ConfigBackupManager.isValidBackupSet(exportDir));

        // Healthy recovery restores the complete previous (Identity 1) backup!
        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedExport(exportDir));
        assertFalse(ConfigBackupManager.hasUnrecoveredExport(exportDir));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        assertArrayEquals(sha1,
                ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE)));
        assertTrue(readString(new File(exportDir, Constants.CONFIG_FILE)).contains("/sync/b1"));
    }

    @Test
    public void validateConfigXmlRejectsUtf16AndDtdEvenWhenParserRejectsSecurityFeatures() throws Exception {
        // Simulate Android API 21 Harmony DocumentBuilderFactoryImpl which rejects setFeature
        // and setXIncludeAware while still parsing XML documents.
        DocumentBuilderFactory api21LikeFactory = new DocumentBuilderFactory() {
            private final DocumentBuilderFactory delegate = DocumentBuilderFactory.newInstance();

            @Override
            public DocumentBuilder newDocumentBuilder() throws ParserConfigurationException {
                return delegate.newDocumentBuilder();
            }

            @Override
            public void setAttribute(String name, Object value) {
                delegate.setAttribute(name, value);
            }

            @Override
            public Object getAttribute(String name) {
                return delegate.getAttribute(name);
            }

            @Override
            public void setFeature(String name, boolean value) throws ParserConfigurationException {
                throw new ParserConfigurationException("Simulated API 21 unsupported feature: " + name);
            }

            @Override
            public boolean getFeature(String name) throws ParserConfigurationException {
                throw new ParserConfigurationException("Simulated API 21 unsupported feature: " + name);
            }

            @Override
            public void setXIncludeAware(boolean state) {
                throw new UnsupportedOperationException("Simulated API 21 unsupported XInclude");
            }
        };

        // Valid UTF-8 with non-ASCII Unicode, optional UTF-8 BOM, and comments quoting other encodings pass cleanly.
        String validUnicodeXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!-- example <?xml version=\"1.0\" encoding=\"US-ASCII\"?> -->\n"
                + "<configuration version=\"37\"><folder id=\"cafe\" label=\"Café 日本語\"/></configuration>";
        ConfigBackupManager.validateConfigXmlBytes(
                validUnicodeXml.getBytes(StandardCharsets.UTF_8), api21LikeFactory);
        byte[] withUtf8Bom = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                validUnicodeXml.getBytes(StandardCharsets.UTF_8));
        ConfigBackupManager.validateConfigXmlBytes(withUtf8Bom, api21LikeFactory);

        // Valid UTF-8 without opening XML declaration whose comment quotes <?xml ... encoding="US-ASCII"?> passes!
        String noDeclWithComment = "<!-- example <?xml version=\"1.0\" encoding=\"US-ASCII\"?> -->\n"
                + "<configuration version=\"37\"><folder id=\"cafe\" label=\"Café\"/></configuration>";
        ConfigBackupManager.validateConfigXmlBytes(
                noDeclWithComment.getBytes(StandardCharsets.UTF_8), api21LikeFactory);

        // UTF-16LE (with and without BOM) carrying a DOCTYPE MUST be rejected!
        String dtdXml = "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><configuration>&xxe;</configuration>";
        assertXmlRejected(concat(new byte[]{(byte) 0xFF, (byte) 0xFE}, dtdXml.getBytes(StandardCharsets.UTF_16LE)),
                api21LikeFactory, "UTF-16LE with BOM");
        assertXmlRejected(dtdXml.getBytes(StandardCharsets.UTF_16LE),
                api21LikeFactory, "UTF-16LE without BOM");

        // UTF-16BE (with and without BOM) carrying a DOCTYPE MUST be rejected!
        assertXmlRejected(concat(new byte[]{(byte) 0xFE, (byte) 0xFF}, dtdXml.getBytes(StandardCharsets.UTF_16BE)),
                api21LikeFactory, "UTF-16BE with BOM");
        assertXmlRejected(dtdXml.getBytes(StandardCharsets.UTF_16BE),
                api21LikeFactory, "UTF-16BE without BOM");

        // UTF-8 DOCTYPE / ENTITY (including mixed case) MUST be rejected!
        assertXmlRejected(dtdXml.getBytes(StandardCharsets.UTF_8), api21LikeFactory, "UTF-8 DOCTYPE");
        assertXmlRejected("<!DoCtYpE configuration><configuration/>".getBytes(StandardCharsets.UTF_8),
                api21LikeFactory, "Mixed-case DOCTYPE");

        // Non-UTF-8 encoding declarations (including US-ASCII with UTF-8 content) and malformed UTF-8 MUST be rejected!
        assertXmlRejected("<?xml version=\"1.0\" encoding=\"US-ASCII\"?><configuration><folder label=\"Café\"/></configuration>"
                .getBytes(StandardCharsets.UTF_8), api21LikeFactory, "US-ASCII declaration with UTF-8 body");
        assertXmlRejected("<?xml version=\"1.0\" encoding=\"US-ASCII\"?><configuration/>"
                .getBytes(StandardCharsets.US_ASCII), api21LikeFactory, "US-ASCII declaration");
        assertXmlRejected("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><configuration/>"
                .getBytes(StandardCharsets.US_ASCII), api21LikeFactory, "ISO-8859-1 declaration");
        assertXmlRejected(new byte[]{(byte) 0xC3, 0x28, '<', 'c', '/', '>'},
                api21LikeFactory, "Malformed UTF-8 bytes");
    }

    @Test
    public void incompleteOrInconsistentRollbackManifestFailsClosedWithoutDeletingTargetsOrRollback() throws Exception {
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsB = generateSelfSigned(KeyFormat.EC_SEC1);

        // 1. Import recovery with truncated manifest containing only "version=1"
        File importHome = tmp.newFolder("incomplete-import-manifest");
        writeBackupSet(importHome, MODIFIED_FOLDER_B_CONFIG_XML, devB, httpsB);
        File importRollback = new File(importHome, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(importRollback.mkdirs());
        writeBackupSet(importRollback, BASE_CONFIG_XML, devA, httpsA);
        writeString(new File(importRollback, ConfigBackupManager.ROLLBACK_MANIFEST_FILE), "version=1\n");
        writeString(new File(importHome, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(importHome));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(importHome));
        for (String name : ConfigBackupManager.REQUIRED_FILES) {
            assertTrue("Target file must remain intact on failed recovery: " + name,
                    new File(importHome, name).isFile());
            assertTrue("Rollback copy must remain intact on failed recovery: " + name,
                    new File(importRollback, name).isFile());
        }

        // 2. Export recovery with truncated manifest containing only "version=1"
        File exportDir = tmp.newFolder("incomplete-export-manifest");
        writeBackupSet(exportDir, MODIFIED_FOLDER_B_CONFIG_XML, devB, httpsB);
        File exportRollback = new File(exportDir, ConfigBackupManager.EXPORT_ROLLBACK_DIR);
        assertTrue(exportRollback.mkdirs());
        writeBackupSet(exportRollback, BASE_CONFIG_XML, devA, httpsA);
        writeString(new File(exportRollback, ConfigBackupManager.ROLLBACK_MANIFEST_FILE), "version=1\n");
        writeString(new File(exportDir, ConfigBackupManager.EXPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedExport(exportDir));
        assertTrue(ConfigBackupManager.hasUnrecoveredExport(exportDir));
        for (String name : ConfigBackupManager.REQUIRED_FILES) {
            assertTrue("Export target file must remain intact on failed recovery: " + name,
                    new File(exportDir, name).isFile());
            assertTrue("Export rollback copy must remain intact on failed recovery: " + name,
                    new File(exportRollback, name).isFile());
        }

        // 3. Complete-looking manifest that omits a file present in rollbackDir -> inconsistent, MUST FAIL!
        writeString(new File(exportRollback, ConfigBackupManager.ROLLBACK_MANIFEST_FILE),
                "version=1\nhad_files=\nmoved_dbs=\noriginals_valid=false\n");
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedExport(exportDir));
        assertTrue(ConfigBackupManager.hasUnrecoveredExport(exportDir));
        for (String name : ConfigBackupManager.REQUIRED_FILES) {
            assertTrue(new File(exportDir, name).isFile());
            assertTrue(new File(exportRollback, name).isFile());
        }
    }

    @Test
    public void exportAndImportRejectPreExistingDirectoryAtRequiredFilenameWithoutDeletingIt() throws Exception {
        GeneratedCertKey dev = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https = generateSelfSigned(KeyFormat.EC_SEC1);

        File sourceDir = tmp.newFolder("source-valid");
        writeBackupSet(sourceDir, BASE_CONFIG_XML, dev, https);

        // Pre-existing directory named "config.xml" in exportDir must NOT be deleted!
        File exportDir = tmp.newFolder("export-dir-conflict");
        File exportConflictDir = new File(exportDir, Constants.CONFIG_FILE);
        File exportSentinel = createSentinelFile(exportConflictDir, "keep.txt", "do-not-delete");
        assertFalse(ConfigBackupManager.exportConfig(sourceDir, exportDir));
        assertTrue(exportConflictDir.isDirectory());
        assertEquals("do-not-delete", readString(exportSentinel));

        // Pre-existing directory named "config.xml" in homeDir must NOT be deleted by import!
        File homeDir = tmp.newFolder("home-dir-conflict");
        File homeConflictDir = new File(homeDir, Constants.CONFIG_FILE);
        File homeSentinel = createSentinelFile(homeConflictDir, "keep.txt", "do-not-delete-home");
        assertFalse(ConfigBackupManager.importConfig(homeDir, sourceDir));
        assertTrue(homeConflictDir.isDirectory());
        assertEquals("do-not-delete-home", readString(homeSentinel));
    }

    @Test
    public void importRecoveryFailsClosedOnAmbiguousOrNonDirectoryDatabaseState() throws Exception {
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsB = generateSelfSigned(KeyFormat.EC_SEC1);

        // Case 1: Both home/index-v2 and rollback/index-v2 exist -> MUST fail closed and preserve BOTH!
        File ambiguousHome = tmp.newFolder("home-ambiguous-db");
        writeBackupSet(ambiguousHome, MODIFIED_FOLDER_B_CONFIG_XML, devB, httpsB);
        File liveDbSentinel = createSentinelFile(
                new File(ambiguousHome, ConfigBackupManager.DATABASE_V2_DIR), "live.db", "live-db-bytes");
        File ambiguousRollback = new File(ambiguousHome, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(ambiguousRollback.mkdirs());
        writeBackupSet(ambiguousRollback, BASE_CONFIG_XML, devA, httpsA);
        File savedDbSentinel = createSentinelFile(
                new File(ambiguousRollback, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "saved-db-bytes");
        writeManifest(ambiguousRollback, true, true);
        writeString(new File(ambiguousHome, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(ambiguousHome));
        assertTrue("In-progress marker must survive ambiguous DB state",
                ConfigBackupManager.hasUnrecoveredImport(ambiguousHome));
        assertEquals("live-db-bytes", readString(liveDbSentinel));
        assertEquals("saved-db-bytes", readString(savedDbSentinel));
        assertEquals(MODIFIED_FOLDER_B_CONFIG_XML, readString(new File(ambiguousHome, Constants.CONFIG_FILE)));
        assertEquals(BASE_CONFIG_XML, readString(new File(ambiguousRollback, Constants.CONFIG_FILE)));
        assertEquals(devB.certPem, readString(new File(ambiguousHome, Constants.PUBLIC_KEY_FILE)));
        assertEquals(devA.certPem, readString(new File(ambiguousRollback, Constants.PUBLIC_KEY_FILE)));

        // Case 2: Rollback index-v2 is a plain file instead of a directory -> MUST fail closed!
        File plainFileDbHome = tmp.newFolder("home-plainfile-db");
        writeBackupSet(plainFileDbHome, MODIFIED_FOLDER_B_CONFIG_XML, devB, httpsB);
        File plainFileRollback = new File(plainFileDbHome, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(plainFileRollback.mkdirs());
        writeBackupSet(plainFileRollback, BASE_CONFIG_XML, devA, httpsA);
        File bogusSavedDbFile = new File(plainFileRollback, ConfigBackupManager.DATABASE_V2_DIR);
        writeString(bogusSavedDbFile, "not-a-directory");
        writeManifest(plainFileRollback, true, true);
        writeString(new File(plainFileDbHome, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(plainFileDbHome));
        assertTrue("In-progress marker must survive plain-file DB state",
                ConfigBackupManager.hasUnrecoveredImport(plainFileDbHome));
        assertTrue(bogusSavedDbFile.isFile());
        assertEquals("not-a-directory", readString(bogusSavedDbFile));
        assertEquals(MODIFIED_FOLDER_B_CONFIG_XML, readString(new File(plainFileDbHome, Constants.CONFIG_FILE)));
        assertEquals(BASE_CONFIG_XML, readString(new File(plainFileRollback, Constants.CONFIG_FILE)));
        assertFalse(new File(plainFileDbHome, ConfigBackupManager.DATABASE_V2_DIR).exists());
    }

    @Test
    public void exportAndImportRejectSymlinksAndDanglingSymlinksAtRequiredFilenames() throws Exception {
        GeneratedCertKey dev = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https = generateSelfSigned(KeyFormat.EC_SEC1);
        File validSource = tmp.newFolder("symlink-valid-source");
        writeBackupSet(validSource, BASE_CONFIG_XML, dev, https);

        File externalTarget = new File(tmp.newFolder("external-target"), "real.xml");
        writeString(externalTarget, BASE_CONFIG_XML);
        Path missingTarget = new File(tmp.getRoot(), "nonexistent-symlink-target.xml").toPath();

        // 1. Export target containing a valid symlink at config.xml -> rejected & symlink preserved!
        File exportWithSymlink = tmp.newFolder("export-with-symlink");
        Path exportSymPath = new File(exportWithSymlink, Constants.CONFIG_FILE).toPath();
        Files.createSymbolicLink(exportSymPath, externalTarget.toPath());
        assertFalse(ConfigBackupManager.exportConfig(validSource, exportWithSymlink));
        assertTrue(Files.isSymbolicLink(exportSymPath));
        assertEquals(externalTarget.toPath(), Files.readSymbolicLink(exportSymPath));

        // 2. Export target containing a dangling symlink at config.xml -> rejected & dangling symlink preserved!
        File exportWithDangling = tmp.newFolder("export-with-dangling");
        Path exportDanglingPath = new File(exportWithDangling, Constants.CONFIG_FILE).toPath();
        Files.createSymbolicLink(exportDanglingPath, missingTarget);
        assertFalse(ConfigBackupManager.exportConfig(validSource, exportWithDangling));
        assertTrue(Files.isSymbolicLink(exportDanglingPath));
        assertEquals(missingTarget, Files.readSymbolicLink(exportDanglingPath));

        // 3. Import home containing a valid symlink or dangling symlink at config.xml -> rejected & preserved!
        File homeWithSymlink = tmp.newFolder("home-with-symlink");
        Path homeSymPath = new File(homeWithSymlink, Constants.CONFIG_FILE).toPath();
        Files.createSymbolicLink(homeSymPath, externalTarget.toPath());
        assertFalse(ConfigBackupManager.importConfig(homeWithSymlink, validSource));
        assertTrue(Files.isSymbolicLink(homeSymPath));

        File homeWithDangling = tmp.newFolder("home-with-dangling");
        Path homeDanglingPath = new File(homeWithDangling, Constants.CONFIG_FILE).toPath();
        Files.createSymbolicLink(homeDanglingPath, missingTarget);
        assertFalse(ConfigBackupManager.importConfig(homeWithDangling, validSource));
        assertTrue(Files.isSymbolicLink(homeDanglingPath));

        // 4. Backup source directory containing a symlinked config.xml -> rejected by validation!
        File symlinkBackup = tmp.newFolder("backup-with-symlink");
        writeBackupSet(symlinkBackup, BASE_CONFIG_XML, dev, https);
        assertTrue(new File(symlinkBackup, Constants.CONFIG_FILE).delete());
        Files.createSymbolicLink(new File(symlinkBackup, Constants.CONFIG_FILE).toPath(), externalTarget.toPath());
        assertFalse(ConfigBackupManager.isValidBackupSet(symlinkBackup));
        assertFalse(ConfigBackupManager.importConfig(tmp.newFolder("fresh-home-sym"), symlinkBackup));

        // 5. Writable, searchable, NON-LISTABLE (chmod 0300) directory containing a dangling symlink ->
        // probeEntryNoFollow still detects SYMLINK via lstat without parent.list() and exportConfig refuses!
        File nonListableDir = tmp.newFolder("export-non-listable");
        Path nonListableDangling = new File(nonListableDir, Constants.CONFIG_FILE).toPath();
        Files.createSymbolicLink(nonListableDangling, missingTarget);
        assertTrue(nonListableDir.setReadable(false));
        try {
            assertEquals(ConfigBackupManager.EntryKind.SYMLINK,
                    ConfigBackupManager.probeEntryNoFollow(nonListableDangling.toFile()));
            assertFalse(ConfigBackupManager.exportConfig(validSource, nonListableDir));
            assertTrue(Files.isSymbolicLink(nonListableDangling));
            assertEquals(missingTarget, Files.readSymbolicLink(nonListableDangling));
        } finally {
            nonListableDir.setReadable(true);
        }
    }

    @Test
    public void cleanupDeleteTreeNeverDescendsIntoDirectorySymlinks() throws Exception {
        File preciousDir = tmp.newFolder("precious-external-dir");
        File preciousFile = createSentinelFile(preciousDir, "precious.txt", "must-survive");

        File home = tmp.newFolder("home-cleanup-symlink");
        File stagingDir = new File(home, ConfigBackupManager.IMPORT_STAGING_DIR);
        assertTrue(stagingDir.mkdirs());
        Path stagingLink = new File(stagingDir, "linked-dir").toPath();
        Files.createSymbolicLink(stagingLink, preciousDir.toPath());
        File nestedSubdir = new File(stagingDir, "nested/sub");
        createSentinelFile(nestedSubdir, "temp.txt", "disposable");
        Path nestedLink = new File(nestedSubdir, "nested-link").toPath();
        Files.createSymbolicLink(nestedLink, preciousDir.toPath());

        File rollbackDir = new File(home, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rollbackDir.mkdirs());
        Path rollbackLink = new File(rollbackDir, "linked-dir").toPath();
        Files.createSymbolicLink(rollbackLink, preciousDir.toPath());

        Path restoreTmpLink = new File(home, ConfigBackupManager.RESTORE_TMP_PREFIX + Constants.CONFIG_FILE).toPath();
        Files.createSymbolicLink(restoreTmpLink, preciousDir.toPath());

        // Trigger no-marker cleanup via recoverInterruptedImport -> symlinks & containing trees
        // removed completely via SecureDirectoryStream while external target directory survives!
        assertEquals(ConfigBackupManager.RecoveryResult.NONE_NEEDED,
                ConfigBackupManager.recoverInterruptedImport(home));
        assertFalse(Files.exists(stagingLink, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(nestedLink, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(rollbackLink, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(restoreTmpLink, LinkOption.NOFOLLOW_LINKS));
        assertFalse("Staging directory tree must be removed", stagingDir.exists());
        assertFalse("Rollback directory tree must be removed", rollbackDir.exists());
        assertTrue("Linked external directory must survive cleanup", preciousDir.isDirectory());
        assertEquals("must-survive", readString(preciousFile));

        // When SecureDirectoryStream is unavailable (allowSecureDirStream == false), deleteTree
        // refuses pathname-based recursive traversal on non-empty directories, while still allowing
        // single-entry unlink of symlinks and non-recursive rmdir of empty directories.
        File nonEmptyNoSds = tmp.newFolder("no-sds-non-empty");
        File innerFile = createSentinelFile(nonEmptyNoSds, "keep.txt", "keep");
        Path innerLink = new File(nonEmptyNoSds, "link").toPath();
        Files.createSymbolicLink(innerLink, preciousDir.toPath());
        ConfigBackupManager.deleteTree(nonEmptyNoSds, false);
        assertTrue("Non-empty dir must not be recursively deleted without SecureDirectoryStream",
                nonEmptyNoSds.isDirectory());
        assertTrue(innerFile.isFile());
        assertTrue(Files.isSymbolicLink(innerLink));
        assertEquals("must-survive", readString(preciousFile));

        ConfigBackupManager.deleteTree(innerLink.toFile(), false);
        assertFalse(Files.exists(innerLink, LinkOption.NOFOLLOW_LINKS));
        assertEquals("must-survive", readString(preciousFile));

        File emptyNoSds = tmp.newFolder("no-sds-empty");
        ConfigBackupManager.deleteTree(emptyNoSds, false);
        assertFalse(emptyNoSds.exists());
    }

    @Test
    public void directoryMoveFailsOnDestinationCollisionDuringRollbackAndPreservesBothDirectories() throws Exception {
        // Direct DEFAULT_FILE_OPS.move check: directory -> populated directory must fail and preserve both!
        File srcDir = tmp.newFolder("move-src-db");
        File srcFile = createSentinelFile(srcDir, "saved.db", "saved-contents");
        File destDir = tmp.newFolder("move-dest-db");
        File destFile = createSentinelFile(destDir, "live.db", "live-contents");

        assertFalse(ConfigBackupManager.DEFAULT_FILE_OPS.move(srcDir, destDir));
        assertEquals("saved-contents", readString(srcFile));
        assertEquals("live-contents", readString(destFile));

        // Direct DEFAULT_FILE_OPS.move check: directory -> EMPTY colliding directory MUST ALSO fail atomically!
        File srcDir2 = tmp.newFolder("move-src-db-empty-collision");
        File srcFile2 = createSentinelFile(srcDir2, "saved2.db", "saved2-contents");
        File emptyDestDir = tmp.newFolder("move-empty-dest-db");
        assertFalse("Directory move must not replace an existing empty directory",
                ConfigBackupManager.DEFAULT_FILE_OPS.move(srcDir2, emptyDestDir));
        assertEquals("saved2-contents", readString(srcFile2));
        assertTrue(emptyDestDir.isDirectory());
        assertEquals(0, emptyDestDir.list().length);

        // Race check inside rollbackTransaction: live index-v2 appears (even empty!) right before move!
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);

        File home = tmp.newFolder("home-db-race");
        File rollbackDir = new File(home, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rollbackDir.mkdirs());
        writeBackupSet(rollbackDir, BASE_CONFIG_XML, devA, httpsA);
        File savedDbFile = createSentinelFile(
                new File(rollbackDir, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "rollback-db-data");
        writeManifest(rollbackDir, true, true);
        writeString(new File(home, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");
        writeString(new File(home, Constants.CONFIG_FILE), MODIFIED_FOLDER_B_CONFIG_XML);
        writeString(new File(home, Constants.PUBLIC_KEY_FILE), devB.certPem);

        final File racedLiveDbDir = new File(home, ConfigBackupManager.DATABASE_V2_DIR);
        final File[] racedLiveDbFile = new File[1];
        ConfigBackupManager.ClaimProgressHook racePopulatedBeforeMkdir = new ConfigBackupManager.ClaimProgressHook() {
            @Override
            public void beforeRootMkdir(File savedDb, File liveDb, File claimMarker) {
                if (liveDb.equals(racedLiveDbDir)) {
                    try {
                        racedLiveDbFile[0] = createSentinelFile(racedLiveDbDir, "live.db", "raced-live-data");
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            }

            @Override
            public void afterRootMkdirBeforeClaimedWrite(File savedDb, File liveDb, File claimMarker) {
                fail("liveDb creation must fail when populated directory appears before mkdir");
            }
        };

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(
                        home, ConfigBackupManager.DEFAULT_FILE_OPS, racePopulatedBeforeMkdir));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(home));
        assertFalse(new File(rollbackDir,
                ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR).exists());
        assertEquals("rollback-db-data", readString(savedDbFile));
        assertEquals("raced-live-data", readString(racedLiveDbFile[0]));
    }

    @Test
    public void markerAndCopyWritesRefusePreExistingSymlinkWithoutTruncatingTarget() throws Exception {
        File preciousFile = new File(tmp.newFolder("precious-marker-target"), "secret.txt");
        writeString(preciousFile, "precious-untouched-content");

        File dir = tmp.newFolder("marker-symlink-dir");
        File targetMarker = new File(dir, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER);
        Path symlinkTmp = new File(dir, ".import-in-progress.tmp").toPath();
        Files.createSymbolicLink(symlinkTmp, preciousFile.toPath());

        // Exclusive temp creation MUST fail without following or truncating the symlink target!
        try {
            ConfigBackupManager.writeAtomicBytesWithTemp(
                    targetMarker, symlinkTmp.toFile(), "1".getBytes(StandardCharsets.UTF_8));
            fail("Expected writeAtomicBytesWithTemp to reject pre-existing temp symlink");
        } catch (IOException expected) {
            // Expected rejection.
        }
        assertEquals("precious-untouched-content", readString(preciousFile));
        assertTrue(Files.isSymbolicLink(symlinkTmp));
        assertFalse(targetMarker.exists());

        // Exclusive copyFile MUST ALSO fail without truncating a pre-existing symlink at dest!
        File sourceFile = new File(dir, "src.txt");
        writeString(sourceFile, "overwrite-attempt");
        Path copyDestSymlink = new File(dir, "dest-link.txt").toPath();
        Files.createSymbolicLink(copyDestSymlink, preciousFile.toPath());
        try {
            ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(sourceFile, copyDestSymlink.toFile());
            fail("Expected copyFile to reject pre-existing destination symlink");
        } catch (IOException expected) {
            // Expected rejection.
        }
        assertEquals("precious-untouched-content", readString(preciousFile));
        assertTrue(Files.isSymbolicLink(copyDestSymlink));
    }

    @Test
    public void interruptedDatabaseRestoreResumesAfterClaimAfterFirstChildAndAfterLink() throws Exception {
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);

        // Case 1: Real interruption right AFTER liveDb.mkdir() and BEFORE state=claimed is written.
        // Because state=claiming is persisted before liveDb.mkdir(), restarting recovery recognizes
        // its own empty liveDb, pins root_key into state=claimed, and completes restoration.
        File homeAfterMkdir = tmp.newFolder("home-resume-after-mkdir");
        File rbAfterMkdir = new File(homeAfterMkdir, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbAfterMkdir.mkdirs());
        writeBackupSet(rbAfterMkdir, BASE_CONFIG_XML, devA, httpsA);
        createSentinelFile(new File(rbAfterMkdir, ConfigBackupManager.DATABASE_V2_DIR), "first.db", "first-bytes");
        createSentinelFile(new File(rbAfterMkdir, ConfigBackupManager.DATABASE_V2_DIR), "second.db", "second-bytes");
        writeManifest(rbAfterMkdir, true, true);
        writeString(new File(homeAfterMkdir, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");
        writeString(new File(homeAfterMkdir, Constants.CONFIG_FILE), MODIFIED_FOLDER_B_CONFIG_XML);
        writeString(new File(homeAfterMkdir, Constants.PUBLIC_KEY_FILE), devB.certPem);

        final RuntimeException simulatedCrash = new RuntimeException("Simulated process death right after mkdir");
        ConfigBackupManager.ClaimProgressHook crashAfterMkdir = new ConfigBackupManager.ClaimProgressHook() {
            @Override
            public void beforeRootMkdir(File savedDb, File liveDb, File claimMarker) {
            }

            @Override
            public void afterRootMkdirBeforeClaimedWrite(File savedDb, File liveDb, File claimMarker) {
                throw simulatedCrash;
            }
        };
        try {
            ConfigBackupManager.recoverInterruptedImport(
                    homeAfterMkdir, ConfigBackupManager.DEFAULT_FILE_OPS, crashAfterMkdir);
            fail("Expected simulated crash right after liveDb.mkdir()");
        } catch (RuntimeException caught) {
            assertEquals(simulatedCrash, caught);
        }
        File liveDbAfterMkdir = new File(homeAfterMkdir, ConfigBackupManager.DATABASE_V2_DIR);
        File claimAfterMkdir = new File(
                rbAfterMkdir, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue("liveDb must exist as empty dir at crash point",
                liveDbAfterMkdir.isDirectory() && liveDbAfterMkdir.list().length == 0);
        assertTrue("state=claiming marker must exist before liveDb.mkdir()", claimAfterMkdir.isFile());
        assertTrue(readString(claimAfterMkdir).contains("state=claiming"));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(homeAfterMkdir));

        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(homeAfterMkdir));
        assertFalse(ConfigBackupManager.hasUnrecoveredImport(homeAfterMkdir));
        assertFalse(rbAfterMkdir.exists());
        assertTrue("Restored liveDb must be promoted to writable after recovery", liveDbAfterMkdir.canWrite());
        assertEquals("first-bytes", readString(new File(liveDbAfterMkdir, "first.db")));
        assertEquals("second-bytes", readString(new File(liveDbAfterMkdir, "second.db")));

        // Case 2: Unrelated pre-existing EMPTY liveDb with NO claim marker -> MUST fail closed!
        File homeUnrelatedEmpty = tmp.newFolder("home-unrelated-empty-live");
        File rbUnrelatedEmpty = new File(homeUnrelatedEmpty, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbUnrelatedEmpty.mkdirs());
        writeBackupSet(rbUnrelatedEmpty, BASE_CONFIG_XML, devA, httpsA);
        File savedUnrelatedFile = createSentinelFile(
                new File(rbUnrelatedEmpty, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "saved-bytes");
        writeManifest(rbUnrelatedEmpty, true, true);
        File unrelatedEmptyLive = new File(homeUnrelatedEmpty, ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue(unrelatedEmptyLive.mkdir());
        writeString(new File(homeUnrelatedEmpty, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeUnrelatedEmpty));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(homeUnrelatedEmpty));
        assertEquals("saved-bytes", readString(savedUnrelatedFile));
        assertTrue(unrelatedEmptyLive.isDirectory() && unrelatedEmptyLive.list().length == 0);

        // Case 3: Unrelated EMPTY liveDb created concurrently AFTER state=claiming and BEFORE mkdir(0500) ->
        // Fresh claim NEVER re-probes and skips mkdir; atomic mkdir fails with EEXIST, claiming marker is
        // cleaned up, BOTH dirs preserved, and retry STILL fails!
        File homeConcurrentEmpty = tmp.newFolder("home-concurrent-empty-live");
        File rbConcurrentEmpty = new File(homeConcurrentEmpty, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbConcurrentEmpty.mkdirs());
        writeBackupSet(rbConcurrentEmpty, BASE_CONFIG_XML, devA, httpsA);
        File savedConcFile = createSentinelFile(
                new File(rbConcurrentEmpty, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "conc-saved");
        writeManifest(rbConcurrentEmpty, true, true);
        writeString(new File(homeConcurrentEmpty, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        ConfigBackupManager.ClaimProgressHook createEmptyLiveBeforeMkdir = new ConfigBackupManager.ClaimProgressHook() {
            @Override
            public void beforeRootMkdir(File savedDb, File liveDb, File claimMarker) {
                assertTrue("Expected state=claiming before root mkdir", claimMarker.isFile());
                assertTrue(liveDb.mkdir());
            }

            @Override
            public void afterRootMkdirBeforeClaimedWrite(File savedDb, File liveDb, File claimMarker) {
                fail("liveDb mkdir must fail when concurrent empty directory appears");
            }
        };
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(
                        homeConcurrentEmpty, ConfigBackupManager.DEFAULT_FILE_OPS, createEmptyLiveBeforeMkdir));
        File concClaim = new File(
                rbConcurrentEmpty, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR);
        assertFalse("Claim marker must be removed when mkdir(2) collides", concClaim.exists());
        assertEquals("conc-saved", readString(savedConcFile));
        File concLiveDb = new File(homeConcurrentEmpty, ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue(concLiveDb.isDirectory() && concLiveDb.list().length == 0);
        // Subsequent retry must also reject the unrelated empty liveDb!
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeConcurrentEmpty));

        // Case 3b: On retry in state=claiming, an unrelated ordinary empty directory (0700/0755, NOT
        // our read-only 0500 claiming mode) MUST be rejected without adopting or moving saved files!
        File homeClaimingUnrelatedEmpty = tmp.newFolder("home-claiming-unrelated-empty");
        File rbClaimingUnrelated = new File(homeClaimingUnrelatedEmpty, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbClaimingUnrelated.mkdirs());
        writeBackupSet(rbClaimingUnrelated, BASE_CONFIG_XML, devA, httpsA);
        File savedUnrelRetry = createSentinelFile(
                new File(rbClaimingUnrelated, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "retry-saved");
        File normalEmptyLive = new File(homeClaimingUnrelatedEmpty, ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue(normalEmptyLive.mkdir());
        writeManifest(rbClaimingUnrelated, true, true);
        writeString(
                new File(rbClaimingUnrelated, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(false, null, null, null));
        writeString(new File(homeClaimingUnrelatedEmpty, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeClaimingUnrelatedEmpty));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(homeClaimingUnrelatedEmpty));
        assertEquals("retry-saved", readString(savedUnrelRetry));
        assertTrue(normalEmptyLive.isDirectory() && normalEmptyLive.list().length == 0);

        // Case 3c: Replacement directory swapped in AFTER mkdir(0500) succeeds and BEFORE inode
        // pinning -> candidate validation MUST reject the ordinary 0700/0755 replacement without
        // journaling its inode or moving any saved files, and retry must continue failing!
        File homePostMkdirSwap = tmp.newFolder("home-post-mkdir-swap");
        File rbPostMkdirSwap = new File(homePostMkdirSwap, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbPostMkdirSwap.mkdirs());
        writeBackupSet(rbPostMkdirSwap, BASE_CONFIG_XML, devA, httpsA);
        File savedPostSwap = createSentinelFile(
                new File(rbPostMkdirSwap, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "post-swap-saved");
        writeManifest(rbPostMkdirSwap, true, true);
        writeString(new File(homePostMkdirSwap, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        ConfigBackupManager.ClaimProgressHook swapToOrdinaryDirAfterMkdir = new ConfigBackupManager.ClaimProgressHook() {
            @Override
            public void beforeRootMkdir(File savedDb, File liveDb, File claimMarker) {
            }

            @Override
            public void afterRootMkdirBeforeClaimedWrite(File savedDb, File liveDb, File claimMarker) {
                assertTrue("Expected empty 0500 dir to delete cleanly", liveDb.delete());
                assertTrue("Create ordinary replacement directory", liveDb.mkdir());
            }
        };
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(
                        homePostMkdirSwap, ConfigBackupManager.DEFAULT_FILE_OPS, swapToOrdinaryDirAfterMkdir));
        File postSwapClaim = new File(
                rbPostMkdirSwap, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue(postSwapClaim.isFile());
        assertTrue("Replacement directory inode must NOT be pinned into state=claimed",
                readString(postSwapClaim).contains("state=claiming"));
        assertFalse(readString(postSwapClaim).contains("state=claimed"));
        assertEquals("post-swap-saved", readString(savedPostSwap));
        File postSwapLive = new File(homePostMkdirSwap, ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue(postSwapLive.isDirectory() && postSwapLive.list().length == 0);
        // Subsequent retry must also reject the ordinary replacement directory!
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homePostMkdirSwap));
        assertEquals("post-swap-saved", readString(savedPostSwap));

        // Case 3d: Special-bit modes (setgid 02500 and sticky 01500) share the 9 rwx bits of 0500
        // but MUST be rejected by exact 12-bit Unix mode verification!
        for (int specialMode : new int[]{02500, 01500}) {
            String octal = Integer.toOctalString(specialMode);
            File homeSpecial = tmp.newFolder("home-claiming-mode-" + octal);
            File rbSpecial = new File(homeSpecial, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
            assertTrue(rbSpecial.mkdirs());
            writeBackupSet(rbSpecial, BASE_CONFIG_XML, devA, httpsA);
            File savedSpecial = createSentinelFile(
                    new File(rbSpecial, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "special-saved-" + octal);
            File specialLive = new File(homeSpecial, ConfigBackupManager.DATABASE_V2_DIR);
            assertTrue(ConfigBackupManager.createClaimingDirectoryNoReplace(specialLive));
            int rc = new ProcessBuilder("chmod", octal, specialLive.getPath()).start().waitFor();
            assertEquals("chmod " + octal + " must succeed on test filesystem", 0, rc);
            int actualMode = ((Number) Files.getAttribute(
                    specialLive.toPath(), "unix:mode", LinkOption.NOFOLLOW_LINKS)).intValue() & 07777;
            assertEquals("Expected exact special-bit mode 0" + octal, specialMode, actualMode);

            writeManifest(rbSpecial, true, true);
            writeString(
                    new File(rbSpecial, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                    ConfigBackupManager.formatDbRestoreClaimForTest(false, null, null, null));
            writeString(new File(homeSpecial, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

            assertEquals("Mode 0" + octal + " must be rejected as non-0500",
                    ConfigBackupManager.RecoveryResult.FAILED,
                    ConfigBackupManager.recoverInterruptedImport(homeSpecial));
            assertTrue(ConfigBackupManager.hasUnrecoveredImport(homeSpecial));
            assertEquals("special-saved-" + octal, readString(savedSpecial));
            assertTrue(specialLive.isDirectory() && specialLive.list().length == 0);
        }

        // Case 4: Populated liveDb under state=claiming AND swapped-inode liveDb under state=claimed -> FAIL!
        File homeClaimingPopulated = tmp.newFolder("home-claiming-populated");
        File rbClaimingPop = new File(homeClaimingPopulated, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbClaimingPop.mkdirs());
        writeBackupSet(rbClaimingPop, BASE_CONFIG_XML, devA, httpsA);
        File savedPop = createSentinelFile(
                new File(rbClaimingPop, ConfigBackupManager.DATABASE_V2_DIR), "saved.db", "saved-pop");
        File livePop = createSentinelFile(
                new File(homeClaimingPopulated, ConfigBackupManager.DATABASE_V2_DIR), "other.db", "live-pop");
        writeManifest(rbClaimingPop, true, true);
        writeString(
                new File(rbClaimingPop, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(false, null, null, null));
        writeString(new File(homeClaimingPopulated, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeClaimingPopulated));
        assertEquals("saved-pop", readString(savedPop));
        assertEquals("live-pop", readString(livePop));

        // Replace claim with state=claimed pointing at a DIFFERENT directory's inode -> MUST FAIL!
        File unrelatedDir = tmp.newFolder("unrelated-dir-for-key");
        String wrongRootKey = ConfigBackupManager.readDirectoryKeyNoFollow(unrelatedDir);
        writeString(
                new File(rbClaimingPop, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(true, wrongRootKey, null, null));
        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeClaimingPopulated));
        assertEquals("saved-pop", readString(savedPop));
        assertEquals("live-pop", readString(livePop));

        // Case 5: Interrupted after first child moved AND between link/unlink on another child!
        File homeAfterFirst = tmp.newFolder("home-resume-after-first");
        File rbAfterFirst = new File(homeAfterFirst, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbAfterFirst.mkdirs());
        writeBackupSet(rbAfterFirst, BASE_CONFIG_XML, devA, httpsA);
        File rbDbDir = new File(rbAfterFirst, ConfigBackupManager.DATABASE_V2_DIR);
        File liveDbDir = new File(homeAfterFirst, ConfigBackupManager.DATABASE_V2_DIR);
        createSentinelFile(liveDbDir, "first.db", "first-already-moved");
        createSentinelFile(rbDbDir, "second.db", "second-still-in-rollback");
        File dupInRb = createSentinelFile(rbDbDir, "linked.db", "hardlinked-mid-step");
        Files.createLink(new File(liveDbDir, "linked.db").toPath(), dupInRb.toPath());
        writeManifest(rbAfterFirst, true, true);
        String liveRootKey = ConfigBackupManager.readDirectoryKeyNoFollow(liveDbDir);
        writeString(
                new File(rbAfterFirst, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(true, liveRootKey, null, null));
        writeString(new File(homeAfterFirst, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(homeAfterFirst));
        assertFalse(ConfigBackupManager.hasUnrecoveredImport(homeAfterFirst));
        assertFalse(rbAfterFirst.exists());
        assertEquals("first-already-moved", readString(new File(liveDbDir, "first.db")));
        assertEquals("second-still-in-rollback", readString(new File(liveDbDir, "second.db")));
        assertEquals("hardlinked-mid-step", readString(new File(liveDbDir, "linked.db")));

        // Case 6: Distinct colliding child file at destination during claimed restore -> fails closed, preserves BOTH!
        File homeChildCollide = tmp.newFolder("home-resume-child-collide");
        File rbChildCollide = new File(homeChildCollide, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbChildCollide.mkdirs());
        writeBackupSet(rbChildCollide, BASE_CONFIG_XML, devA, httpsA);
        File rbCollFile = createSentinelFile(
                new File(rbChildCollide, ConfigBackupManager.DATABASE_V2_DIR), "conflict.db", "rollback-version");
        File liveCollDir = new File(homeChildCollide, ConfigBackupManager.DATABASE_V2_DIR);
        File liveCollFile = createSentinelFile(liveCollDir, "conflict.db", "distinct-live-version");
        writeManifest(rbChildCollide, true, true);
        String collRootKey = ConfigBackupManager.readDirectoryKeyNoFollow(liveCollDir);
        writeString(
                new File(rbChildCollide, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(true, collRootKey, null, null));
        writeString(new File(homeChildCollide, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeChildCollide));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(homeChildCollide));
        assertEquals("rollback-version", readString(rbCollFile));
        assertEquals("distinct-live-version", readString(liveCollFile));
    }

    @Test
    public void databaseRestoreRejectsDistinctChildDirectoryMergeAndResumesClaimedChildDirectory() throws Exception {
        GeneratedCertKey devA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey httpsA = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey devB = generateSelfSigned(KeyFormat.EC_SEC1);

        // Case 1: Unclaimed pre-existing child directory with DISJOINT filenames -> MUST fail without merging!
        File homeDisjointSub = tmp.newFolder("home-disjoint-subdir-collision");
        File rbDisjointSub = new File(homeDisjointSub, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbDisjointSub.mkdirs());
        writeBackupSet(rbDisjointSub, BASE_CONFIG_XML, devA, httpsA);
        File savedSubFile = createSentinelFile(
                new File(new File(rbDisjointSub, ConfigBackupManager.DATABASE_V2_DIR), "sub"),
                "saved.db",
                "rollback-sub-data");
        File liveRoot = new File(homeDisjointSub, ConfigBackupManager.DATABASE_V2_DIR);
        File liveSubFile = createSentinelFile(new File(liveRoot, "sub"), "other.db", "distinct-live-sub-data");
        writeManifest(rbDisjointSub, true, true);
        // Root liveDb is claimed, but child directory "sub" is NOT recorded as claimed by this restore.
        String disjointRootKey = ConfigBackupManager.readDirectoryKeyNoFollow(liveRoot);
        writeString(
                new File(rbDisjointSub, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(true, disjointRootKey, null, Collections.emptyMap()));
        writeString(new File(homeDisjointSub, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");
        writeString(new File(homeDisjointSub, Constants.CONFIG_FILE), MODIFIED_FOLDER_B_CONFIG_XML);
        writeString(new File(homeDisjointSub, Constants.PUBLIC_KEY_FILE), devB.certPem);

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeDisjointSub));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(homeDisjointSub));
        assertEquals("rollback-sub-data", readString(savedSubFile));
        assertEquals("distinct-live-sub-data", readString(liveSubFile));
        assertFalse("Saved child file must not be merged into distinct destination subdirectory",
                new File(new File(liveRoot, "sub"), "saved.db").exists());
        assertEquals("Preflight must reject before modifying config.xml",
                MODIFIED_FOLDER_B_CONFIG_XML, readString(new File(homeDisjointSub, Constants.CONFIG_FILE)));

        // Case 2: Unclaimed EMPTY pre-existing child directory -> MUST ALSO fail without merging!
        File homeEmptySub = tmp.newFolder("home-empty-subdir-collision");
        File rbEmptySub = new File(homeEmptySub, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbEmptySub.mkdirs());
        writeBackupSet(rbEmptySub, BASE_CONFIG_XML, devA, httpsA);
        File savedEmptySubFile = createSentinelFile(
                new File(new File(rbEmptySub, ConfigBackupManager.DATABASE_V2_DIR), "sub"),
                "saved.db",
                "rollback-only");
        File liveRootEmptySub = new File(homeEmptySub, ConfigBackupManager.DATABASE_V2_DIR);
        File liveUnclaimedEmptySub = new File(liveRootEmptySub, "sub");
        assertTrue(liveUnclaimedEmptySub.mkdirs());
        writeManifest(rbEmptySub, true, true);
        String emptySubRootKey = ConfigBackupManager.readDirectoryKeyNoFollow(liveRootEmptySub);
        writeString(
                new File(rbEmptySub, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(true, emptySubRootKey, null, Collections.emptyMap()));
        writeString(new File(homeEmptySub, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeEmptySub));
        assertEquals("rollback-only", readString(savedEmptySubFile));
        assertTrue(liveUnclaimedEmptySub.isDirectory() && liveUnclaimedEmptySub.list().length == 0);

        // Case 3: Claimed child directory interrupted mid-restore (subdir key recorded) -> RECOVERS cleanly!
        File homeClaimedSub = tmp.newFolder("home-claimed-subdir-resume");
        File rbClaimedSub = new File(homeClaimedSub, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbClaimedSub.mkdirs());
        writeBackupSet(rbClaimedSub, BASE_CONFIG_XML, devA, httpsA);
        createSentinelFile(
                new File(new File(rbClaimedSub, ConfigBackupManager.DATABASE_V2_DIR), "sub"),
                "b.db",
                "from-rollback");
        File liveRootClaimedSub = new File(homeClaimedSub, ConfigBackupManager.DATABASE_V2_DIR);
        File liveClaimedSubDir = new File(liveRootClaimedSub, "sub");
        createSentinelFile(liveClaimedSubDir, "a.db", "already-moved");
        writeManifest(rbClaimedSub, true, true);
        Map<String, String> claimedSubdirs = new LinkedHashMap<>();
        claimedSubdirs.put("sub", ConfigBackupManager.readDirectoryKeyNoFollow(liveClaimedSubDir));
        writeString(
                new File(rbClaimedSub, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(
                        true,
                        ConfigBackupManager.readDirectoryKeyNoFollow(liveRootClaimedSub),
                        null,
                        claimedSubdirs));
        writeString(new File(homeClaimedSub, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(homeClaimedSub));
        assertFalse(ConfigBackupManager.hasUnrecoveredImport(homeClaimedSub));
        assertFalse(rbClaimedSub.exists());
        assertEquals("already-moved", readString(new File(liveClaimedSubDir, "a.db")));
        assertEquals("from-rollback", readString(new File(liveClaimedSubDir, "b.db")));

        // Case 4: Unrelated ordinary empty child directory (0700/0755, NOT 0500 claiming mode) under
        // claiming_subdir=sub -> MUST fail closed without adopting it!
        File homeClaimingSubUnrelated = tmp.newFolder("home-claiming-subdir-unrelated");
        File rbClaimingSubUnrel = new File(homeClaimingSubUnrelated, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbClaimingSubUnrel.mkdirs());
        writeBackupSet(rbClaimingSubUnrel, BASE_CONFIG_XML, devA, httpsA);
        File savedSubUnrel = createSentinelFile(
                new File(new File(rbClaimingSubUnrel, ConfigBackupManager.DATABASE_V2_DIR), "sub"),
                "c.db",
                "keep-in-rollback");
        File liveRootUnrelSub = new File(homeClaimingSubUnrelated, ConfigBackupManager.DATABASE_V2_DIR);
        File liveNormalEmptySub = new File(liveRootUnrelSub, "sub");
        assertTrue(liveNormalEmptySub.mkdirs());
        writeManifest(rbClaimingSubUnrel, true, true);
        writeString(
                new File(rbClaimingSubUnrel, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(
                        true,
                        ConfigBackupManager.readDirectoryKeyNoFollow(liveRootUnrelSub),
                        "sub",
                        Collections.emptyMap()));
        writeString(new File(homeClaimingSubUnrelated, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.FAILED,
                ConfigBackupManager.recoverInterruptedImport(homeClaimingSubUnrelated));
        assertEquals("keep-in-rollback", readString(savedSubUnrel));
        assertTrue(liveNormalEmptySub.isDirectory() && liveNormalEmptySub.list().length == 0);

        // Case 5: Child directory interrupted right after claiming mkdir(0500) WITH multiple pending
        // siblings (aaa-sibling, mmm-claiming, zzz-sibling) -> MUST resume claiming_subdir FIRST
        // regardless of listFiles() enumeration order!
        File homeClaimingSubMulti = tmp.newFolder("home-claiming-subdir-multi-siblings");
        File rbClaimingSubMulti = new File(homeClaimingSubMulti, ConfigBackupManager.IMPORT_ROLLBACK_DIR);
        assertTrue(rbClaimingSubMulti.mkdirs());
        writeBackupSet(rbClaimingSubMulti, BASE_CONFIG_XML, devA, httpsA);
        File rbMultiDb = new File(rbClaimingSubMulti, ConfigBackupManager.DATABASE_V2_DIR);
        createSentinelFile(new File(rbMultiDb, "aaa-sibling"), "a.db", "sibling-a");
        createSentinelFile(new File(rbMultiDb, "mmm-claiming"), "m.db", "claiming-m");
        createSentinelFile(new File(rbMultiDb, "zzz-sibling"), "z.db", "sibling-z");
        File liveRootMulti = new File(homeClaimingSubMulti, ConfigBackupManager.DATABASE_V2_DIR);
        assertTrue(liveRootMulti.mkdirs());
        File liveClaimingSub = new File(liveRootMulti, "mmm-claiming");
        assertTrue(ConfigBackupManager.createClaimingDirectoryNoReplace(liveClaimingSub));
        writeManifest(rbClaimingSubMulti, true, true);
        writeString(
                new File(rbClaimingSubMulti, ConfigBackupManager.DB_RESTORE_CLAIMED_PREFIX + ConfigBackupManager.DATABASE_V2_DIR),
                ConfigBackupManager.formatDbRestoreClaimForTest(
                        true,
                        ConfigBackupManager.readDirectoryKeyNoFollow(liveRootMulti),
                        "mmm-claiming",
                        Collections.emptyMap()));
        writeString(new File(homeClaimingSubMulti, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER), "1");

        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(homeClaimingSubMulti));
        assertFalse(ConfigBackupManager.hasUnrecoveredImport(homeClaimingSubMulti));
        assertFalse(rbClaimingSubMulti.exists());
        File liveSiblingA = new File(liveRootMulti, "aaa-sibling");
        File liveSiblingZ = new File(liveRootMulti, "zzz-sibling");
        assertTrue("Restored sibling aaa-sibling must be promoted to writable", liveSiblingA.canWrite());
        assertTrue("Resumed child directory must be promoted to writable", liveClaimingSub.canWrite());
        assertTrue("Restored sibling zzz-sibling must be promoted to writable", liveSiblingZ.canWrite());
        assertEquals("sibling-a", readString(new File(liveSiblingA, "a.db")));
        assertEquals("claiming-m", readString(new File(liveClaimingSub, "m.db")));
        assertEquals("sibling-z", readString(new File(liveSiblingZ, "z.db")));
    }

    @Test
    public void consecutiveExportsAndImportsSucceedWhenSecureDirectoryStreamUnavailable() throws Exception {
        ConfigBackupManager.FileOps noSdsOps = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                ConfigBackupManager.DEFAULT_FILE_OPS.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                return ConfigBackupManager.DEFAULT_FILE_OPS.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                ConfigBackupManager.deleteTree(target, false);
            }
        };

        GeneratedCertKey dev1 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https1 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey dev2 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https2 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey dev3 = generateSelfSigned(KeyFormat.EC_SEC1);
        GeneratedCertKey https3 = generateSelfSigned(KeyFormat.EC_SEC1);

        // 1. Two consecutive exports with SecureDirectoryStream disabled.
        File exportHome = tmp.newFolder("no-sds-export-home");
        File exportDir = tmp.newFolder("no-sds-export-dir");
        writeBackupSet(exportHome, BASE_CONFIG_XML, dev1, https1);
        byte[] sha1 = ConfigBackupManager.readCertificateSha256(new File(exportHome, Constants.PUBLIC_KEY_FILE));

        assertTrue("First export must succeed without SecureDirectoryStream",
                ConfigBackupManager.exportConfig(exportHome, exportDir, noSdsOps));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        assertArrayEquals(sha1, ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE)));
        // Confirm non-recursive deletion restriction stayed in force (non-empty .export-rollback remains).
        assertTrue("Non-empty .export-rollback must not be recursively deleted without SecureDirectoryStream",
                new File(exportDir, ConfigBackupManager.EXPORT_ROLLBACK_DIR).isDirectory());

        writeBackupSet(exportHome, MODIFIED_FOLDER_B_CONFIG_XML, dev2, https2);
        byte[] sha2 = ConfigBackupManager.readCertificateSha256(new File(exportHome, Constants.PUBLIC_KEY_FILE));

        assertTrue("Second consecutive export must succeed without SecureDirectoryStream",
                ConfigBackupManager.exportConfig(exportHome, exportDir, noSdsOps));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        assertArrayEquals(sha2, ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE)));
        assertTrue(readString(new File(exportDir, Constants.CONFIG_FILE)).contains("/sync/b2"));

        // Interrupted 3rd export with SecureDirectoryStream disabled recovers to Identity 2 (NOT stale Identity 1!).
        writeBackupSet(exportHome, BASE_CONFIG_XML, dev3, https3);
        final AtomicInteger failMoves = new AtomicInteger();
        ConfigBackupManager.FileOps noSdsFail3rd = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                noSdsOps.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                if (failMoves.incrementAndGet() >= 3) {
                    return false;
                }
                return noSdsOps.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                noSdsOps.deleteRecursively(target);
            }
        };
        assertFalse(ConfigBackupManager.exportConfig(exportHome, exportDir, noSdsFail3rd));
        assertTrue(ConfigBackupManager.hasUnrecoveredExport(exportDir));
        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedExport(exportDir, noSdsOps));
        assertFalse(ConfigBackupManager.hasUnrecoveredExport(exportDir));
        assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        assertArrayEquals(sha2, ConfigBackupManager.readCertificateSha256(new File(exportDir, Constants.PUBLIC_KEY_FILE)));

        // 2. Two consecutive cross-identity imports (with index-v2 reset) with SecureDirectoryStream disabled.
        File importHome = tmp.newFolder("no-sds-import-home");
        File backup2 = tmp.newFolder("no-sds-backup-2");
        File backup3 = tmp.newFolder("no-sds-backup-3");
        writeBackupSet(importHome, BASE_CONFIG_XML, dev1, https1);
        createSentinelFile(new File(importHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "db-id-1");
        writeBackupSet(backup2, MODIFIED_FOLDER_B_CONFIG_XML, dev2, https2);
        writeBackupSet(backup3, BASE_CONFIG_XML, dev3, https3);
        byte[] sha3 = ConfigBackupManager.readCertificateSha256(new File(backup3, Constants.PUBLIC_KEY_FILE));

        assertTrue("First import must succeed without SecureDirectoryStream",
                ConfigBackupManager.importConfig(importHome, backup2, noSdsOps));
        assertTrue(ConfigBackupManager.isValidBackupSet(importHome));
        assertArrayEquals(sha2, ConfigBackupManager.readCertificateSha256(new File(importHome, Constants.PUBLIC_KEY_FILE)));
        assertFalse(new File(importHome, ConfigBackupManager.DATABASE_V2_DIR).exists());
        assertTrue("Non-empty .import-rollback must not be recursively deleted without SecureDirectoryStream",
                new File(importHome, ConfigBackupManager.IMPORT_ROLLBACK_DIR).isDirectory());

        // Simulate Syncthing creating a new index-v2 for Identity 2 before the second import.
        createSentinelFile(new File(importHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "db-id-2");
        assertTrue("Second consecutive import must succeed without SecureDirectoryStream",
                ConfigBackupManager.importConfig(importHome, backup3, noSdsOps));
        assertTrue(ConfigBackupManager.isValidBackupSet(importHome));
        assertArrayEquals(sha3, ConfigBackupManager.readCertificateSha256(new File(importHome, Constants.PUBLIC_KEY_FILE)));
        assertFalse(new File(importHome, ConfigBackupManager.DATABASE_V2_DIR).exists());

        // Interrupted 3rd import (with index-v2) recovers Identity 3 + its database from unique rollback dir!
        createSentinelFile(new File(importHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db", "db-id-3");
        final AtomicInteger failImportMoves = new AtomicInteger();
        ConfigBackupManager.FileOps noSdsFailImport3rd = new ConfigBackupManager.FileOps() {
            @Override
            public void copyFile(File source, File dest) throws IOException {
                noSdsOps.copyFile(source, dest);
            }

            @Override
            public boolean move(File source, File dest) {
                // Move 1 moves index-v2 -> rollback; moves 2..3 install first 2 files; move 4+ fail.
                if (failImportMoves.incrementAndGet() >= 4) {
                    return false;
                }
                return noSdsOps.move(source, dest);
            }

            @Override
            public void deleteRecursively(File target) {
                noSdsOps.deleteRecursively(target);
            }
        };
        assertFalse(ConfigBackupManager.importConfig(importHome, backup2, noSdsFailImport3rd));
        assertTrue(ConfigBackupManager.hasUnrecoveredImport(importHome));
        // Seed a leftover claim-temp file inside the active rollback directory and confirm
        // recovery succeeds WITHOUT pathname-based child unlinking through rollbackDir.
        String markerText = readString(new File(importHome, ConfigBackupManager.IMPORT_IN_PROGRESS_MARKER));
        String activeRollbackName = null;
        for (String line : markerText.split("\\r?\\n")) {
            if (line.startsWith("rollback_dir=")) {
                activeRollbackName = line.substring("rollback_dir=".length()).trim();
            }
        }
        assertTrue("Expected rollback_dir in .import-in-progress", activeRollbackName != null);
        File activeRollbackDir = new File(importHome, activeRollbackName);
        File claimTmpSentinel = new File(activeRollbackDir,
                ConfigBackupManager.DB_RESTORE_CLAIM_TMP_PREFIX + ConfigBackupManager.DATABASE_V2_DIR
                        + "-11111111-2222-3333-4444-555555555555");
        writeString(claimTmpSentinel, "transient-temp");

        assertEquals(ConfigBackupManager.RecoveryResult.RECOVERED,
                ConfigBackupManager.recoverInterruptedImport(importHome, noSdsOps));
        assertFalse(ConfigBackupManager.hasUnrecoveredImport(importHome));
        assertTrue(ConfigBackupManager.isValidBackupSet(importHome));
        assertArrayEquals(sha3, ConfigBackupManager.readCertificateSha256(new File(importHome, Constants.PUBLIC_KEY_FILE)));
        assertEquals("db-id-3",
                readString(new File(new File(importHome, ConfigBackupManager.DATABASE_V2_DIR), "main.db")));
        assertTrue("Claim temp inside rollback dir must not be unlinked via pathname without SecureDirectoryStream",
                claimTmpSentinel.isFile());
    }

    private static void assertXmlRejected(byte[] xmlBytes, DocumentBuilderFactory factory, String label) {
        try {
            ConfigBackupManager.validateConfigXmlBytes(xmlBytes, factory);
            fail("Expected XML validation failure for " + label);
        } catch (Exception expected) {
            // Expected rejection.
        }
    }

    private static void writeManifest(File rollbackDir, boolean originalsValid, boolean includeV2Db) throws IOException {
        String content = "version=1\n"
                + "had_files=config.xml,cert.pem,key.pem,https-cert.pem,https-key.pem\n"
                + "moved_dbs=" + (includeV2Db ? ConfigBackupManager.DATABASE_V2_DIR : "") + "\n"
                + "originals_valid=" + originalsValid + "\n";
        writeString(new File(rollbackDir, ConfigBackupManager.ROLLBACK_MANIFEST_FILE), content);
    }

    @Test
    public void ed25519KeyDerivationAndCertPairValidationMatchRfc8032AndRejectMismatch() throws Exception {
        // RFC 8032 section 7.1 TEST 1 vector
        byte[] seed1 = hexToBytes("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        byte[] expectedPub1 = hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        assertArrayEquals(expectedPub1, ConfigBackupManager.deriveEd25519PublicKey(seed1));

        // RFC 8032 section 7.1 TEST 2 vector (different key pair)
        byte[] seed2 = hexToBytes("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb");
        byte[] expectedPub2 = hexToBytes("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
        assertArrayEquals(expectedPub2, ConfigBackupManager.deriveEd25519PublicKey(seed2));

        GeneratedCertKey edPair1 = generateEd25519CertKey(seed1, expectedPub1);
        GeneratedCertKey edPair2 = generateEd25519CertKey(seed2, expectedPub2);
        GeneratedCertKey httpsEc = generateSelfSigned(KeyFormat.EC_SEC1);

        File dir = tmp.newFolder("ed25519-valid");
        writeBackupSet(dir, BASE_CONFIG_XML, edPair1, httpsEc);
        ConfigBackupManager.ValidationResult ok = ConfigBackupManager.validateBackupSet(dir);
        assertTrue("Expected Ed25519 + ECDSA backup set to validate, got: " + ok.error, ok.valid);

        // Replace key.pem with a different Ed25519 private key -> must fail!
        writeString(new File(dir, Constants.PRIVATE_KEY_FILE), edPair2.keyPem);
        assertFalse(ConfigBackupManager.isValidBackupSet(dir));
    }

    private static GeneratedCertKey generateEd25519CertKey(byte[] seed32, byte[] pubKey32) throws Exception {
        byte[] edOid = new byte[]{0x06, 0x03, 0x2b, 0x65, 0x70};
        byte[] algId = derTlv(0x30, edOid);
        byte[] spki = derTlv(0x30, concat(algId, derTlv(0x03, concat(new byte[]{0x00}, pubKey32))));

        byte[] serialBytes = new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray();
        byte[] serialTlv = derTlv(0x02, serialBytes);
        byte[] cnAttr = derTlv(0x30, concat(
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x03},
                derTlv(0x0c, "syncthing".getBytes(StandardCharsets.UTF_8))));
        byte[] name = derTlv(0x30, derTlv(0x31, cnAttr));
        byte[] validity = derTlv(0x30, concat(
                derTlv(0x17, "250101000000Z".getBytes(StandardCharsets.US_ASCII)),
                derTlv(0x17, "450101000000Z".getBytes(StandardCharsets.US_ASCII))));
        byte[] versionTlv = derTlv(0xA0, derTlv(0x02, new byte[]{0x02}));
        byte[] tbs = derTlv(0x30, concat(versionTlv, serialTlv, algId, name, validity, name, spki));
        byte[] dummySig = new byte[64];
        byte[] sigBitString = derTlv(0x03, concat(new byte[]{0x00}, dummySig));
        byte[] certDer = derTlv(0x30, concat(tbs, algId, sigBitString));

        byte[] pkcs8 = derTlv(0x30, concat(
                new byte[]{0x02, 0x01, 0x00},
                algId,
                derTlv(0x04, derTlv(0x04, seed32))));
        return new GeneratedCertKey(toPem("CERTIFICATE", certDer), toPem("PRIVATE KEY", pkcs8));
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ---- Pure-Java X.509 self-signed cert & PEM key fixture generator (no external binaries) ----

    private static GeneratedCertKey generateSelfSigned(KeyFormat format) throws Exception {
        KeyPair kp;
        boolean isEc = (format == KeyFormat.EC_SEC1 || format == KeyFormat.EC_PKCS8);
        if (isEc) {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp384r1"), new SecureRandom());
            kp = kpg.generateKeyPair();
        } else {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048, new SecureRandom());
            kp = kpg.generateKeyPair();
        }

        byte[] certDer = buildSelfSignedX509Der(kp, isEc);
        String certPem = toPem("CERTIFICATE", certDer);

        byte[] pkcs8 = kp.getPrivate().getEncoded();
        String keyPem;
        switch (format) {
            case EC_PKCS8:
            case RSA_PKCS8:
                keyPem = toPem("PRIVATE KEY", pkcs8);
                break;
            case RSA_PKCS1:
                keyPem = toPem("RSA PRIVATE KEY", unwrapPkcs8PrivateKeyOctet(pkcs8));
                break;
            case EC_SEC1:
                keyPem = toPem("EC PRIVATE KEY", convertEcPkcs8ToSec1(pkcs8));
                break;
            default:
                throw new IllegalArgumentException("Unknown format: " + format);
        }
        return new GeneratedCertKey(certPem, keyPem);
    }

    private static byte[] buildSelfSignedX509Der(KeyPair kp, boolean isEc) throws Exception {
        byte[] sigAlgId = isEc
                // SEQUENCE { OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256) }
                ? new byte[]{0x30, 0x0a, 0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02}
                // SEQUENCE { OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption), NULL }
                : new byte[]{0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b, 0x05, 0x00};

        byte[] serialBytes = new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray();
        byte[] serialTlv = derTlv(0x02, serialBytes);

        // CN=syncthing: SEQUENCE { SET { SEQUENCE { OID 2.5.4.3, UTF8String "syncthing" } } }
        byte[] cnAttr = derTlv(0x30, concat(
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x03},
                derTlv(0x0c, "syncthing".getBytes(StandardCharsets.UTF_8))));
        byte[] name = derTlv(0x30, derTlv(0x31, cnAttr));

        byte[] validity = derTlv(0x30, concat(
                derTlv(0x17, "250101000000Z".getBytes(StandardCharsets.US_ASCII)),
                derTlv(0x17, "490101000000Z".getBytes(StandardCharsets.US_ASCII))));

        byte[] spki = kp.getPublic().getEncoded();
        byte[] tbsCert = derTlv(0x30, concat(serialTlv, sigAlgId, name, validity, name, spki));

        Signature signer = Signature.getInstance(isEc ? "SHA256withECDSA" : "SHA256withRSA");
        signer.initSign(kp.getPrivate());
        signer.update(tbsCert);
        byte[] sig = signer.sign();

        byte[] sigBitString = derTlv(0x03, concat(new byte[]{0x00}, sig));
        return derTlv(0x30, concat(tbsCert, sigAlgId, sigBitString));
    }

    private static byte[] unwrapPkcs8PrivateKeyOctet(byte[] pkcs8) {
        int[] outer = readTlv(pkcs8, 0);
        int[] ver = readTlv(pkcs8, outer[1]);
        int[] alg = readTlv(pkcs8, ver[3]);
        int[] oct = readTlv(pkcs8, alg[3]);
        return Arrays.copyOfRange(pkcs8, oct[1], oct[3]);
    }

    private static byte[] convertEcPkcs8ToSec1(byte[] pkcs8) {
        int[] outer = readTlv(pkcs8, 0);
        int[] ver = readTlv(pkcs8, outer[1]);
        int[] alg = readTlv(pkcs8, ver[3]);
        int[] algOid = readTlv(pkcs8, alg[1]);
        int[] curveOid = readTlv(pkcs8, algOid[3]);
        byte[] curveOidTlv = Arrays.copyOfRange(pkcs8, algOid[3], curveOid[3]);

        int[] oct = readTlv(pkcs8, alg[3]);
        byte[] innerEc = Arrays.copyOfRange(pkcs8, oct[1], oct[3]);
        int[] ecSeq = readTlv(innerEc, 0);
        int[] ecVer = readTlv(innerEc, ecSeq[1]);
        int[] ecPriv = readTlv(innerEc, ecVer[3]);

        byte[] ecVerTlv = Arrays.copyOfRange(innerEc, ecSeq[1], ecVer[3]);
        byte[] ecPrivTlv = Arrays.copyOfRange(innerEc, ecVer[3], ecPriv[3]);
        byte[] paramsTagged = derTlv(0xA0, curveOidTlv);

        // Preserve any trailing [1] publicKey BIT STRING if present in innerEc.
        byte[] rest = ecPriv[3] < ecSeq[3]
                ? Arrays.copyOfRange(innerEc, ecPriv[3], ecSeq[3])
                : new byte[0];
        return derTlv(0x30, concat(ecVerTlv, ecPrivTlv, paramsTagged, rest));
    }

    /** Returns {tag, valueOffset, valueLen, nextOffset}. */
    private static int[] readTlv(byte[] data, int offset) {
        int tag = data[offset] & 0xFF;
        int lb = data[offset + 1] & 0xFF;
        int valOff;
        int valLen;
        if ((lb & 0x80) == 0) {
            valLen = lb;
            valOff = offset + 2;
        } else {
            int n = lb & 0x7F;
            valLen = 0;
            for (int i = 0; i < n; i++) {
                valLen = (valLen << 8) | (data[offset + 2 + i] & 0xFF);
            }
            valOff = offset + 2 + n;
        }
        return new int[]{tag, valOff, valLen, valOff + valLen};
    }

    private static byte[] derTlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len <= 0xFF) {
            out.write(0x81);
            out.write(len);
        } else if (len <= 0xFFFF) {
            out.write(0x82);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xFF);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] a : arrays) {
            out.write(a, 0, a.length);
        }
        return out.toByteArray();
    }

    private static String toPem(String type, byte[] der) {
        String b64 = BaseEncoding.base64().encode(der);
        StringBuilder sb = new StringBuilder();
        sb.append("-----BEGIN ").append(type).append("-----\n");
        for (int i = 0; i < b64.length(); i += 64) {
            sb.append(b64, i, Math.min(b64.length(), i + 64)).append('\n');
        }
        sb.append("-----END ").append(type).append("-----\n");
        return sb.toString();
    }

    private static void writeBackupSet(
            File dir, String configXml, GeneratedCertKey dev, GeneratedCertKey https) throws IOException {
        writeString(new File(dir, Constants.CONFIG_FILE), configXml);
        writeString(new File(dir, Constants.PUBLIC_KEY_FILE), dev.certPem);
        writeString(new File(dir, Constants.PRIVATE_KEY_FILE), dev.keyPem);
        writeString(new File(dir, Constants.HTTPS_CERT_FILE), https.certPem);
        writeString(new File(dir, Constants.HTTPS_KEY_FILE), https.keyPem);
    }

    private static File createSentinelFile(File dir, String name, String content) throws IOException {
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Failed to create dir " + dir);
        }
        File f = new File(dir, name);
        writeString(f, content);
        return f;
    }

    private static void writeString(File file, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readString(File file) throws IOException {
        byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
