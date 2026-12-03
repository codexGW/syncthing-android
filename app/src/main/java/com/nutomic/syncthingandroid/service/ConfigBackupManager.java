package com.nutomic.syncthingandroid.service;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.google.common.io.BaseEncoding;

import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

/**
 * Pure-JVM hardened configuration export, validation, atomic staged import, crash recovery, and
 * identity-scoped database preservation manager.
 *
 * <p>Backup sets consist of all 5 required files: {@code config.xml}, {@code cert.pem},
 * {@code key.pem}, {@code https-cert.pem}, and {@code https-key.pem}.
 *
 * <p>Identity-scoped database rule: existing index directories ({@code index-v2}, {@code index-v0.14.0.db})
 * are reset ONLY when importing into a truly empty home (no existing config, keys, or database
 * directories) or when the imported device certificate SHA-256 differs from the existing home's
 * valid {@code cert.pem}. Restoring the same device certificate ALWAYS preserves the existing index,
 * even if folder IDs or folder paths differ in the imported {@code config.xml}. If a populated
 * home's existing certificate is missing, unreadable, or corrupt, import fails closed without
 * mutating config, keys, or index.
 */
public final class ConfigBackupManager {

    static final String[] REQUIRED_FILES = new String[]{
            Constants.CONFIG_FILE,
            Constants.PUBLIC_KEY_FILE,
            Constants.PRIVATE_KEY_FILE,
            Constants.HTTPS_CERT_FILE,
            Constants.HTTPS_KEY_FILE
    };

    static final String DATABASE_V2_DIR = "index-v2";
    static final String DATABASE_LEGACY_DIR = "index-v0.14.0.db";
    static final String[] DATABASE_ENTRIES = new String[]{
            DATABASE_V2_DIR,
            DATABASE_LEGACY_DIR
    };

    static final String IMPORT_STAGING_DIR = ".import-staging";
    static final String IMPORT_ROLLBACK_DIR = ".import-rollback";
    static final String IMPORT_IN_PROGRESS_MARKER = ".import-in-progress";

    static final String EXPORT_STAGING_DIR = ".export-staging";
    static final String EXPORT_ROLLBACK_DIR = ".export-rollback";
    static final String EXPORT_IN_PROGRESS_MARKER = ".export-in-progress";

    static final String ROLLBACK_MANIFEST_FILE = ".rollback-manifest";
    static final String DB_RESTORE_CLAIMED_PREFIX = ".db-restore-claimed-";
    static final String DB_RESTORE_CLAIM_TMP_PREFIX = ".db-restore-claim-tmp-";
    static final String RESTORE_TMP_PREFIX = ".restore-tmp-";

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    /**
     * Package-private seam allowing crash/race regression tests to observe or interrupt
     * {@link #restoreDirectoryResumableNoReplace} at the exact {@code liveDb.mkdir()} boundaries.
     */
    interface ClaimProgressHook {
        void beforeRootMkdir(File savedDb, File liveDb, File claimMarker);
        void afterRootMkdirBeforeClaimedWrite(File savedDb, File liveDb, File claimMarker);
    }

    static final ClaimProgressHook NOOP_CLAIM_HOOK = new ClaimProgressHook() {
        @Override
        public void beforeRootMkdir(File savedDb, File liveDb, File claimMarker) {
        }

        @Override
        public void afterRootMkdirBeforeClaimedWrite(File savedDb, File liveDb, File claimMarker) {
        }
    };

    private static final Pattern XML_ENCODING_PATTERN = Pattern.compile(
            "<\\?xml\\b[^>]*?\\bencoding\\s*=\\s*(['\"])([^'\"]+)\\1",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern XML_FORBIDDEN_DECL_PATTERN = Pattern.compile(
            "<!\\s*(DOCTYPE|ENTITY)\\b",
            Pattern.CASE_INSENSITIVE);

    public enum RecoveryResult {
        NONE_NEEDED,
        RECOVERED,
        FAILED
    }

    enum DatabaseResetDecision {
        RESET_DATABASE,
        KEEP_DATABASE,
        ABORT_UNREADABLE_IDENTITY
    }

    private static final String PEM_PRIVATE_KEY = "PRIVATE KEY";
    private static final String PEM_RSA_PRIVATE_KEY = "RSA PRIVATE KEY";
    private static final String PEM_EC_PRIVATE_KEY = "EC PRIVATE KEY";

    // DER OID 1.2.840.113549.1.1.1 (rsaEncryption) + NULL, wrapped in AlgorithmIdentifier SEQUENCE.
    private static final byte[] RSA_ALGORITHM_IDENTIFIER = new byte[]{
            0x30, 0x0d,
            0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,
            0x05, 0x00
    };

    // DER OID 1.2.840.10045.2.1 (id-ecPublicKey).
    private static final byte[] EC_PUBLIC_KEY_OID = new byte[]{
            0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01
    };

    // DER OID 1.3.101.112 (id-Ed25519, RFC 8410).
    private static final byte[] ED25519_OID = new byte[]{
            0x06, 0x03, 0x2b, 0x65, 0x70
    };

    // Edwards25519 curve constants (RFC 8032 section 5.1) for API 21+ / JDK 11+ Ed25519 key-pair checks.
    private static final BigInteger ED25519_P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger ED25519_D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(ED25519_P))
            .mod(ED25519_P);
    private static final BigInteger ED25519_BY = BigInteger.valueOf(4)
            .multiply(BigInteger.valueOf(5).modInverse(ED25519_P))
            .mod(ED25519_P);
    private static final BigInteger ED25519_BX = computeEd25519BaseX();

    private static BigInteger computeEd25519BaseX() {
        BigInteger by2 = ED25519_BY.multiply(ED25519_BY).mod(ED25519_P);
        BigInteger num = by2.subtract(BigInteger.ONE).mod(ED25519_P);
        BigInteger den = ED25519_D.multiply(by2).add(BigInteger.ONE).mod(ED25519_P);
        BigInteger xx = num.multiply(den.modInverse(ED25519_P)).mod(ED25519_P);
        BigInteger x = xx.modPow(ED25519_P.add(BigInteger.valueOf(3)).shiftRight(3), ED25519_P);
        if (!x.multiply(x).subtract(xx).mod(ED25519_P).equals(BigInteger.ZERO)) {
            BigInteger sqrtMinusOne = BigInteger.valueOf(2)
                    .modPow(ED25519_P.subtract(BigInteger.ONE).shiftRight(2), ED25519_P);
            x = x.multiply(sqrtMinusOne).mod(ED25519_P);
        }
        if (x.testBit(0)) {
            x = ED25519_P.subtract(x);
        }
        return x;
    }

    private static final byte[] DER_VERSION_ZERO = new byte[]{0x02, 0x01, 0x00};

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Seam for filesystem copy/move operations so tests can inject mid-staging or mid-commit I/O
     * failures deterministically.
     */
    interface FileOps {
        void copyFile(File source, File dest) throws IOException;
        boolean move(File source, File dest);
        void deleteRecursively(File target);
    }

    static final FileOps DEFAULT_FILE_OPS = new FileOps() {
        @Override
        public void copyFile(File source, File dest) throws IOException {
            copyFileWithFsync(source, dest);
        }

        @Override
        public boolean move(File source, File dest) {
            if (source == null || dest == null) {
                return false;
            }
            EntryKind srcKind = probeEntryNoFollow(source);
            EntryKind destKind = probeEntryNoFollow(dest);
            if (srcKind == EntryKind.ABSENT || srcKind == EntryKind.UNKNOWN || destKind == EntryKind.UNKNOWN) {
                return false;
            }
            if (srcKind == EntryKind.DIRECTORY) {
                if (destKind != EntryKind.ABSENT) {
                    return false;
                }
                File destParent = dest.getParentFile();
                if (destParent != null && isValidTransactionDirName(destParent.getName(), IMPORT_ROLLBACK_DIR)) {
                    // Moving live DB into freshly created rollback directory: single-syscall atomic
                    // rename prevents any split state between homeDir and rollbackDir on crash.
                    return source.renameTo(dest);
                }
                // Atomically claim dest via mkdir(2) (EEXIST on any collision, including an empty
                // directory created concurrently) and move children via atomic no-replace link+unlink.
                return moveDirectoryNoReplace(source, dest);
            }
            if (destKind != EntryKind.ABSENT && !dest.equals(source)) {
                if (srcKind != EntryKind.REGULAR_FILE || destKind != EntryKind.REGULAR_FILE) {
                    // Never replace a symlink, directory, or special entry when placing a regular file.
                    return false;
                }
                if (source.renameTo(dest)) {
                    return true;
                }
                if (!dest.delete()) {
                    return false;
                }
            }
            return source.renameTo(dest);
        }

        @Override
        public void deleteRecursively(File target) {
            deleteTree(target);
        }
    };

    static final class ValidationResult {
        final boolean valid;
        final String error;
        final byte[] deviceCertSha256;

        private ValidationResult(boolean valid, String error, byte[] deviceCertSha256) {
            this.valid = valid;
            this.error = error;
            this.deviceCertSha256 = deviceCertSha256;
        }

        static ValidationResult ok(byte[] deviceCertSha256) {
            return new ValidationResult(true, null, deviceCertSha256);
        }

        static ValidationResult fail(String error) {
            return new ValidationResult(false, error, null);
        }
    }

    private ConfigBackupManager() {
    }

    /**
     * Validates all 5 required backup files in {@code directory}:
     * non-empty regular readable files, strict XXE-disabled XML with root {@code <configuration>},
     * valid X.509 certificate + matching private key for both {@code (cert.pem, key.pem)} and
     * {@code (https-cert.pem, https-key.pem)}.
     */
    public static boolean isValidBackupSet(File directory) {
        return validateBackupSet(directory).valid;
    }

    public static boolean hasUnrecoveredImport(File homeDir) {
        return homeDir != null
                && probeEntryNoFollow(new File(homeDir, IMPORT_IN_PROGRESS_MARKER)) != EntryKind.ABSENT;
    }

    public static boolean hasUnrecoveredExport(File exportDir) {
        return exportDir != null
                && probeEntryNoFollow(new File(exportDir, EXPORT_IN_PROGRESS_MARKER)) != EntryKind.ABSENT;
    }

    static ValidationResult validateBackupSet(File directory) {
        if (directory == null || !directory.isDirectory()) {
            return ValidationResult.fail("Backup directory does not exist");
        }
        if (probeEntryNoFollow(new File(directory, EXPORT_IN_PROGRESS_MARKER)) != EntryKind.ABSENT
                || probeEntryNoFollow(new File(directory, IMPORT_IN_PROGRESS_MARKER)) != EntryKind.ABSENT) {
            return ValidationResult.fail("Directory has an unrecovered in-progress backup/restore operation");
        }
        return validateBackupSetFiles(directory);
    }

    private static ValidationResult validateBackupSetFiles(File directory) {
        if (directory == null || !directory.isDirectory()) {
            return ValidationResult.fail("Backup directory does not exist");
        }
        for (String name : REQUIRED_FILES) {
            File file = new File(directory, name);
            if (!isRealRegularFile(file) || !file.canRead() || file.length() <= 0L) {
                return ValidationResult.fail("Missing, non-regular, or empty required file: " + name);
            }
        }
        try {
            validateConfigXml(new File(directory, Constants.CONFIG_FILE));
        } catch (Exception e) {
            return ValidationResult.fail("Invalid config.xml: " + e.getMessage());
        }

        byte[] deviceCertSha256;
        try {
            X509Certificate deviceCert = validateCertAndKeyPair(
                    new File(directory, Constants.PUBLIC_KEY_FILE),
                    new File(directory, Constants.PRIVATE_KEY_FILE));
            deviceCertSha256 = sha256(deviceCert.getEncoded());
        } catch (Exception e) {
            return ValidationResult.fail("Invalid device certificate/key pair: " + e.getMessage());
        }

        try {
            validateCertAndKeyPair(
                    new File(directory, Constants.HTTPS_CERT_FILE),
                    new File(directory, Constants.HTTPS_KEY_FILE));
        } catch (Exception e) {
            return ValidationResult.fail("Invalid HTTPS certificate/key pair: " + e.getMessage());
        }

        return ValidationResult.ok(deviceCertSha256);
    }

    /**
     * Exports all 5 live files from {@code homeDir} to {@code exportDir} via a validated staging
     * copy and crash-recoverable commit, preserving any previous backup on failure or interruption.
     */
    public static boolean exportConfig(File homeDir, File exportDir) {
        return exportConfig(homeDir, exportDir, DEFAULT_FILE_OPS);
    }

    static boolean exportConfig(File homeDir, File exportDir, FileOps ops) {
        if (homeDir == null || exportDir == null || ops == null) {
            return false;
        }
        ValidationResult homeCheck = validateBackupSet(homeDir);
        if (!homeCheck.valid) {
            return false;
        }
        if (!exportDir.exists() && !exportDir.mkdirs()) {
            return false;
        }
        if (!exportDir.isDirectory()) {
            return false;
        }
        if (recoverInterruptedExport(exportDir, ops) == RecoveryResult.FAILED) {
            return false;
        }
        if (!hasOnlyRegularRequiredTargets(exportDir)) {
            return false;
        }

        File inProgressMarker = new File(exportDir, EXPORT_IN_PROGRESS_MARKER);
        File stagingDir = allocateFreshTransactionDir(exportDir, EXPORT_STAGING_DIR);
        if (stagingDir == null) {
            return false;
        }

        // Stage and validate all 5 files before touching existing backup files.
        try {
            for (String name : REQUIRED_FILES) {
                ops.copyFile(new File(homeDir, name), new File(stagingDir, name));
            }
            ValidationResult stagedCheck = validateBackupSetFiles(stagingDir);
            if (!stagedCheck.valid || !Arrays.equals(homeCheck.deviceCertSha256, stagedCheck.deviceCertSha256)) {
                ops.deleteRecursively(stagingDir);
                return false;
            }
        } catch (IOException | RuntimeException e) {
            ops.deleteRecursively(stagingDir);
            return false;
        }

        // Copy existing backup files into rollback directory BEFORE mutating exportDir.
        File rollbackDir = allocateFreshTransactionDir(exportDir, EXPORT_ROLLBACK_DIR);
        if (rollbackDir == null) {
            ops.deleteRecursively(stagingDir);
            return false;
        }
        try {
            Set<String> existingFiles = new LinkedHashSet<>();
            for (String name : REQUIRED_FILES) {
                File existing = new File(exportDir, name);
                if (entryExistsNoFollow(existing)) {
                    if (!isRealRegularFile(existing)) {
                        ops.deleteRecursively(stagingDir);
                        ops.deleteRecursively(rollbackDir);
                        return false;
                    }
                    ops.copyFile(existing, new File(rollbackDir, name));
                    existingFiles.add(name);
                }
            }
            boolean originalsValid = (existingFiles.size() == REQUIRED_FILES.length)
                    && validateBackupSetFiles(rollbackDir).valid;
            writeRollbackManifest(
                    new File(rollbackDir, ROLLBACK_MANIFEST_FILE),
                    existingFiles,
                    Collections.emptySet(),
                    originalsValid);
            // Mutation window begins only after rollback copies and manifest are fsynced.
            writeInProgressMarker(inProgressMarker, stagingDir, rollbackDir);
        } catch (IOException | RuntimeException e) {
            if (probeEntryNoFollow(inProgressMarker) == EntryKind.ABSENT) {
                ops.deleteRecursively(stagingDir);
                ops.deleteRecursively(rollbackDir);
            } else {
                rollbackTransaction(exportDir, rollbackDir, inProgressMarker, stagingDir, false, ops, NOOP_CLAIM_HOOK);
            }
            return false;
        }

        // Install staged replacement files into exportDir and verify complete set.
        try {
            for (String name : REQUIRED_FILES) {
                File staged = new File(stagingDir, name);
                File dest = new File(exportDir, name);
                if (!ops.move(staged, dest)) {
                    rollbackTransaction(exportDir, rollbackDir, inProgressMarker, stagingDir, false, ops, NOOP_CLAIM_HOOK);
                    return false;
                }
            }
            ValidationResult installedCheck = validateBackupSetFiles(exportDir);
            if (!installedCheck.valid || !Arrays.equals(homeCheck.deviceCertSha256, installedCheck.deviceCertSha256)) {
                rollbackTransaction(exportDir, rollbackDir, inProgressMarker, stagingDir, false, ops, NOOP_CLAIM_HOOK);
                return false;
            }
            // Commit point: remove in-progress marker first; retain rollback if marker cannot be removed.
            ops.deleteRecursively(inProgressMarker);
            if (probeEntryNoFollow(inProgressMarker) != EntryKind.ABSENT) {
                return false;
            }
            ops.deleteRecursively(rollbackDir);
            ops.deleteRecursively(stagingDir);
            return true;
        } catch (RuntimeException e) {
            rollbackTransaction(exportDir, rollbackDir, inProgressMarker, stagingDir, false, ops, NOOP_CLAIM_HOOK);
            return false;
        }
    }

    /**
     * Recovers an interrupted export if the process died mid-swap, restoring the previous backup
     * set safely and idempotently before validation or use.
     */
    public static RecoveryResult recoverInterruptedExport(File exportDir) {
        return recoverInterruptedExport(exportDir, DEFAULT_FILE_OPS);
    }

    static RecoveryResult recoverInterruptedExport(File exportDir, FileOps ops) {
        if (exportDir == null || !exportDir.isDirectory() || ops == null) {
            return RecoveryResult.NONE_NEEDED;
        }
        File inProgressMarker = new File(exportDir, EXPORT_IN_PROGRESS_MARKER);

        EntryKind markerKind = probeEntryNoFollow(inProgressMarker);
        if (markerKind == EntryKind.UNKNOWN) {
            return RecoveryResult.FAILED;
        }
        if (markerKind != EntryKind.ABSENT) {
            TransactionDirs dirs = readInProgressMarker(
                    inProgressMarker, exportDir, EXPORT_STAGING_DIR, EXPORT_ROLLBACK_DIR);
            if (dirs == null) {
                return RecoveryResult.FAILED;
            }
            boolean ok = rollbackTransaction(
                    exportDir, dirs.rollbackDir, inProgressMarker, dirs.stagingDir, false, ops, NOOP_CLAIM_HOOK);
            return ok ? RecoveryResult.RECOVERED : RecoveryResult.FAILED;
        }

        cleanupRestoreTemps(exportDir, ops);
        cleanupLeftoverTransactionDirs(exportDir, EXPORT_STAGING_DIR, EXPORT_ROLLBACK_DIR, ops);
        return RecoveryResult.NONE_NEEDED;
    }

    /**
     * Atomically imports all 5 validated backup files from {@code importDir} into {@code homeDir}
     * while the Syncthing core is confirmed stopped.
     *
     * <p>Follows the identity-scoped database rule: resets {@code index-v2} and {@code index-v0.14.0.db}
     * ONLY when importing into a truly empty home or when the imported {@code cert.pem} SHA-256
     * differs from the existing home's {@code cert.pem}. Fails closed without mutating anything if
     * a populated home's existing certificate cannot be read or parsed, or if prior interrupted
     * recovery fails.
     */
    public static boolean importConfig(File homeDir, File importDir) {
        return importConfig(homeDir, importDir, DEFAULT_FILE_OPS);
    }

    static boolean importConfig(File homeDir, File importDir, FileOps ops) {
        if (homeDir == null || importDir == null || ops == null) {
            return false;
        }
        if (recoverInterruptedImport(homeDir, ops) == RecoveryResult.FAILED) {
            return false;
        }
        if (recoverInterruptedExport(importDir, ops) == RecoveryResult.FAILED) {
            return false;
        }

        ValidationResult preCheck = validateBackupSet(importDir);
        if (!preCheck.valid) {
            return false;
        }
        if (!homeDir.exists() && !homeDir.mkdirs()) {
            return false;
        }
        if (!homeDir.isDirectory()) {
            return false;
        }
        if (!hasOnlyRegularRequiredTargets(homeDir) || !hasOnlyRealDatabaseDirectories(homeDir)) {
            return false;
        }

        DatabaseResetDecision dbDecision = decideDatabaseResetForImport(homeDir, preCheck.deviceCertSha256);
        if (dbDecision == DatabaseResetDecision.ABORT_UNREADABLE_IDENTITY) {
            return false;
        }
        boolean shouldResetDatabase = (dbDecision == DatabaseResetDecision.RESET_DATABASE);

        File inProgressMarker = new File(homeDir, IMPORT_IN_PROGRESS_MARKER);
        File stagingDir = allocateFreshTransactionDir(homeDir, IMPORT_STAGING_DIR);
        if (stagingDir == null) {
            return false;
        }

        // Stage copies onto the same filesystem and re-validate before touching live files.
        try {
            for (String name : REQUIRED_FILES) {
                ops.copyFile(new File(importDir, name), new File(stagingDir, name));
            }
            ValidationResult stagedCheck = validateBackupSetFiles(stagingDir);
            if (!stagedCheck.valid || !Arrays.equals(preCheck.deviceCertSha256, stagedCheck.deviceCertSha256)) {
                ops.deleteRecursively(stagingDir);
                return false;
            }
        } catch (IOException | RuntimeException e) {
            ops.deleteRecursively(stagingDir);
            return false;
        }

        // Copy original config/key files into rollbackDir BEFORE mutating homeDir so
        // rollback is idempotent across repeated interruptions.
        File rollbackDir = allocateFreshTransactionDir(homeDir, IMPORT_ROLLBACK_DIR);
        if (rollbackDir == null) {
            ops.deleteRecursively(stagingDir);
            return false;
        }

        Set<String> existingFiles = new LinkedHashSet<>();
        Set<String> dbsToMove = new LinkedHashSet<>();
        try {
            for (String name : REQUIRED_FILES) {
                File live = new File(homeDir, name);
                if (entryExistsNoFollow(live)) {
                    if (!isRealRegularFile(live)) {
                        ops.deleteRecursively(stagingDir);
                        ops.deleteRecursively(rollbackDir);
                        return false;
                    }
                    ops.copyFile(live, new File(rollbackDir, name));
                    existingFiles.add(name);
                }
            }
            if (shouldResetDatabase) {
                for (String dbName : DATABASE_ENTRIES) {
                    File dbDir = new File(homeDir, dbName);
                    if (entryExistsNoFollow(dbDir)) {
                        if (!isRealDirectory(dbDir)) {
                            ops.deleteRecursively(stagingDir);
                            ops.deleteRecursively(rollbackDir);
                            return false;
                        }
                        dbsToMove.add(dbName);
                    }
                }
            }
            boolean originalsValid = (existingFiles.size() == REQUIRED_FILES.length)
                    && validateBackupSetFiles(rollbackDir).valid;
            writeRollbackManifest(
                    new File(rollbackDir, ROLLBACK_MANIFEST_FILE),
                    existingFiles,
                    dbsToMove,
                    originalsValid);
            // Mutation window starts only once all original files and manifest are safely persisted.
            writeInProgressMarker(inProgressMarker, stagingDir, rollbackDir);
        } catch (IOException | RuntimeException e) {
            if (probeEntryNoFollow(inProgressMarker) == EntryKind.ABSENT) {
                ops.deleteRecursively(stagingDir);
                ops.deleteRecursively(rollbackDir);
            } else {
                rollbackTransaction(homeDir, rollbackDir, inProgressMarker, stagingDir, true, ops, NOOP_CLAIM_HOOK);
            }
            return false;
        }

        // Move database directories (if resetting) and install staged files into homeDir.
        try {
            for (String dbName : dbsToMove) {
                File dbDir = new File(homeDir, dbName);
                EntryKind dbKind = probeEntryNoFollow(dbDir);
                if (dbKind == EntryKind.DIRECTORY) {
                    if (!ops.move(dbDir, new File(rollbackDir, dbName))) {
                        rollbackTransaction(homeDir, rollbackDir, inProgressMarker, stagingDir, true, ops, NOOP_CLAIM_HOOK);
                        return false;
                    }
                } else {
                    rollbackTransaction(homeDir, rollbackDir, inProgressMarker, stagingDir, true, ops, NOOP_CLAIM_HOOK);
                    return false;
                }
            }

            for (String name : REQUIRED_FILES) {
                File staged = new File(stagingDir, name);
                File live = new File(homeDir, name);
                if (!ops.move(staged, live)) {
                    rollbackTransaction(homeDir, rollbackDir, inProgressMarker, stagingDir, true, ops, NOOP_CLAIM_HOOK);
                    return false;
                }
            }

            ValidationResult installedCheck = validateBackupSetFiles(homeDir);
            if (!installedCheck.valid || !Arrays.equals(preCheck.deviceCertSha256, installedCheck.deviceCertSha256)) {
                rollbackTransaction(homeDir, rollbackDir, inProgressMarker, stagingDir, true, ops, NOOP_CLAIM_HOOK);
                return false;
            }

            // Commit point: remove in-progress marker first; retain rollback if marker removal fails.
            ops.deleteRecursively(inProgressMarker);
            if (probeEntryNoFollow(inProgressMarker) != EntryKind.ABSENT) {
                return false;
            }
            ops.deleteRecursively(rollbackDir);
            ops.deleteRecursively(stagingDir);
            return true;
        } catch (RuntimeException e) {
            rollbackTransaction(homeDir, rollbackDir, inProgressMarker, stagingDir, true, ops, NOOP_CLAIM_HOOK);
            return false;
        }
    }

    /**
     * Recovers an interrupted import if the process died mid-commit, restoring the complete old
     * identity and (if moved) database set together before startup reads {@code config.xml}.
     *
     * <p>Returns {@link RecoveryResult#FAILED} if restoration cannot be verified; callers MUST
     * block startup or further mutations when recovery fails.
     */
    public static RecoveryResult recoverInterruptedImport(File homeDir) {
        return recoverInterruptedImport(homeDir, DEFAULT_FILE_OPS, NOOP_CLAIM_HOOK);
    }

    static RecoveryResult recoverInterruptedImport(File homeDir, FileOps ops) {
        return recoverInterruptedImport(homeDir, ops, NOOP_CLAIM_HOOK);
    }

    static RecoveryResult recoverInterruptedImport(
            File homeDir, FileOps ops, ClaimProgressHook claimHook) {
        if (homeDir == null || !homeDir.isDirectory() || ops == null) {
            return RecoveryResult.NONE_NEEDED;
        }
        ClaimProgressHook effectiveHook = (claimHook != null) ? claimHook : NOOP_CLAIM_HOOK;
        File inProgressMarker = new File(homeDir, IMPORT_IN_PROGRESS_MARKER);

        EntryKind markerKind = probeEntryNoFollow(inProgressMarker);
        if (markerKind == EntryKind.UNKNOWN) {
            return RecoveryResult.FAILED;
        }
        if (markerKind != EntryKind.ABSENT) {
            TransactionDirs dirs = readInProgressMarker(
                    inProgressMarker, homeDir, IMPORT_STAGING_DIR, IMPORT_ROLLBACK_DIR);
            if (dirs == null) {
                return RecoveryResult.FAILED;
            }
            boolean ok = rollbackTransaction(
                    homeDir, dirs.rollbackDir, inProgressMarker, dirs.stagingDir, true, ops, effectiveHook);
            return ok ? RecoveryResult.RECOVERED : RecoveryResult.FAILED;
        }

        // No commit in progress: clean up any leftover staging or post-commit rollback directory.
        cleanupRestoreTemps(homeDir, ops);
        cleanupLeftoverTransactionDirs(homeDir, IMPORT_STAGING_DIR, IMPORT_ROLLBACK_DIR, ops);
        return RecoveryResult.NONE_NEEDED;
    }

    /**
     * Convenience wrapper returning {@code true} only when an interrupted import existed and was
     * completely recovered. Prefer {@link #recoverInterruptedImport(File)} when callers must
     * distinguish {@link RecoveryResult#FAILED} from {@link RecoveryResult#NONE_NEEDED}.
     */
    public static boolean recoverInterruptedImportIfNeeded(File homeDir) {
        return recoverInterruptedImport(homeDir, DEFAULT_FILE_OPS) == RecoveryResult.RECOVERED;
    }

    static boolean recoverInterruptedImportIfNeeded(File homeDir, FileOps ops) {
        return recoverInterruptedImport(homeDir, ops) == RecoveryResult.RECOVERED;
    }

    private static boolean rollbackTransaction(
            File targetDir,
            File rollbackDir,
            File inProgressMarker,
            File stagingDir,
            boolean allowDbEntries,
            FileOps ops,
            ClaimProgressHook claimHook) {
        if (!isRealDirectory(rollbackDir)) {
            return false;
        }
        RollbackManifest manifest = readRollbackManifest(new File(rollbackDir, ROLLBACK_MANIFEST_FILE));
        if (manifest == null) {
            return false;
        }
        if (!validateRollbackConsistency(targetDir, rollbackDir, manifest, allowDbEntries)) {
            return false;
        }

        // Copy-restore files from rollbackDir via temp+rename, keeping rollbackDir intact until
        // full restoration is verified so repeated interruptions never destroy original files.
        for (String name : REQUIRED_FILES) {
            File dest = new File(targetDir, name);
            if (manifest.hadFiles.contains(name)) {
                File saved = new File(rollbackDir, name);
                if (!isRealRegularFile(saved)) {
                    return false;
                }
                File tempRestore = new File(targetDir, RESTORE_TMP_PREFIX + name + "-" + UUID.randomUUID());
                try {
                    ops.copyFile(saved, tempRestore);
                    if (!ops.move(tempRestore, dest)) {
                        ops.deleteRecursively(tempRestore);
                        return false;
                    }
                    if (!isRealRegularFile(dest) || !filesEqual(saved, dest)) {
                        return false;
                    }
                } catch (IOException | RuntimeException e) {
                    ops.deleteRecursively(tempRestore);
                    return false;
                }
            } else {
                EntryKind destKind = probeEntryNoFollow(dest);
                if (destKind == EntryKind.REGULAR_FILE) {
                    ops.deleteRecursively(dest);
                    if (probeEntryNoFollow(dest) != EntryKind.ABSENT) {
                        return false;
                    }
                } else if (destKind != EntryKind.ABSENT) {
                    return false;
                }
            }
        }

        if (allowDbEntries) {
            for (String dbName : manifest.movedDbs) {
                File savedDb = new File(rollbackDir, dbName);
                File liveDb = new File(targetDir, dbName);
                File claimMarker = new File(rollbackDir, DB_RESTORE_CLAIMED_PREFIX + dbName);
                EntryKind savedKind = probeEntryNoFollow(savedDb);
                EntryKind liveKind = probeEntryNoFollow(liveDb);
                EntryKind claimKind = probeEntryNoFollow(claimMarker);
                if (claimKind == EntryKind.REGULAR_FILE) {
                    if (!restoreDirectoryResumableNoReplace(
                            savedDb, liveDb, claimMarker, rollbackDir, dbName, ops, claimHook)) {
                        return false;
                    }
                } else if (savedKind == EntryKind.DIRECTORY) {
                    if (liveKind != EntryKind.ABSENT) {
                        return false;
                    }
                    if (!restoreDirectoryResumableNoReplace(
                            savedDb, liveDb, claimMarker, rollbackDir, dbName, ops, claimHook)) {
                        return false;
                    }
                } else if (!(savedKind == EntryKind.ABSENT && liveKind == EntryKind.DIRECTORY)) {
                    return false;
                }
            }
        }

        // Verify all expected originals are present and intact before deleting marker/rollback.
        for (String name : REQUIRED_FILES) {
            File dest = new File(targetDir, name);
            if (manifest.hadFiles.contains(name)) {
                File saved = new File(rollbackDir, name);
                try {
                    if (!isRealRegularFile(dest) || !isRealRegularFile(saved) || !filesEqual(saved, dest)) {
                        return false;
                    }
                } catch (IOException e) {
                    return false;
                }
            } else if (probeEntryNoFollow(dest) != EntryKind.ABSENT) {
                return false;
            }
        }
        if (manifest.originalsValid && !validateBackupSetFiles(targetDir).valid) {
            return false;
        }
        if (allowDbEntries) {
            for (String dbName : manifest.movedDbs) {
                if (!isRealDirectory(new File(targetDir, dbName))) {
                    return false;
                }
            }
        }

        if (probeEntryNoFollow(inProgressMarker) != EntryKind.ABSENT) {
            ops.deleteRecursively(inProgressMarker);
            if (probeEntryNoFollow(inProgressMarker) != EntryKind.ABSENT) {
                return false;
            }
        }
        cleanupRestoreTemps(targetDir, ops);
        ops.deleteRecursively(rollbackDir);
        ops.deleteRecursively(stagingDir);
        return true;
    }

    private static void cleanupRestoreTemps(File directory, FileOps ops) {
        if (directory == null) {
            return;
        }
        String importMarkerTmpPrefix = "." + IMPORT_IN_PROGRESS_MARKER + ".tmp.";
        String exportMarkerTmpPrefix = "." + EXPORT_IN_PROGRESS_MARKER + ".tmp.";
        File[] children = directory.listFiles();
        if (children != null) {
            for (File child : children) {
                String name = child.getName();
                if (name.startsWith(RESTORE_TMP_PREFIX)
                        || name.startsWith(importMarkerTmpPrefix)
                        || name.startsWith(exportMarkerTmpPrefix)) {
                    ops.deleteRecursively(child);
                }
            }
        } else {
            for (String name : REQUIRED_FILES) {
                File tmp = new File(directory, RESTORE_TMP_PREFIX + name);
                if (probeEntryNoFollow(tmp) != EntryKind.ABSENT) {
                    ops.deleteRecursively(tmp);
                }
            }
        }
    }

    private static void cleanupLeftoverTransactionDirs(
            File parentDir, String baseStaging, String baseRollback, FileOps ops) {
        if (parentDir == null) {
            return;
        }
        File[] children = parentDir.listFiles();
        if (children != null) {
            for (File child : children) {
                String name = child.getName();
                if (isValidTransactionDirName(name, baseStaging)
                        || isValidTransactionDirName(name, baseRollback)) {
                    ops.deleteRecursively(child);
                }
            }
        } else {
            File staging = new File(parentDir, baseStaging);
            if (probeEntryNoFollow(staging) != EntryKind.ABSENT) {
                ops.deleteRecursively(staging);
            }
            File rollback = new File(parentDir, baseRollback);
            if (probeEntryNoFollow(rollback) != EntryKind.ABSENT) {
                ops.deleteRecursively(rollback);
            }
        }
    }

    /**
     * Atomically allocates a fresh directory under {@code parentDir} via {@code mkdir(2)}. Prefers
     * {@code baseName} when unoccupied, falling back to {@code baseName-<uuid>} so consecutive
     * transactions continue to succeed when non-empty historical directories cannot be recursively
     * removed (e.g., when {@code SecureDirectoryStream} is unavailable).
     */
    private static File allocateFreshTransactionDir(File parentDir, String baseName) {
        if (parentDir == null || !parentDir.isDirectory()) {
            return null;
        }
        File defaultCandidate = new File(parentDir, baseName);
        if (probeEntryNoFollow(defaultCandidate) == EntryKind.ABSENT && defaultCandidate.mkdir()) {
            return defaultCandidate;
        }
        for (int attempt = 0; attempt < 8; attempt++) {
            File uniqueCandidate = new File(parentDir, baseName + "-" + UUID.randomUUID());
            if (probeEntryNoFollow(uniqueCandidate) == EntryKind.ABSENT && uniqueCandidate.mkdir()) {
                return uniqueCandidate;
            }
        }
        return null;
    }

    private static boolean isValidTransactionDirName(String name, String baseName) {
        if (name == null || baseName == null) {
            return false;
        }
        if (name.equals(baseName)) {
            return true;
        }
        String prefix = baseName + "-";
        if (!name.startsWith(prefix)) {
            return false;
        }
        return UUID_PATTERN.matcher(name.substring(prefix.length())).matches();
    }

    private static boolean isClaimTempFileForMovedDb(String name, Set<String> movedDbs) {
        if (name == null || !name.startsWith(DB_RESTORE_CLAIM_TMP_PREFIX)) {
            return false;
        }
        for (String dbName : movedDbs) {
            String prefix = DB_RESTORE_CLAIM_TMP_PREFIX + dbName + "-";
            if (name.startsWith(prefix) && UUID_PATTERN.matcher(name.substring(prefix.length())).matches()) {
                return true;
            }
        }
        return false;
    }

    private static final class TransactionDirs {
        final File stagingDir;
        final File rollbackDir;

        TransactionDirs(File stagingDir, File rollbackDir) {
            this.stagingDir = stagingDir;
            this.rollbackDir = rollbackDir;
        }
    }

    private static void writeInProgressMarker(File markerFile, File stagingDir, File rollbackDir)
            throws IOException {
        String content = "version=1\n"
                + "staging_dir=" + stagingDir.getName() + "\n"
                + "rollback_dir=" + rollbackDir.getName() + "\n";
        writeAtomicBytes(markerFile, content.getBytes(StandardCharsets.UTF_8));
    }

    private static TransactionDirs readInProgressMarker(
            File markerFile, File parentDir, String baseStaging, String baseRollback) {
        if (!isRealRegularFile(markerFile) || !markerFile.canRead()) {
            return null;
        }
        try {
            String text = new String(readAllBytes(markerFile), StandardCharsets.UTF_8);
            String trimmed = text.trim();
            if ("1".equals(trimmed)) {
                return new TransactionDirs(new File(parentDir, baseStaging), new File(parentDir, baseRollback));
            }
            boolean sawVersion = false;
            String stagingName = null;
            String rollbackName = null;
            for (String rawLine : text.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    return null;
                }
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if ("version".equals(key)) {
                    if (sawVersion || !"1".equals(val)) {
                        return null;
                    }
                    sawVersion = true;
                } else if ("staging_dir".equals(key)) {
                    if (stagingName != null || !isValidTransactionDirName(val, baseStaging)) {
                        return null;
                    }
                    stagingName = val;
                } else if ("rollback_dir".equals(key)) {
                    if (rollbackName != null || !isValidTransactionDirName(val, baseRollback)) {
                        return null;
                    }
                    rollbackName = val;
                } else {
                    return null;
                }
            }
            if (!sawVersion || stagingName == null || rollbackName == null) {
                return null;
            }
            return new TransactionDirs(new File(parentDir, stagingName), new File(parentDir, rollbackName));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static final class RollbackManifest {
        final Set<String> hadFiles;
        final Set<String> movedDbs;
        final boolean originalsValid;

        RollbackManifest(Set<String> hadFiles, Set<String> movedDbs, boolean originalsValid) {
            this.hadFiles = hadFiles;
            this.movedDbs = movedDbs;
            this.originalsValid = originalsValid;
        }
    }

    private static void writeRollbackManifest(
            File manifestFile,
            Set<String> hadFiles,
            Set<String> movedDbs,
            boolean originalsValid) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("version=1\n");
        sb.append("had_files=").append(joinCsv(hadFiles)).append('\n');
        sb.append("moved_dbs=").append(joinCsv(movedDbs)).append('\n');
        sb.append("originals_valid=").append(originalsValid).append('\n');
        writeAtomicBytes(manifestFile, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    enum EntryKind {
        ABSENT,
        REGULAR_FILE,
        DIRECTORY,
        SYMLINK,
        OTHER,
        UNKNOWN
    }

    private static final class NioNoFollowProbe {
        static final boolean AVAILABLE;
        static final boolean SECURE_DIR_AVAILABLE;
        static final boolean EXCLUSIVE_CREATE_AVAILABLE;
        static final boolean CREATE_LINK_AVAILABLE;
        static final boolean POSIX_DIR_AVAILABLE;
        static final Method FILE_TO_PATH;
        static final Method PATH_GET_FILE_NAME;
        static final Method READ_ATTRIBUTES;
        static final Method FILES_NEW_DIR_STREAM;
        static final Method FILES_CREATE_LINK;
        static final Method FILES_CREATE_DIRECTORY;
        static final Method FILES_READ_ATTRIBUTES_MAP;
        static final Method FILES_SET_POSIX_PERMS;
        static final Method IS_SYMLINK;
        static final Method IS_REGULAR_FILE;
        static final Method IS_DIRECTORY;
        static final Method FILE_KEY;
        static final Class<?> BASIC_ATTRS_CLASS;
        static final Class<?> BASIC_ATTR_VIEW_CLASS;
        static final Method BASIC_VIEW_READ_ATTRS;
        static final Class<?> NO_SUCH_FILE_CLASS;
        static final Class<?> FILE_ALREADY_EXISTS_CLASS;
        static final Object NOFOLLOW_OPTIONS_ARRAY;
        static final Class<?> SECURE_DIR_STREAM_CLASS;
        static final Method SDS_NEW_DIR_STREAM;
        static final Method SDS_GET_ATTR_VIEW;
        static final Method SDS_DELETE_FILE;
        static final Method SDS_DELETE_DIR;
        static final Method FILE_CHANNEL_OPEN;
        static final Object CREATE_NEW_WRITE_OPTIONS;
        static final Object MODE_0700_PERMS;
        static final Object MODE_0500_ATTR_ARRAY;

        static {
            boolean ok = false;
            boolean sdsOk = false;
            boolean exclOk = false;
            boolean linkOk = false;
            boolean posixDirOk = false;
            Method toPath = null;
            Method getFileName = null;
            Method readAttrs = null;
            Method newDirStream = null;
            Method createLink = null;
            Method createDir = null;
            Method readAttrsMap = null;
            Method setPosixPerms = null;
            Method isSym = null;
            Method isReg = null;
            Method isDir = null;
            Method fileKey = null;
            Class<?> basicAttrs = null;
            Class<?> basicView = null;
            Method basicViewRead = null;
            Class<?> noSuchFile = null;
            Class<?> alreadyExists = null;
            Object noFollowArr = null;
            Class<?> sdsClass = null;
            Method sdsNewDir = null;
            Method sdsGetView = null;
            Method sdsDelFile = null;
            Method sdsDelDir = null;
            Method fcOpen = null;
            Object createNewWriteOpts = null;
            Object mode0700Perms = null;
            Object mode0500AttrArr = null;
            try {
                Class<?> pathClass = Class.forName("java.nio.file.Path");
                Class<?> filesClass = Class.forName("java.nio.file.Files");
                Class<?> linkOptionClass = Class.forName("java.nio.file.LinkOption");
                basicAttrs = Class.forName("java.nio.file.attribute.BasicFileAttributes");
                noSuchFile = Class.forName("java.nio.file.NoSuchFileException");
                alreadyExists = Class.forName("java.nio.file.FileAlreadyExistsException");
                Object linkOptionArr = Array.newInstance(linkOptionClass, 1);
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object noFollowVal = Enum.valueOf((Class<Enum>) linkOptionClass, "NOFOLLOW_LINKS");
                Array.set(linkOptionArr, 0, noFollowVal);
                toPath = File.class.getMethod("toPath");
                getFileName = pathClass.getMethod("getFileName");
                readAttrs = filesClass.getMethod(
                        "readAttributes", pathClass, Class.class, linkOptionArr.getClass());
                newDirStream = filesClass.getMethod("newDirectoryStream", pathClass);
                isSym = basicAttrs.getMethod("isSymbolicLink");
                isReg = basicAttrs.getMethod("isRegularFile");
                isDir = basicAttrs.getMethod("isDirectory");
                fileKey = basicAttrs.getMethod("fileKey");
                noFollowArr = linkOptionArr;
                ok = true;

                try {
                    createLink = filesClass.getMethod("createLink", pathClass, pathClass);
                    linkOk = true;
                } catch (Throwable ignored) {
                    linkOk = false;
                }

                try {
                    Class<?> fileAttrClass = Class.forName("java.nio.file.attribute.FileAttribute");
                    Class<?> posixPermsClass = Class.forName("java.nio.file.attribute.PosixFilePermissions");
                    Method fromString = posixPermsClass.getMethod("fromString", String.class);
                    Method asFileAttr = posixPermsClass.getMethod("asFileAttribute", Set.class);
                    Object mode0500Perms = fromString.invoke(null, "r-x------");
                    mode0700Perms = fromString.invoke(null, "rwx------");
                    Object attr0500 = asFileAttr.invoke(null, mode0500Perms);
                    Object attrArr = Array.newInstance(fileAttrClass, 1);
                    Array.set(attrArr, 0, attr0500);
                    createDir = filesClass.getMethod(
                            "createDirectory", pathClass, Array.newInstance(fileAttrClass, 0).getClass());
                    readAttrsMap = filesClass.getMethod(
                            "readAttributes", pathClass, String.class, linkOptionArr.getClass());
                    setPosixPerms = filesClass.getMethod("setPosixFilePermissions", pathClass, Set.class);
                    mode0500AttrArr = attrArr;
                    posixDirOk = true;
                } catch (Throwable ignored) {
                    posixDirOk = false;
                }

                try {
                    basicView = Class.forName("java.nio.file.attribute.BasicFileAttributeView");
                    basicViewRead = basicView.getMethod("readAttributes");
                    sdsClass = Class.forName("java.nio.file.SecureDirectoryStream");
                    // SecureDirectoryStream<T> erases T to Object in bytecode.
                    sdsNewDir = sdsClass.getMethod("newDirectoryStream", Object.class, linkOptionArr.getClass());
                    sdsGetView = sdsClass.getMethod(
                            "getFileAttributeView", Object.class, Class.class, linkOptionArr.getClass());
                    sdsDelFile = sdsClass.getMethod("deleteFile", Object.class);
                    sdsDelDir = sdsClass.getMethod("deleteDirectory", Object.class);
                    sdsOk = true;
                } catch (Throwable ignored) {
                    sdsOk = false;
                }

                try {
                    Class<?> openOptionClass = Class.forName("java.nio.file.OpenOption");
                    Class<?> stdOpenOptionClass = Class.forName("java.nio.file.StandardOpenOption");
                    Object openOpts = Array.newInstance(openOptionClass, 2);
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object createNewVal = Enum.valueOf((Class<Enum>) stdOpenOptionClass, "CREATE_NEW");
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object writeVal = Enum.valueOf((Class<Enum>) stdOpenOptionClass, "WRITE");
                    Array.set(openOpts, 0, createNewVal);
                    Array.set(openOpts, 1, writeVal);
                    fcOpen = FileChannel.class.getMethod("open", pathClass, openOpts.getClass());
                    createNewWriteOpts = openOpts;
                    exclOk = true;
                } catch (Throwable ignored) {
                    exclOk = false;
                }
            } catch (Throwable ignored) {
                ok = false;
            }
            AVAILABLE = ok;
            SECURE_DIR_AVAILABLE = sdsOk;
            EXCLUSIVE_CREATE_AVAILABLE = exclOk;
            CREATE_LINK_AVAILABLE = linkOk;
            POSIX_DIR_AVAILABLE = posixDirOk;
            FILE_TO_PATH = toPath;
            PATH_GET_FILE_NAME = getFileName;
            READ_ATTRIBUTES = readAttrs;
            FILES_NEW_DIR_STREAM = newDirStream;
            FILES_CREATE_LINK = createLink;
            FILES_CREATE_DIRECTORY = createDir;
            FILES_READ_ATTRIBUTES_MAP = readAttrsMap;
            FILES_SET_POSIX_PERMS = setPosixPerms;
            IS_SYMLINK = isSym;
            IS_REGULAR_FILE = isReg;
            IS_DIRECTORY = isDir;
            FILE_KEY = fileKey;
            BASIC_ATTRS_CLASS = basicAttrs;
            BASIC_ATTR_VIEW_CLASS = basicView;
            BASIC_VIEW_READ_ATTRS = basicViewRead;
            NO_SUCH_FILE_CLASS = noSuchFile;
            FILE_ALREADY_EXISTS_CLASS = alreadyExists;
            NOFOLLOW_OPTIONS_ARRAY = noFollowArr;
            SECURE_DIR_STREAM_CLASS = sdsClass;
            SDS_NEW_DIR_STREAM = sdsNewDir;
            SDS_GET_ATTR_VIEW = sdsGetView;
            SDS_DELETE_FILE = sdsDelFile;
            SDS_DELETE_DIR = sdsDelDir;
            FILE_CHANNEL_OPEN = fcOpen;
            CREATE_NEW_WRITE_OPTIONS = createNewWriteOpts;
            MODE_0700_PERMS = mode0700Perms;
            MODE_0500_ATTR_ARRAY = mode0500AttrArr;
        }
    }

    /**
     * Performs a no-follow {@code lstat}-style probe compatible with Android API 21+ (via
     * {@link Os#lstat(String)}) and JVM 11+ (via reflective {@code Files.readAttributes} with
     * {@code LinkOption.NOFOLLOW_LINKS}). Fails closed with {@link EntryKind#UNKNOWN} whenever
     * neither no-follow probe is available or a lookup error occurs.
     */
    static EntryKind probeEntryNoFollow(File entry) {
        if (entry == null) {
            return EntryKind.UNKNOWN;
        }
        // Strategy 1: Native Android API 21+ lstat(2).
        try {
            StructStat st = Os.lstat(entry.getPath());
            if (st != null) {
                if (OsConstants.S_ISLNK(st.st_mode)) {
                    return EntryKind.SYMLINK;
                }
                if (OsConstants.S_ISREG(st.st_mode)) {
                    return EntryKind.REGULAR_FILE;
                }
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    return EntryKind.DIRECTORY;
                }
                return EntryKind.OTHER;
            }
            // Returns null on pure-JVM mockable android.jar stubs; fall through to NIO lstat.
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT || e.errno == OsConstants.ENOTDIR) {
                return EntryKind.ABSENT;
            }
            return EntryKind.UNKNOWN;
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }

        // Strategy 2: Reflective java.nio.file lstat (JDK 7+ / Android API 26+) with zero API-26
        // static references so Android lint remains clean for minSdk = 21.
        if (NioNoFollowProbe.AVAILABLE) {
            try {
                Object path = NioNoFollowProbe.FILE_TO_PATH.invoke(entry);
                Object attrs = NioNoFollowProbe.READ_ATTRIBUTES.invoke(
                        null, path, NioNoFollowProbe.BASIC_ATTRS_CLASS, NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
                if (Boolean.TRUE.equals(NioNoFollowProbe.IS_SYMLINK.invoke(attrs))) {
                    return EntryKind.SYMLINK;
                }
                if (Boolean.TRUE.equals(NioNoFollowProbe.IS_REGULAR_FILE.invoke(attrs))) {
                    return EntryKind.REGULAR_FILE;
                }
                if (Boolean.TRUE.equals(NioNoFollowProbe.IS_DIRECTORY.invoke(attrs))) {
                    return EntryKind.DIRECTORY;
                }
                return EntryKind.OTHER;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause != null && NioNoFollowProbe.NO_SUCH_FILE_CLASS.isInstance(cause)) {
                    return EntryKind.ABSENT;
                }
                return EntryKind.UNKNOWN;
            } catch (Throwable ignored) {
                return EntryKind.UNKNOWN;
            }
        }

        // Fail closed when neither no-follow lstat mechanism is available.
        return EntryKind.UNKNOWN;
    }

    private enum ClaimState {
        CLAIMING,
        CLAIMED
    }

    private static final class DbRestoreClaim {
        final ClaimState state;
        final String rootKey;
        String claimingSubdir;
        final Map<String, String> claimedSubdirs;

        DbRestoreClaim(
                ClaimState state,
                String rootKey,
                String claimingSubdir,
                Map<String, String> claimedSubdirs) {
            this.state = state;
            this.rootKey = rootKey;
            this.claimingSubdir = claimingSubdir;
            this.claimedSubdirs = new LinkedHashMap<>(claimedSubdirs);
        }

        static DbRestoreClaim claiming() {
            return new DbRestoreClaim(ClaimState.CLAIMING, null, null, Collections.emptyMap());
        }

        static DbRestoreClaim claimed(String rootKey) {
            return new DbRestoreClaim(ClaimState.CLAIMED, rootKey, null, Collections.emptyMap());
        }
    }

    static String formatDbRestoreClaimForTest(
            boolean claimed, String rootKey, String claimingSubdir, Map<String, String> claimedSubdirs) {
        DbRestoreClaim claim = new DbRestoreClaim(
                claimed ? ClaimState.CLAIMED : ClaimState.CLAIMING,
                claimed ? rootKey : null,
                claimed ? claimingSubdir : null,
                claimed && claimedSubdirs != null ? claimedSubdirs : Collections.emptyMap());
        return serializeDbRestoreClaim(claim);
    }

    private static String serializeDbRestoreClaim(DbRestoreClaim claim) {
        StringBuilder sb = new StringBuilder();
        sb.append("version=1\n");
        sb.append("state=").append(claim.state == ClaimState.CLAIMED ? "claimed" : "claiming").append('\n');
        if (claim.state == ClaimState.CLAIMED) {
            sb.append("root_key=").append(encodeUtf8Base64(claim.rootKey)).append('\n');
            if (claim.claimingSubdir != null) {
                sb.append("claiming_subdir=").append(encodeUtf8Base64(claim.claimingSubdir)).append('\n');
            }
            for (Map.Entry<String, String> entry : claim.claimedSubdirs.entrySet()) {
                sb.append("subdir=")
                        .append(encodeUtf8Base64(entry.getKey()))
                        .append(':')
                        .append(encodeUtf8Base64(entry.getValue()))
                        .append('\n');
            }
        }
        return sb.toString();
    }

    private static void writeDbRestoreClaim(
            File claimMarker, File rollbackDir, String dbName, DbRestoreClaim claim) throws IOException {
        File tmp = new File(rollbackDir, DB_RESTORE_CLAIM_TMP_PREFIX + dbName + "-" + UUID.randomUUID());
        writeAtomicBytesWithTemp(
                claimMarker, tmp, serializeDbRestoreClaim(claim).getBytes(StandardCharsets.UTF_8));
    }

    private static DbRestoreClaim readDbRestoreClaim(File claimMarker) {
        if (!isRealRegularFile(claimMarker) || !claimMarker.canRead()) {
            return null;
        }
        try {
            String text = new String(readAllBytes(claimMarker), StandardCharsets.UTF_8);
            boolean sawVersion = false;
            ClaimState state = null;
            String rootKey = null;
            String claimingSubdir = null;
            Map<String, String> claimedSubdirs = new LinkedHashMap<>();
            for (String rawLine : text.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    return null;
                }
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if ("version".equals(key)) {
                    if (sawVersion || !"1".equals(val)) {
                        return null;
                    }
                    sawVersion = true;
                } else if ("state".equals(key)) {
                    if (state != null) {
                        return null;
                    }
                    if ("claiming".equals(val)) {
                        state = ClaimState.CLAIMING;
                    } else if ("claimed".equals(val)) {
                        state = ClaimState.CLAIMED;
                    } else {
                        return null;
                    }
                } else if ("root_key".equals(key)) {
                    if (rootKey != null) {
                        return null;
                    }
                    rootKey = decodeUtf8Base64(val);
                    if (rootKey == null || rootKey.isEmpty()) {
                        return null;
                    }
                } else if ("claiming_subdir".equals(key)) {
                    if (claimingSubdir != null) {
                        return null;
                    }
                    claimingSubdir = decodeUtf8Base64(val);
                    if (!isValidSafeRelativePath(claimingSubdir)) {
                        return null;
                    }
                } else if ("subdir".equals(key)) {
                    int colon = val.indexOf(':');
                    if (colon <= 0 || colon >= val.length() - 1 || val.indexOf(':', colon + 1) >= 0) {
                        return null;
                    }
                    String relPath = decodeUtf8Base64(val.substring(0, colon));
                    String dirKey = decodeUtf8Base64(val.substring(colon + 1));
                    if (!isValidSafeRelativePath(relPath)
                            || dirKey == null
                            || dirKey.isEmpty()
                            || claimedSubdirs.containsKey(relPath)) {
                        return null;
                    }
                    claimedSubdirs.put(relPath, dirKey);
                } else {
                    return null;
                }
            }
            if (!sawVersion || state == null) {
                return null;
            }
            if (state == ClaimState.CLAIMING) {
                if (rootKey != null || claimingSubdir != null || !claimedSubdirs.isEmpty()) {
                    return null;
                }
            } else {
                if (rootKey == null || rootKey.isEmpty()) {
                    return null;
                }
                if (claimingSubdir != null && claimedSubdirs.containsKey(claimingSubdir)) {
                    return null;
                }
            }
            return new DbRestoreClaim(state, rootKey, claimingSubdir, claimedSubdirs);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String encodeUtf8Base64(String value) {
        return BaseEncoding.base64().encode(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeUtf8Base64(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return null;
        }
        try {
            byte[] decoded = BaseEncoding.base64().decode(b64);
            return new String(decoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isValidSafeRelativePath(String relPath) {
        if (relPath == null || relPath.isEmpty() || relPath.indexOf('\0') >= 0
                || relPath.startsWith("/") || relPath.endsWith("/")) {
            return false;
        }
        for (String seg : relPath.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || seg.indexOf(File.separatorChar) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static File resolveSafeRelativePath(File root, String relPath) {
        if (root == null || !isValidSafeRelativePath(relPath)) {
            return null;
        }
        File current = root;
        for (String seg : relPath.split("/", -1)) {
            current = new File(current, seg);
        }
        return current;
    }

    static String readDirectoryKeyNoFollow(File dir) {
        if (dir == null) {
            return null;
        }
        try {
            StructStat st = Os.lstat(dir.getPath());
            if (st != null) {
                if (!OsConstants.S_ISDIR(st.st_mode)) {
                    return null;
                }
                return st.st_dev + ":" + st.st_ino;
            }
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }
        if (NioNoFollowProbe.AVAILABLE) {
            try {
                Object path = NioNoFollowProbe.FILE_TO_PATH.invoke(dir);
                Object attrs = NioNoFollowProbe.READ_ATTRIBUTES.invoke(
                        null, path, NioNoFollowProbe.BASIC_ATTRS_CLASS, NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
                if (!Boolean.TRUE.equals(NioNoFollowProbe.IS_DIRECTORY.invoke(attrs))
                        || Boolean.TRUE.equals(NioNoFollowProbe.IS_SYMLINK.invoke(attrs))) {
                    return null;
                }
                Object key = NioNoFollowProbe.FILE_KEY.invoke(attrs);
                if (key == null) {
                    return null;
                }
                String raw = key.toString();
                if (raw == null || raw.isEmpty() || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) {
                    return null;
                }
                return raw;
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isEmptyRealDirectory(File dir) {
        if (probeEntryNoFollow(dir) != EntryKind.DIRECTORY) {
            return false;
        }
        String[] entries = dir.list();
        return entries != null && entries.length == 0;
    }

    /**
     * Atomically creates {@code dir} with read-only claiming mode {@code 0500} ({@code r-x------})
     * via {@code mkdir(2)}, failing with {@code EEXIST} if any file, symlink, or empty/populated
     * directory already exists. Owner-read/execute without owner-write distinguishes an unclaimed
     * in-flight restore directory from ordinary {@code 0700}/{@code 0755} directories created by
     * Syncthing or external processes until its inode key is durably pinned into {@code claimMarker}.
     */
    static boolean createClaimingDirectoryNoReplace(File dir) {
        if (dir == null) {
            return false;
        }
        File parent = dir.getParentFile();
        // Guard void Os.mkdir with Os.lstat(parent) != null for mockable android.jar stubs.
        try {
            if (parent != null && Os.lstat(parent.getPath()) != null) {
                Os.mkdir(dir.getPath(), 0500);
                return true;
            }
        } catch (ErrnoException e) {
            return false;
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }
        if (NioNoFollowProbe.POSIX_DIR_AVAILABLE) {
            try {
                Object path = NioNoFollowProbe.FILE_TO_PATH.invoke(dir);
                NioNoFollowProbe.FILES_CREATE_DIRECTORY.invoke(
                        null, path, NioNoFollowProbe.MODE_0500_ATTR_ARRAY);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    /**
     * Reads the inode/file key of {@code dir} ONLY when it is an empty real directory (not a
     * symlink) with exact full 12-bit Unix mode {@code 0500} ({@code (mode & 07777) == 0500},
     * rejecting setuid/setgid/sticky bits and ordinary {@code 0700}/{@code 0755} directories).
     * Fails closed with {@code null} when exact mode cannot be verified or any check fails.
     */
    private static String readClaimingDirectoryKeyIfValid(File dir) {
        if (dir == null || !isEmptyRealDirectory(dir)) {
            return null;
        }
        String key = readExactMode0500DirectoryKeyNoFollow(dir);
        if (key == null) {
            return null;
        }
        return isEmptyRealDirectory(dir) ? key : null;
    }

    private static String readExactMode0500DirectoryKeyNoFollow(File dir) {
        if (dir == null) {
            return null;
        }
        // Strategy 1: Native Android API 21+ Os.lstat (single syscall for full 12-bit mode + dev:ino).
        try {
            StructStat st = Os.lstat(dir.getPath());
            if (st != null) {
                if (!OsConstants.S_ISDIR(st.st_mode) || ((st.st_mode & 07777) != 0500)) {
                    return null;
                }
                return st.st_dev + ":" + st.st_ino;
            }
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }
        // Strategy 2: Reflective NIO unix:mode,fileKey,isDirectory,isSymbolicLink (single lstat,
        // verifying all 12 bits including setuid/setgid/sticky; fails closed if unix view unavailable).
        if (NioNoFollowProbe.POSIX_DIR_AVAILABLE && NioNoFollowProbe.FILES_READ_ATTRIBUTES_MAP != null) {
            try {
                Object path = NioNoFollowProbe.FILE_TO_PATH.invoke(dir);
                @SuppressWarnings("unchecked")
                Map<String, Object> attrs = (Map<String, Object>) NioNoFollowProbe.FILES_READ_ATTRIBUTES_MAP.invoke(
                        null,
                        path,
                        "unix:mode,fileKey,isDirectory,isSymbolicLink",
                        NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
                if (attrs == null
                        || !Boolean.TRUE.equals(attrs.get("isDirectory"))
                        || Boolean.TRUE.equals(attrs.get("isSymbolicLink"))) {
                    return null;
                }
                Object modeObj = attrs.get("mode");
                Object keyObj = attrs.get("fileKey");
                if (!(modeObj instanceof Number) || keyObj == null) {
                    return null;
                }
                if ((((Number) modeObj).intValue() & 07777) != 0500) {
                    return null;
                }
                String raw = keyObj.toString();
                if (raw == null || raw.isEmpty() || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) {
                    return null;
                }
                return raw;
            } catch (Throwable ignored) {
                return null;
            }
        }
        // Fail closed when exact full Unix mode cannot be verified.
        return null;
    }

    private static boolean isClaimingDirectoryModeNoFollow(File dir) {
        return readExactMode0500DirectoryKeyNoFollow(dir) != null;
    }

    private static boolean promoteClaimedDirectoryMode(File dir, String expectedKey) {
        if (dir == null || expectedKey == null || expectedKey.isEmpty()) {
            return false;
        }
        try {
            StructStat st = Os.lstat(dir.getPath());
            if (st != null) {
                if (!OsConstants.S_ISDIR(st.st_mode)
                        || !expectedKey.equals(st.st_dev + ":" + st.st_ino)) {
                    return false;
                }
                if ((st.st_mode & 07777) != 0700) {
                    Os.chmod(dir.getPath(), 0700);
                }
                return true;
            }
        } catch (ErrnoException e) {
            return false;
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }
        if (NioNoFollowProbe.POSIX_DIR_AVAILABLE) {
            try {
                String actualKey = readDirectoryKeyNoFollow(dir);
                if (actualKey == null || !expectedKey.equals(actualKey)) {
                    return false;
                }
                Object path = NioNoFollowProbe.FILE_TO_PATH.invoke(dir);
                NioNoFollowProbe.FILES_SET_POSIX_PERMS.invoke(
                        null, path, NioNoFollowProbe.MODE_0700_PERMS);
                return expectedKey.equals(readDirectoryKeyNoFollow(dir));
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    /**
     * Moves a directory without replacing any existing destination: atomically claims {@code destDir}
     * with {@code mkdir(2)} (failing with EEXIST if any file, symlink, or empty/populated directory
     * already exists there) and moves child files via atomic no-replace {@code link(2)}+{@code unlink(2)}.
     */
    private static boolean moveDirectoryNoReplace(File srcDir, File destDir) {
        if (probeEntryNoFollow(srcDir) != EntryKind.DIRECTORY) {
            return false;
        }
        if (probeEntryNoFollow(destDir) != EntryKind.ABSENT) {
            return false;
        }
        if (!destDir.mkdir()) {
            return false;
        }
        if (!moveDirectoryChildrenResumableNoReplace(srcDir, destDir, "", null, null, null, null)) {
            return false;
        }
        return srcDir.delete();
    }

    /**
     * Durably resumable no-replace database directory restore used during rollback.
     *
     * <p>Two-phase write-ahead claim protocol:
     * <ol>
     *   <li>Persist {@code state=claiming} in {@code claimMarker} BEFORE calling atomic
     *       {@code mkdir(liveDb, 0500)}. Fresh claims NEVER probe-and-skip {@code mkdir(2)}, so
     *       any concurrent directory (even empty) triggers {@code EEXIST}, deletes the claiming
     *       marker, and fails closed preserving both directories.</li>
     *   <li>On restart in {@code state=claiming}, only an absent {@code liveDb} or an empty
     *       read-only {@code 0500} claiming directory is accepted; ordinary {@code 0700}/{@code 0755}
     *       or populated unrelated directories are rejected in preflight.</li>
     *   <li>Pin the created directory's inode key into {@code state=claimed}, promote mode to
     *       {@code 0700}, finalize any pending {@code claiming_subdir} BEFORE enumerating siblings,
     *       and move regular files via atomic no-replace {@code link(2)}+{@code unlink(2)} (and
     *       nested subdirectories via the same write-ahead {@code 0500} claim protocol).</li>
     * </ol>
     */
    private static boolean restoreDirectoryResumableNoReplace(
            File savedDb,
            File liveDb,
            File claimMarker,
            File rollbackDir,
            String dbName,
            FileOps ops,
            ClaimProgressHook claimHook) {
        DbRestoreClaim claim;
        boolean freshClaim = false;
        EntryKind claimKind = probeEntryNoFollow(claimMarker);
        if (claimKind == EntryKind.ABSENT) {
            if (probeEntryNoFollow(savedDb) != EntryKind.DIRECTORY
                    || probeEntryNoFollow(liveDb) != EntryKind.ABSENT) {
                return false;
            }
            claim = DbRestoreClaim.claiming();
            try {
                writeDbRestoreClaim(claimMarker, rollbackDir, dbName, claim);
            } catch (IOException | RuntimeException e) {
                return false;
            }
            freshClaim = true;
        } else if (claimKind == EntryKind.REGULAR_FILE) {
            claim = readDbRestoreClaim(claimMarker);
            if (claim == null) {
                return false;
            }
        } else {
            return false;
        }

        if (claim.state == ClaimState.CLAIMING) {
            if (freshClaim) {
                // Fresh claim: always call atomic mkdir(0500) directly without probing liveDb first.
                claimHook.beforeRootMkdir(savedDb, liveDb, claimMarker);
                if (!createClaimingDirectoryNoReplace(liveDb)) {
                    ops.deleteRecursively(claimMarker);
                    return false;
                }
                claimHook.afterRootMkdirBeforeClaimedWrite(savedDb, liveDb, claimMarker);
            } else {
                EntryKind liveKind = probeEntryNoFollow(liveDb);
                if (liveKind == EntryKind.ABSENT) {
                    claimHook.beforeRootMkdir(savedDb, liveDb, claimMarker);
                    if (!createClaimingDirectoryNoReplace(liveDb)) {
                        ops.deleteRecursively(claimMarker);
                        return false;
                    }
                    claimHook.afterRootMkdirBeforeClaimedWrite(savedDb, liveDb, claimMarker);
                } else if (!(liveKind == EntryKind.DIRECTORY
                        && isEmptyRealDirectory(liveDb)
                        && isClaimingDirectoryModeNoFollow(liveDb))) {
                    return false;
                }
            }
            // Validate emptiness and exact 12-bit claiming mode 0500 BEFORE pinning the inode key,
            // so a directory replaced after mkdir(0500) with an ordinary 0700/0755 or special-bit
            // directory cannot be journaled or populated.
            String rootKey = readClaimingDirectoryKeyIfValid(liveDb);
            if (rootKey == null) {
                return false;
            }
            claim = DbRestoreClaim.claimed(rootKey);
            try {
                writeDbRestoreClaim(claimMarker, rollbackDir, dbName, claim);
            } catch (IOException | RuntimeException e) {
                return false;
            }
            if (!promoteClaimedDirectoryMode(liveDb, rootKey)) {
                return false;
            }
        }

        String actualRootKey = readDirectoryKeyNoFollow(liveDb);
        if (actualRootKey == null || !claim.rootKey.equals(actualRootKey)) {
            return false;
        }
        if (isClaimingDirectoryModeNoFollow(liveDb) && !promoteClaimedDirectoryMode(liveDb, claim.rootKey)) {
            return false;
        }
        for (Map.Entry<String, String> entry : claim.claimedSubdirs.entrySet()) {
            File claimedSub = resolveSafeRelativePath(liveDb, entry.getKey());
            String actualSubKey = readDirectoryKeyNoFollow(claimedSub);
            if (actualSubKey == null || !entry.getValue().equals(actualSubKey)) {
                return false;
            }
            if (isClaimingDirectoryModeNoFollow(claimedSub)
                    && !promoteClaimedDirectoryMode(claimedSub, entry.getValue())) {
                return false;
            }
        }

        // Resume any pending child-directory claim BEFORE enumerating siblings so directory
        // listing order can never overwrite claim.claimingSubdir.
        if (claim.claimingSubdir != null) {
            if (!finalizePendingChildClaim(savedDb, liveDb, claim, claimMarker, rollbackDir, dbName)) {
                return false;
            }
        }

        EntryKind savedKind = probeEntryNoFollow(savedDb);
        if (savedKind == EntryKind.DIRECTORY) {
            if (!moveDirectoryChildrenResumableNoReplace(
                    savedDb, liveDb, "", claim, claimMarker, rollbackDir, dbName)) {
                return false;
            }
            if (!savedDb.delete()) {
                return false;
            }
        } else if (savedKind != EntryKind.ABSENT) {
            return false;
        }

        ops.deleteRecursively(claimMarker);
        return probeEntryNoFollow(claimMarker) == EntryKind.ABSENT
                && probeEntryNoFollow(liveDb) == EntryKind.DIRECTORY;
    }

    private static boolean finalizePendingChildClaim(
            File savedDb,
            File liveDb,
            DbRestoreClaim claim,
            File claimMarker,
            File rollbackDir,
            String dbName) {
        String relPath = claim.claimingSubdir;
        File savedSub = resolveSafeRelativePath(savedDb, relPath);
        File liveSub = resolveSafeRelativePath(liveDb, relPath);
        if (!isRealDirectory(savedSub) || liveSub == null) {
            return false;
        }
        EntryKind subKind = probeEntryNoFollow(liveSub);
        if (subKind == EntryKind.ABSENT) {
            if (!createClaimingDirectoryNoReplace(liveSub)) {
                clearClaimingSubdirBestEffort(claim, claimMarker, rollbackDir, dbName);
                return false;
            }
        } else if (!(subKind == EntryKind.DIRECTORY
                && isEmptyRealDirectory(liveSub)
                && isClaimingDirectoryModeNoFollow(liveSub))) {
            return false;
        }
        String subKey = readClaimingDirectoryKeyIfValid(liveSub);
        if (subKey == null) {
            return false;
        }
        claim.claimingSubdir = null;
        claim.claimedSubdirs.put(relPath, subKey);
        try {
            writeDbRestoreClaim(claimMarker, rollbackDir, dbName, claim);
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return promoteClaimedDirectoryMode(liveSub, subKey);
    }

    private static boolean moveDirectoryChildrenResumableNoReplace(
            File srcDir,
            File destDir,
            String relPrefix,
            DbRestoreClaim claim,
            File claimMarker,
            File rollbackDir,
            String dbName) {
        File[] children = srcDir.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            EntryKind childKind = probeEntryNoFollow(child);
            File childDest = new File(destDir, child.getName());
            if (childKind == EntryKind.REGULAR_FILE) {
                if (!moveRegularFileNoReplaceResumable(child, childDest)) {
                    return false;
                }
            } else if (childKind == EntryKind.DIRECTORY) {
                String relPath = relPrefix.isEmpty() ? child.getName() : relPrefix + "/" + child.getName();
                if (!ensureClaimedChildDirectory(childDest, relPath, claim, claimMarker, rollbackDir, dbName)) {
                    return false;
                }
                if (!moveDirectoryChildrenResumableNoReplace(
                        child, childDest, relPath, claim, claimMarker, rollbackDir, dbName)) {
                    return false;
                }
                if (!child.delete()) {
                    return false;
                }
            } else {
                // Refuse symlinks or special files inside database directories.
                return false;
            }
        }
        return true;
    }

    private static boolean ensureClaimedChildDirectory(
            File childDest,
            String relPath,
            DbRestoreClaim claim,
            File claimMarker,
            File rollbackDir,
            String dbName) {
        if (claim == null) {
            // Non-resumable single-shot move into a freshly created destination: childDest must not exist.
            return probeEntryNoFollow(childDest) == EntryKind.ABSENT && childDest.mkdir();
        }

        String recordedKey = claim.claimedSubdirs.get(relPath);
        if (recordedKey != null) {
            String actualKey = readDirectoryKeyNoFollow(childDest);
            if (actualKey == null || !recordedKey.equals(actualKey)) {
                return false;
            }
            return !isClaimingDirectoryModeNoFollow(childDest)
                    || promoteClaimedDirectoryMode(childDest, recordedKey);
        }

        // Unclaimed child directory: never merge with any pre-existing directory at childDest.
        if (claim.claimingSubdir != null || probeEntryNoFollow(childDest) != EntryKind.ABSENT) {
            return false;
        }
        claim.claimingSubdir = relPath;
        try {
            writeDbRestoreClaim(claimMarker, rollbackDir, dbName, claim);
        } catch (IOException | RuntimeException e) {
            claim.claimingSubdir = null;
            return false;
        }
        // Fresh child claim: unconditionally invoke atomic mkdir(0500) without re-probing childDest.
        if (!createClaimingDirectoryNoReplace(childDest)) {
            clearClaimingSubdirBestEffort(claim, claimMarker, rollbackDir, dbName);
            return false;
        }
        // Validate emptiness and exact 12-bit claiming mode 0500 BEFORE pinning the child inode key.
        String subKey = readClaimingDirectoryKeyIfValid(childDest);
        if (subKey == null) {
            return false;
        }
        claim.claimingSubdir = null;
        claim.claimedSubdirs.put(relPath, subKey);
        try {
            writeDbRestoreClaim(claimMarker, rollbackDir, dbName, claim);
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return promoteClaimedDirectoryMode(childDest, subKey);
    }

    private static void clearClaimingSubdirBestEffort(
            DbRestoreClaim claim, File claimMarker, File rollbackDir, String dbName) {
        claim.claimingSubdir = null;
        try {
            writeDbRestoreClaim(claimMarker, rollbackDir, dbName, claim);
        } catch (IOException | RuntimeException ignored) {
            // Caller is already failing closed.
        }
    }

    /**
     * Atomically moves regular file {@code src} to {@code dest} without replacing an existing
     * distinct file: creates hard link {@code dest -> src} ({@code EEXIST} on collision), resumes
     * cleanly if {@code dest} already points to the exact same inode as {@code src}, and unlinks
     * {@code src} only once {@code dest} is linked.
     */
    private static boolean moveRegularFileNoReplaceResumable(File src, File dest) {
        if (probeEntryNoFollow(src) != EntryKind.REGULAR_FILE) {
            return false;
        }
        LinkOutcome outcome = createHardLinkNoReplace(src, dest);
        if (outcome == LinkOutcome.LINKED) {
            return src.delete();
        }
        if (outcome == LinkOutcome.ALREADY_EXISTS && sameInodeNoFollow(src, dest)) {
            // Interrupted after link(2) and before unlink(2): identical inode, safe to finish unlink.
            return src.delete();
        }
        return false;
    }

    private enum LinkOutcome {
        LINKED,
        ALREADY_EXISTS,
        FAILED
    }

    private static LinkOutcome createHardLinkNoReplace(File existingSrc, File newDest) {
        // Strategy 1: Native Android API 21+ Os.link(oldPath, newPath) — guard with Os.lstat != null
        // because void Os.link is a no-op on pure-JVM mockable android.jar stubs.
        try {
            if (Os.lstat(existingSrc.getPath()) != null) {
                Os.link(existingSrc.getPath(), newDest.getPath());
                return LinkOutcome.LINKED;
            }
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.EEXIST) {
                return LinkOutcome.ALREADY_EXISTS;
            }
            return LinkOutcome.FAILED;
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }

        // Strategy 2: Reflective NIO Files.createLink(link, existing) (note: dest first, src second).
        if (NioNoFollowProbe.CREATE_LINK_AVAILABLE) {
            try {
                Object destPath = NioNoFollowProbe.FILE_TO_PATH.invoke(newDest);
                Object srcPath = NioNoFollowProbe.FILE_TO_PATH.invoke(existingSrc);
                NioNoFollowProbe.FILES_CREATE_LINK.invoke(null, destPath, srcPath);
                return LinkOutcome.LINKED;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause != null && NioNoFollowProbe.FILE_ALREADY_EXISTS_CLASS.isInstance(cause)) {
                    return LinkOutcome.ALREADY_EXISTS;
                }
                return LinkOutcome.FAILED;
            } catch (Throwable ignored) {
                return LinkOutcome.FAILED;
            }
        }
        return LinkOutcome.FAILED;
    }

    private static boolean sameInodeNoFollow(File a, File b) {
        try {
            StructStat stA = Os.lstat(a.getPath());
            StructStat stB = Os.lstat(b.getPath());
            if (stA != null && stB != null) {
                return OsConstants.S_ISREG(stA.st_mode)
                        && OsConstants.S_ISREG(stB.st_mode)
                        && stA.st_dev == stB.st_dev
                        && stA.st_ino == stB.st_ino;
            }
        } catch (Throwable ignored) {
            // Fall through to Strategy 2 on non-Android JVMs.
        }
        if (NioNoFollowProbe.AVAILABLE) {
            try {
                Object pathA = NioNoFollowProbe.FILE_TO_PATH.invoke(a);
                Object pathB = NioNoFollowProbe.FILE_TO_PATH.invoke(b);
                Object attrsA = NioNoFollowProbe.READ_ATTRIBUTES.invoke(
                        null, pathA, NioNoFollowProbe.BASIC_ATTRS_CLASS, NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
                Object attrsB = NioNoFollowProbe.READ_ATTRIBUTES.invoke(
                        null, pathB, NioNoFollowProbe.BASIC_ATTRS_CLASS, NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
                if (!Boolean.TRUE.equals(NioNoFollowProbe.IS_REGULAR_FILE.invoke(attrsA))
                        || !Boolean.TRUE.equals(NioNoFollowProbe.IS_REGULAR_FILE.invoke(attrsB))) {
                    return false;
                }
                Object keyA = NioNoFollowProbe.FILE_KEY.invoke(attrsA);
                Object keyB = NioNoFollowProbe.FILE_KEY.invoke(attrsB);
                return keyA != null && keyA.equals(keyB);
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean entryExistsNoFollow(File entry) {
        EntryKind kind = probeEntryNoFollow(entry);
        return kind != EntryKind.ABSENT;
    }

    private static boolean isRealRegularFile(File entry) {
        return probeEntryNoFollow(entry) == EntryKind.REGULAR_FILE;
    }

    private static boolean isRealDirectory(File entry) {
        return probeEntryNoFollow(entry) == EntryKind.DIRECTORY;
    }

    private static boolean hasOnlyRegularRequiredTargets(File directory) {
        if (directory == null || !directory.isDirectory()) {
            return false;
        }
        for (String name : REQUIRED_FILES) {
            EntryKind kind = probeEntryNoFollow(new File(directory, name));
            if (kind != EntryKind.ABSENT && kind != EntryKind.REGULAR_FILE) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasOnlyRealDatabaseDirectories(File directory) {
        if (directory == null || !directory.isDirectory()) {
            return false;
        }
        for (String dbName : DATABASE_ENTRIES) {
            EntryKind kind = probeEntryNoFollow(new File(directory, dbName));
            if (kind != EntryKind.ABSENT && kind != EntryKind.DIRECTORY) {
                return false;
            }
        }
        return true;
    }

    private static boolean validateRollbackConsistency(
            File targetDir,
            File rollbackDir,
            RollbackManifest manifest,
            boolean allowDbEntries) {
        if (!allowDbEntries && !manifest.movedDbs.isEmpty()) {
            return false;
        }
        if (!hasOnlyRegularRequiredTargets(targetDir)) {
            return false;
        }
        for (String name : manifest.hadFiles) {
            if (!isRealRegularFile(new File(rollbackDir, name))) {
                return false;
            }
        }
        if (manifest.originalsValid) {
            if (manifest.hadFiles.size() != REQUIRED_FILES.length
                    || !validateBackupSetFiles(rollbackDir).valid) {
                return false;
            }
        }
        if (allowDbEntries) {
            for (String dbName : manifest.movedDbs) {
                File savedDb = new File(rollbackDir, dbName);
                File liveDb = new File(targetDir, dbName);
                File claimMarker = new File(rollbackDir, DB_RESTORE_CLAIMED_PREFIX + dbName);
                EntryKind savedKind = probeEntryNoFollow(savedDb);
                EntryKind liveKind = probeEntryNoFollow(liveDb);
                EntryKind claimKind = probeEntryNoFollow(claimMarker);
                if (claimKind == EntryKind.REGULAR_FILE) {
                    DbRestoreClaim claim = readDbRestoreClaim(claimMarker);
                    if (claim == null) {
                        return false;
                    }
                    if (claim.state == ClaimState.CLAIMING) {
                        if (savedKind != EntryKind.DIRECTORY) {
                            return false;
                        }
                        boolean validClaiming = (liveKind == EntryKind.ABSENT)
                                || (liveKind == EntryKind.DIRECTORY
                                        && isEmptyRealDirectory(liveDb)
                                        && isClaimingDirectoryModeNoFollow(liveDb));
                        if (!validClaiming || !validateSavedSubtreeClean(savedDb)) {
                            return false;
                        }
                    } else {
                        if (liveKind != EntryKind.DIRECTORY) {
                            return false;
                        }
                        String actualRootKey = readDirectoryKeyNoFollow(liveDb);
                        if (actualRootKey == null || !claim.rootKey.equals(actualRootKey)) {
                            return false;
                        }
                        if (savedKind != EntryKind.DIRECTORY && savedKind != EntryKind.ABSENT) {
                            return false;
                        }
                        for (Map.Entry<String, String> entry : claim.claimedSubdirs.entrySet()) {
                            File claimedSub = resolveSafeRelativePath(liveDb, entry.getKey());
                            String actualSubKey = readDirectoryKeyNoFollow(claimedSub);
                            if (actualSubKey == null || !entry.getValue().equals(actualSubKey)) {
                                return false;
                            }
                        }
                        if (claim.claimingSubdir != null) {
                            if (savedKind != EntryKind.DIRECTORY) {
                                return false;
                            }
                            File savedClaimingSub = resolveSafeRelativePath(savedDb, claim.claimingSubdir);
                            File liveClaimingSub = resolveSafeRelativePath(liveDb, claim.claimingSubdir);
                            if (!isRealDirectory(savedClaimingSub) || liveClaimingSub == null) {
                                return false;
                            }
                            EntryKind liveSubKind = probeEntryNoFollow(liveClaimingSub);
                            if (liveSubKind != EntryKind.ABSENT
                                    && !(liveSubKind == EntryKind.DIRECTORY
                                            && isEmptyRealDirectory(liveClaimingSub)
                                            && isClaimingDirectoryModeNoFollow(liveClaimingSub))) {
                                return false;
                            }
                        }
                        if (savedKind == EntryKind.DIRECTORY
                                && !validatePendingSavedTreeAgainstLive(savedDb, liveDb, "", claim)) {
                            return false;
                        }
                    }
                } else if (claimKind == EntryKind.ABSENT) {
                    boolean validInRollback = (savedKind == EntryKind.DIRECTORY && liveKind == EntryKind.ABSENT);
                    boolean validInLive = (savedKind == EntryKind.ABSENT && liveKind == EntryKind.DIRECTORY);
                    if (!validInRollback && !validInLive) {
                        return false;
                    }
                } else {
                    return false;
                }
            }
        }
        File[] rollbackEntries = rollbackDir.listFiles();
        if (rollbackEntries == null) {
            return false;
        }
        for (File entry : rollbackEntries) {
            String name = entry.getName();
            if (ROLLBACK_MANIFEST_FILE.equals(name)) {
                if (!isRealRegularFile(entry)) {
                    return false;
                }
            } else if (manifest.hadFiles.contains(name)) {
                if (!isRealRegularFile(entry)) {
                    return false;
                }
            } else if (allowDbEntries && manifest.movedDbs.contains(name)) {
                if (!isRealDirectory(entry)) {
                    return false;
                }
            } else if (allowDbEntries && name.startsWith(DB_RESTORE_CLAIMED_PREFIX)
                    && manifest.movedDbs.contains(name.substring(DB_RESTORE_CLAIMED_PREFIX.length()))) {
                if (!isRealRegularFile(entry)) {
                    return false;
                }
            } else if (allowDbEntries && isClaimTempFileForMovedDb(name, manifest.movedDbs)) {
                if (!isRealRegularFile(entry)) {
                    return false;
                }
            } else {
                // Rollback directory contains a file or database not accounted for by the manifest.
                return false;
            }
        }
        return true;
    }

    private static boolean validatePendingSavedTreeAgainstLive(
            File savedDir, File liveDir, String relPrefix, DbRestoreClaim claim) {
        File[] children = savedDir.listFiles();
        if (children == null) {
            return false;
        }
        for (File savedChild : children) {
            EntryKind savedKind = probeEntryNoFollow(savedChild);
            File liveChild = new File(liveDir, savedChild.getName());
            EntryKind liveKind = probeEntryNoFollow(liveChild);
            if (savedKind == EntryKind.REGULAR_FILE) {
                if (liveKind != EntryKind.ABSENT
                        && !(liveKind == EntryKind.REGULAR_FILE && sameInodeNoFollow(savedChild, liveChild))) {
                    return false;
                }
            } else if (savedKind == EntryKind.DIRECTORY) {
                String relPath = relPrefix.isEmpty() ? savedChild.getName() : relPrefix + "/" + savedChild.getName();
                String expectedKey = claim.claimedSubdirs.get(relPath);
                if (expectedKey != null) {
                    if (liveKind != EntryKind.DIRECTORY
                            || !expectedKey.equals(readDirectoryKeyNoFollow(liveChild))) {
                        return false;
                    }
                    if (!validatePendingSavedTreeAgainstLive(savedChild, liveChild, relPath, claim)) {
                        return false;
                    }
                } else if (relPath.equals(claim.claimingSubdir)) {
                    if (liveKind != EntryKind.ABSENT
                            && !(liveKind == EntryKind.DIRECTORY
                                    && isEmptyRealDirectory(liveChild)
                                    && isClaimingDirectoryModeNoFollow(liveChild))) {
                        return false;
                    }
                    if (!validateSavedSubtreeClean(savedChild)) {
                        return false;
                    }
                } else {
                    // Unclaimed child directory must not collide with any pre-existing directory/entry.
                    if (liveKind != EntryKind.ABSENT) {
                        return false;
                    }
                    if (!validateSavedSubtreeClean(savedChild)) {
                        return false;
                    }
                }
            } else {
                return false;
            }
        }
        return true;
    }

    private static boolean validateSavedSubtreeClean(File dir) {
        File[] children = dir.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            EntryKind kind = probeEntryNoFollow(child);
            if (kind == EntryKind.REGULAR_FILE) {
                continue;
            }
            if (kind == EntryKind.DIRECTORY) {
                if (!validateSavedSubtreeClean(child)) {
                    return false;
                }
            } else {
                return false;
            }
        }
        return true;
    }

    private static RollbackManifest readRollbackManifest(File manifestFile) {
        if (!isRealRegularFile(manifestFile) || !manifestFile.canRead()) {
            return null;
        }
        try {
            String text = new String(readAllBytes(manifestFile), StandardCharsets.UTF_8);
            boolean sawVersion = false;
            boolean sawHadFiles = false;
            boolean sawMovedDbs = false;
            boolean sawOriginalsValid = false;
            Set<String> hadFiles = new LinkedHashSet<>();
            Set<String> movedDbs = new LinkedHashSet<>();
            boolean originalsValid = false;
            for (String rawLine : text.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty()) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    return null;
                }
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if ("version".equals(key)) {
                    if (sawVersion || !"1".equals(val)) {
                        return null;
                    }
                    sawVersion = true;
                } else if ("had_files".equals(key)) {
                    if (sawHadFiles || !parseCsvStrict(val, hadFiles, REQUIRED_FILES)) {
                        return null;
                    }
                    sawHadFiles = true;
                } else if ("moved_dbs".equals(key)) {
                    if (sawMovedDbs || !parseCsvStrict(val, movedDbs, DATABASE_ENTRIES)) {
                        return null;
                    }
                    sawMovedDbs = true;
                } else if ("originals_valid".equals(key)) {
                    if (sawOriginalsValid) {
                        return null;
                    }
                    if ("true".equalsIgnoreCase(val)) {
                        originalsValid = true;
                    } else if ("false".equalsIgnoreCase(val)) {
                        originalsValid = false;
                    } else {
                        return null;
                    }
                    sawOriginalsValid = true;
                } else {
                    return null;
                }
            }
            if (!sawVersion || !sawHadFiles || !sawMovedDbs || !sawOriginalsValid) {
                return null;
            }
            return new RollbackManifest(hadFiles, movedDbs, originalsValid);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String joinCsv(Set<String> values) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String v : values) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(v);
        }
        return sb.toString();
    }

    private static boolean parseCsvStrict(String csv, Set<String> out, String[] allowed) {
        if (csv == null || csv.isEmpty()) {
            return true;
        }
        for (String part : csv.split(",", -1)) {
            String token = part.trim();
            if (token.isEmpty()) {
                return false;
            }
            boolean matched = false;
            for (String candidate : allowed) {
                if (candidate.equals(token)) {
                    if (!out.add(candidate)) {
                        return false;
                    }
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    /**
     * Identity-scoped database reset rule (fail-closed):
     * <ul>
     *   <li>{@link DatabaseResetDecision#RESET_DATABASE} ONLY when {@code homeDir} is truly empty
     *       (no existing config, keys, or database directories) OR when the existing
     *       {@code cert.pem} is readable/valid and has a different SHA-256 than the import.</li>
     *   <li>{@link DatabaseResetDecision#KEEP_DATABASE} when existing {@code cert.pem} matches
     *       the imported certificate SHA-256.</li>
     *   <li>{@link DatabaseResetDecision#ABORT_UNREADABLE_IDENTITY} when {@code homeDir} is
     *       populated yet {@code cert.pem} is missing, empty, unreadable, or unparseable.</li>
     * </ul>
     */
    static DatabaseResetDecision decideDatabaseResetForImport(File homeDir, byte[] importedCertSha256) {
        if (!hasAnyHomeState(homeDir)) {
            return DatabaseResetDecision.RESET_DATABASE;
        }
        File existingCertFile = new File(homeDir, Constants.PUBLIC_KEY_FILE);
        if (!isRealRegularFile(existingCertFile) || !existingCertFile.canRead() || existingCertFile.length() <= 0L) {
            return DatabaseResetDecision.ABORT_UNREADABLE_IDENTITY;
        }
        try {
            X509Certificate existingCert = parseCertificate(readAllBytes(existingCertFile));
            byte[] existingSha256 = sha256(existingCert.getEncoded());
            return Arrays.equals(existingSha256, importedCertSha256)
                    ? DatabaseResetDecision.KEEP_DATABASE
                    : DatabaseResetDecision.RESET_DATABASE;
        } catch (Exception e) {
            return DatabaseResetDecision.ABORT_UNREADABLE_IDENTITY;
        }
    }

    private static boolean hasAnyHomeState(File homeDir) {
        if (homeDir == null || !homeDir.isDirectory()) {
            return false;
        }
        for (String name : REQUIRED_FILES) {
            if (entryExistsNoFollow(new File(homeDir, name))) {
                return true;
            }
        }
        for (String dbName : DATABASE_ENTRIES) {
            if (entryExistsNoFollow(new File(homeDir, dbName))) {
                return true;
            }
        }
        return false;
    }

    static byte[] readCertificateSha256(File certFile) throws Exception {
        X509Certificate cert = parseCertificate(readAllBytes(certFile));
        return sha256(cert.getEncoded());
    }

    private static void validateConfigXml(File configFile) throws Exception {
        validateConfigXmlBytes(readAllBytes(configFile), DocumentBuilderFactory.newInstance());
    }

    /**
     * Strictly validates {@code config.xml} bytes as UTF-8 with DTD and entity declarations
     * forbidden, parsing from a decoded {@link StringReader} so minimum-API Android DOM parsers
     * that reject {@code disallow-doctype-decl} cannot re-detect UTF-16 or other encodings.
     */
    static void validateConfigXmlBytes(byte[] raw, DocumentBuilderFactory factory) throws Exception {
        if (raw == null || raw.length == 0) {
            throw new IOException("Empty config.xml");
        }
        // Reject UTF-32 and UTF-16 BOMs before decoding.
        if (raw.length >= 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            int b2 = raw[2] & 0xFF;
            int b3 = raw[3] & 0xFF;
            if ((b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF)
                    || (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00)) {
                throw new SAXException("UTF-32 XML encoding is forbidden in config.xml");
            }
        }
        if (raw.length >= 2) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) {
                throw new SAXException("UTF-16 XML encoding is forbidden in config.xml");
            }
        }
        int offset = 0;
        if (raw.length >= 3
                && (raw[0] & 0xFF) == 0xEF
                && (raw[1] & 0xFF) == 0xBB
                && (raw[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        for (int i = offset; i < raw.length; i++) {
            if (raw[i] == 0x00) {
                throw new SAXException("NUL byte is forbidden in UTF-8 config.xml");
            }
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String text = decoder.decode(ByteBuffer.wrap(raw, offset, raw.length - offset)).toString();
        if (text.trim().isEmpty()) {
            throw new IOException("Empty config.xml");
        }

        if (text.startsWith("<?xml") && text.length() > 5 && Character.isWhitespace(text.charAt(5))) {
            int declEnd = text.indexOf("?>");
            if (declEnd < 0) {
                throw new SAXException("Unterminated XML declaration in config.xml");
            }
            String xmlDecl = text.substring(0, declEnd + 2);
            Matcher encodingMatcher = XML_ENCODING_PATTERN.matcher(xmlDecl);
            if (encodingMatcher.find()) {
                String declaredEncoding = encodingMatcher.group(2).trim().toUpperCase(Locale.US);
                if (!"UTF-8".equals(declaredEncoding)) {
                    throw new SAXException("Unsupported XML encoding declaration: " + declaredEncoding);
                }
            }
        }

        if (XML_FORBIDDEN_DECL_PATTERN.matcher(text).find()) {
            throw new SAXException("DTD/ENTITY declarations are forbidden in config.xml");
        }

        factory.setExpandEntityReferences(false);
        try {
            factory.setXIncludeAware(false);
        } catch (UnsupportedOperationException ignored) {
            // Some Android XML implementations do not support XInclude configuration.
        }
        setXmlFeatureSafely(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
        setXmlFeatureSafely(factory, "http://xml.org/sax/features/external-general-entities", false);
        setXmlFeatureSafely(factory, "http://xml.org/sax/features/external-parameter-entities", false);
        setXmlFeatureSafely(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setEntityResolver((publicId, systemId) -> {
            throw new SAXException("External XML entities are forbidden");
        });
        // Parse strictly from the already-validated UTF-8 character stream so the parser cannot
        // re-detect UTF-16 or any other byte encoding on Android API 21.
        Document doc = builder.parse(new InputSource(new StringReader(text)));
        if (doc == null || doc.getDoctype() != null
                || doc.getDocumentElement() == null
                || !"configuration".equals(doc.getDocumentElement().getTagName())) {
            throw new SAXException("Root element must be <configuration> without DOCTYPE");
        }
    }

    private static void setXmlFeatureSafely(DocumentBuilderFactory factory, String feature, boolean value) {
        try {
            factory.setFeature(feature, value);
        } catch (ParserConfigurationException ignored) {
            // Fall back to explicit DOCTYPE/ENTITY pre-check and throwing EntityResolver.
        }
    }

    private static X509Certificate validateCertAndKeyPair(File certFile, File keyFile) throws Exception {
        byte[] certBytes = readAllBytes(certFile);
        byte[] keyBytes = readAllBytes(keyFile);

        X509Certificate cert = parseCertificate(certBytes);
        byte[] spkiDer = extractSpkiFromCertificate(cert);
        byte[] ed25519CertPubKey = extractEd25519PublicKeyFromSpki(spkiDer);
        if (ed25519CertPubKey != null) {
            verifyEd25519KeyPairMatch(ed25519CertPubKey, keyBytes);
            return cert;
        }

        PublicKey publicKey = cert.getPublicKey();
        if (publicKey == null) {
            throw new IllegalArgumentException("Certificate has no public key");
        }
        PrivateKey privateKey = parsePrivateKey(keyBytes, publicKey);
        verifyKeyPairMatch(publicKey, privateKey);
        return cert;
    }

    private static byte[] extractSpkiFromCertificate(X509Certificate cert) throws Exception {
        // Read the untouched SubjectPublicKeyInfo bytes directly from TBSCertificate first,
        // because JDK 11's X509Key.getEncoded() re-encodes unknown OIDs (like Ed25519) with a
        // trailing DER NULL parameter in AlgorithmIdentifier.
        try {
            byte[] tbs = cert.getTBSCertificate();
            DerTlv outer = readDerTlv(tbs, 0, tbs.length);
            if (outer.tag == 0x30) {
                int pos = outer.valueOffset;
                int limit = outer.nextOffset;
                DerTlv field = readDerTlv(tbs, pos, limit);
                // Optional [0] EXPLICIT version
                if (field.tag == 0xA0) {
                    pos = field.nextOffset;
                    field = readDerTlv(tbs, pos, limit);
                }
                // serialNumber, signature, issuer, validity, subject (5 fields before subjectPublicKeyInfo)
                pos = field.nextOffset; // past serialNumber
                for (int i = 0; i < 4; i++) {
                    field = readDerTlv(tbs, pos, limit);
                    pos = field.nextOffset;
                }
                DerTlv spki = readDerTlv(tbs, pos, limit);
                if (spki.tag == 0x30) {
                    return Arrays.copyOfRange(tbs, spki.tlvOffset, spki.nextOffset);
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to PublicKey.getEncoded() below.
        }
        PublicKey pk = cert.getPublicKey();
        if (pk != null) {
            byte[] encoded = pk.getEncoded();
            if (encoded != null && encoded.length > 0) {
                return encoded;
            }
        }
        throw new IllegalArgumentException("Missing SubjectPublicKeyInfo in certificate");
    }

    /**
     * If {@code spkiDer} is an RFC 8410 Ed25519 {@code SubjectPublicKeyInfo}, returns its raw
     * 32-byte compressed public key; returns {@code null} if {@code spkiDer} uses another OID.
     */
    static byte[] extractEd25519PublicKeyFromSpki(byte[] spkiDer) {
        if (spkiDer == null || spkiDer.length == 0) {
            return null;
        }
        DerTlv outer = readDerTlv(spkiDer, 0, spkiDer.length);
        if (outer.tag != 0x30 || outer.nextOffset != spkiDer.length) {
            return null;
        }
        DerTlv algSeq = readDerTlv(spkiDer, outer.valueOffset, outer.nextOffset);
        if (algSeq.tag != 0x30) {
            return null;
        }
        DerTlv algOid = readDerTlv(spkiDer, algSeq.valueOffset, algSeq.nextOffset);
        byte[] oidBytes = Arrays.copyOfRange(spkiDer, algOid.tlvOffset, algOid.nextOffset);
        if (!Arrays.equals(ED25519_OID, oidBytes)) {
            return null;
        }
        if (algOid.nextOffset != algSeq.nextOffset) {
            DerTlv params = readDerTlv(spkiDer, algOid.nextOffset, algSeq.nextOffset);
            if (params.tag != 0x05 || params.valueLen != 0 || params.nextOffset != algSeq.nextOffset) {
                throw new IllegalArgumentException("Ed25519 AlgorithmIdentifier has unsupported parameters");
            }
        }
        DerTlv bitString = readDerTlv(spkiDer, algSeq.nextOffset, outer.nextOffset);
        if (bitString.tag != 0x03 || bitString.nextOffset != outer.nextOffset
                || bitString.valueLen != 33 || spkiDer[bitString.valueOffset] != 0) {
            throw new IllegalArgumentException("Invalid Ed25519 public key BIT STRING");
        }
        return Arrays.copyOfRange(spkiDer, bitString.valueOffset + 1, bitString.nextOffset);
    }

    private static void verifyEd25519KeyPairMatch(byte[] certPubKey32, byte[] keyPemBytes) throws Exception {
        PemBlock block = decodeSinglePemBlock(keyPemBytes);
        if (!PEM_PRIVATE_KEY.equals(block.type)) {
            throw new IllegalArgumentException("Expected PKCS#8 PRIVATE KEY for Ed25519, got " + block.type);
        }
        byte[] pkcs8 = block.der;
        DerTlv outer = readDerTlv(pkcs8, 0, pkcs8.length);
        if (outer.tag != 0x30 || outer.nextOffset != pkcs8.length) {
            throw new IllegalArgumentException("Invalid Ed25519 PKCS#8 PrivateKeyInfo DER");
        }
        int pos = outer.valueOffset;
        int limit = outer.nextOffset;

        DerTlv version = readDerTlv(pkcs8, pos, limit);
        if (version.tag != 0x02 || version.valueLen != 1
                || (pkcs8[version.valueOffset] != 0 && pkcs8[version.valueOffset] != 1)) {
            throw new IllegalArgumentException("Unsupported Ed25519 PKCS#8 version");
        }
        pos = version.nextOffset;

        DerTlv algSeq = readDerTlv(pkcs8, pos, limit);
        if (algSeq.tag != 0x30) {
            throw new IllegalArgumentException("Invalid Ed25519 PKCS#8 AlgorithmIdentifier");
        }
        DerTlv algOid = readDerTlv(pkcs8, algSeq.valueOffset, algSeq.nextOffset);
        byte[] oidBytes = Arrays.copyOfRange(pkcs8, algOid.tlvOffset, algOid.nextOffset);
        if (!Arrays.equals(ED25519_OID, oidBytes) || algOid.nextOffset != algSeq.nextOffset) {
            throw new IllegalArgumentException("Key algorithm mismatch: expected Ed25519 PKCS#8 private key");
        }
        pos = algSeq.nextOffset;

        DerTlv privOctet = readDerTlv(pkcs8, pos, limit);
        if (privOctet.tag != 0x04) {
            throw new IllegalArgumentException("Missing Ed25519 privateKey OCTET STRING");
        }
        DerTlv curvePrivateKey = readDerTlv(pkcs8, privOctet.valueOffset, privOctet.nextOffset);
        if (curvePrivateKey.tag != 0x04 || curvePrivateKey.valueLen != 32
                || curvePrivateKey.nextOffset != privOctet.nextOffset) {
            throw new IllegalArgumentException("Invalid Ed25519 32-byte seed OCTET STRING");
        }
        byte[] seed32 = Arrays.copyOfRange(pkcs8, curvePrivateKey.valueOffset, curvePrivateKey.nextOffset);

        byte[] derivedPubKey32 = deriveEd25519PublicKey(seed32);
        if (!MessageDigest.isEqual(derivedPubKey32, certPubKey32)) {
            throw new IllegalArgumentException("Ed25519 private key does not match certificate public key");
        }

        // If PKCS#8 v2 carries optional [1] IMPLICIT publicKey, ensure it also matches.
        pos = privOctet.nextOffset;
        while (pos < limit) {
            DerTlv opt = readDerTlv(pkcs8, pos, limit);
            if (opt.tag == 0x81) {
                if (opt.valueLen != 33 || pkcs8[opt.valueOffset] != 0) {
                    throw new IllegalArgumentException("Invalid Ed25519 PKCS#8 embedded publicKey");
                }
                byte[] embeddedPub = Arrays.copyOfRange(pkcs8, opt.valueOffset + 1, opt.nextOffset);
                if (!MessageDigest.isEqual(embeddedPub, certPubKey32)) {
                    throw new IllegalArgumentException("Embedded Ed25519 PKCS#8 publicKey mismatch");
                }
            }
            pos = opt.nextOffset;
        }
    }

    /**
     * Derives the 32-byte RFC 8032 compressed Ed25519 public key from a 32-byte private seed
     * using standard {@code SHA-512} and {@link BigInteger} Edwards25519 arithmetic (API 21+ / JDK 11+).
     */
    static byte[] deriveEd25519PublicKey(byte[] seed32) throws Exception {
        if (seed32 == null || seed32.length != 32) {
            throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
        }
        byte[] hash = MessageDigest.getInstance("SHA-512").digest(seed32);
        hash[0] &= (byte) 248;
        hash[31] &= (byte) 127;
        hash[31] |= (byte) 64;

        byte[] scalarBE = new byte[32];
        for (int i = 0; i < 32; i++) {
            scalarBE[i] = hash[31 - i];
        }
        BigInteger scalar = new BigInteger(1, scalarBE);

        BigInteger rx = BigInteger.ZERO;
        BigInteger ry = BigInteger.ONE;
        BigInteger qx = ED25519_BX;
        BigInteger qy = ED25519_BY;
        while (scalar.signum() > 0) {
            if (scalar.testBit(0)) {
                BigInteger[] sum = ed25519Add(rx, ry, qx, qy);
                rx = sum[0];
                ry = sum[1];
            }
            BigInteger[] dbl = ed25519Add(qx, qy, qx, qy);
            qx = dbl[0];
            qy = dbl[1];
            scalar = scalar.shiftRight(1);
        }

        byte[] encoded = new byte[32];
        for (int i = 0; i < 32; i++) {
            encoded[i] = ry.shiftRight(i * 8).and(BigInteger.valueOf(0xFF)).byteValue();
        }
        if (rx.testBit(0)) {
            encoded[31] |= (byte) 0x80;
        }
        return encoded;
    }

    private static BigInteger[] ed25519Add(BigInteger x1, BigInteger y1, BigInteger x2, BigInteger y2) {
        BigInteger x1x2 = x1.multiply(x2).mod(ED25519_P);
        BigInteger y1y2 = y1.multiply(y2).mod(ED25519_P);
        BigInteger t = ED25519_D.multiply(x1x2).mod(ED25519_P).multiply(y1y2).mod(ED25519_P);
        BigInteger xNum = x1.multiply(y2).add(x2.multiply(y1)).mod(ED25519_P);
        BigInteger yNum = y1y2.add(x1x2).mod(ED25519_P);
        BigInteger xDen = BigInteger.ONE.add(t).mod(ED25519_P);
        BigInteger yDen = BigInteger.ONE.subtract(t).mod(ED25519_P);
        return new BigInteger[]{
                xNum.multiply(xDen.modInverse(ED25519_P)).mod(ED25519_P),
                yNum.multiply(yDen.modInverse(ED25519_P)).mod(ED25519_P)
        };
    }

    private static X509Certificate parseCertificate(byte[] certBytes) throws Exception {
        PemBlock block = decodeSinglePemBlock(certBytes);
        if (!"CERTIFICATE".equals(block.type)) {
            throw new IllegalArgumentException("Expected CERTIFICATE PEM block, got " + block.type);
        }
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(block.der));
        if (cert == null) {
            throw new IllegalArgumentException("Failed to parse X.509 certificate");
        }
        return cert;
    }

    static PrivateKey parsePrivateKey(byte[] pemBytes, PublicKey expectedPublicKey) throws Exception {
        PemBlock block = decodeSinglePemBlock(pemBytes);
        String pubAlg = expectedPublicKey != null ? expectedPublicKey.getAlgorithm() : null;

        if (PEM_PRIVATE_KEY.equals(block.type)) {
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(block.der);
            if (pubAlg != null && !pubAlg.isEmpty()) {
                return KeyFactory.getInstance(pubAlg).generatePrivate(spec);
            }
            for (String alg : new String[]{"EC", "RSA"}) {
                try {
                    return KeyFactory.getInstance(alg).generatePrivate(spec);
                } catch (Exception ignored) {
                    // Try next algorithm.
                }
            }
            throw new IllegalArgumentException("Unsupported PKCS#8 private key");
        } else if (PEM_RSA_PRIVATE_KEY.equals(block.type)) {
            byte[] pkcs8 = wrapRsaPkcs1InPkcs8(block.der);
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } else if (PEM_EC_PRIVATE_KEY.equals(block.type)) {
            byte[] pkcs8 = wrapEcSec1InPkcs8(block.der, expectedPublicKey);
            return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } else {
            throw new IllegalArgumentException("Unsupported private key PEM type: " + block.type);
        }
    }

    private static void verifyKeyPairMatch(PublicKey publicKey, PrivateKey privateKey) throws Exception {
        String pubAlg = publicKey.getAlgorithm();
        String privAlg = privateKey.getAlgorithm();
        if (pubAlg == null || !pubAlg.equalsIgnoreCase(privAlg)) {
            throw new IllegalArgumentException("Key algorithm mismatch: cert=" + pubAlg + ", key=" + privAlg);
        }
        String sigAlg = selectSignatureAlgorithm(pubAlg);
        byte[] challenge = new byte[32];
        SECURE_RANDOM.nextBytes(challenge);

        Signature signer = Signature.getInstance(sigAlg);
        signer.initSign(privateKey);
        signer.update(challenge);
        byte[] signatureBytes = signer.sign();

        Signature verifier = Signature.getInstance(sigAlg);
        verifier.initVerify(publicKey);
        verifier.update(challenge);
        if (!verifier.verify(signatureBytes)) {
            throw new IllegalArgumentException("Private key does not match certificate public key");
        }
    }

    private static String selectSignatureAlgorithm(String keyAlgorithm) {
        if ("EC".equalsIgnoreCase(keyAlgorithm) || "ECDSA".equalsIgnoreCase(keyAlgorithm)) {
            return "SHA256withECDSA";
        }
        if ("RSA".equalsIgnoreCase(keyAlgorithm)) {
            return "SHA256withRSA";
        }
        if ("Ed25519".equalsIgnoreCase(keyAlgorithm) || "EdDSA".equalsIgnoreCase(keyAlgorithm)) {
            return "Ed25519";
        }
        throw new IllegalArgumentException("Unsupported key algorithm: " + keyAlgorithm);
    }

    private static final class PemBlock {
        final String type;
        final byte[] der;

        PemBlock(String type, byte[] der) {
            this.type = type;
            this.der = der;
        }
    }

    private static PemBlock decodeSinglePemBlock(byte[] pemBytes) {
        String text = new String(pemBytes, StandardCharsets.US_ASCII).trim();
        if (!text.startsWith("-----BEGIN ")) {
            throw new IllegalArgumentException("Missing PEM BEGIN header");
        }
        int headerEnd = text.indexOf("-----", "-----BEGIN ".length());
        if (headerEnd < 0) {
            throw new IllegalArgumentException("Malformed PEM BEGIN header");
        }
        String type = text.substring("-----BEGIN ".length(), headerEnd).trim();
        if (type.isEmpty()) {
            throw new IllegalArgumentException("Empty PEM type");
        }
        String endMarker = "-----END " + type + "-----";
        int bodyStart = headerEnd + "-----".length();
        int endIndex = text.indexOf(endMarker, bodyStart);
        if (endIndex < 0) {
            throw new IllegalArgumentException("Missing PEM END footer for " + type);
        }
        String trailing = text.substring(endIndex + endMarker.length()).trim();
        if (!trailing.isEmpty()) {
            throw new IllegalArgumentException("Unexpected trailing data after PEM block");
        }
        String rawBody = text.substring(bodyStart, endIndex);
        StringBuilder cleaned = new StringBuilder(rawBody.length());
        for (int i = 0; i < rawBody.length(); i++) {
            char c = rawBody.charAt(i);
            if (c != '\r' && c != '\n' && c != ' ' && c != '\t') {
                cleaned.append(c);
            }
        }
        if (cleaned.length() == 0) {
            throw new IllegalArgumentException("Empty PEM body");
        }
        byte[] der = BaseEncoding.base64().decode(cleaned.toString());
        if (der.length == 0) {
            throw new IllegalArgumentException("Decoded PEM DER is empty");
        }
        return new PemBlock(type, der);
    }

    /**
     * Wraps a PKCS#1 {@code RSAPrivateKey} DER blob inside a PKCS#8 {@code PrivateKeyInfo}
     * SEQUENCE so standard JDK/Android {@code KeyFactory.getInstance("RSA")} can decode it.
     */
    static byte[] wrapRsaPkcs1InPkcs8(byte[] pkcs1Der) {
        // Basic structural sanity check: must be a single DER SEQUENCE covering all bytes.
        DerTlv seq = readDerTlv(pkcs1Der, 0, pkcs1Der.length);
        if (seq.tag != 0x30 || seq.nextOffset != pkcs1Der.length) {
            throw new IllegalArgumentException("Invalid PKCS#1 RSAPrivateKey DER");
        }
        byte[] keyOctetString = encodeDerTlv(0x04, pkcs1Der);
        byte[] inner = concat(DER_VERSION_ZERO, RSA_ALGORITHM_IDENTIFIER, keyOctetString);
        return encodeDerTlv(0x30, inner);
    }

    /**
     * Converts a SEC1 / RFC 5915 {@code ECPrivateKey} DER blob (as written by Syncthing's
     * {@code x509.MarshalECPrivateKey}) into a PKCS#8 {@code PrivateKeyInfo} SEQUENCE so standard
     * JDK/Android {@code KeyFactory.getInstance("EC")} can decode it on API 21+.
     */
    static byte[] wrapEcSec1InPkcs8(byte[] sec1Der, PublicKey fallbackPublicKey) {
        DerTlv outerSeq = readDerTlv(sec1Der, 0, sec1Der.length);
        if (outerSeq.tag != 0x30 || outerSeq.nextOffset != sec1Der.length) {
            throw new IllegalArgumentException("Invalid SEC1 ECPrivateKey DER");
        }
        int pos = outerSeq.valueOffset;
        int limit = outerSeq.nextOffset;

        // 1. version INTEGER (must be 1)
        DerTlv versionTlv = readDerTlv(sec1Der, pos, limit);
        if (versionTlv.tag != 0x02 || versionTlv.valueLen != 1 || sec1Der[versionTlv.valueOffset] != 1) {
            throw new IllegalArgumentException("Unsupported SEC1 ECPrivateKey version");
        }
        pos = versionTlv.nextOffset;

        // 2. privateKey OCTET STRING
        DerTlv privKeyOctet = readDerTlv(sec1Der, pos, limit);
        if (privKeyOctet.tag != 0x04 || privKeyOctet.valueLen <= 0) {
            throw new IllegalArgumentException("Missing SEC1 EC privateKey OCTET STRING");
        }
        pos = privKeyOctet.nextOffset;

        byte[] curveOidTlv = null;
        byte[] publicKeyTaggedTlv = null;

        while (pos < limit) {
            DerTlv next = readDerTlv(sec1Der, pos, limit);
            if (next.tag == 0xA0) {
                // [0] EXPLICIT ECParameters -> NamedCurve OID
                DerTlv oid = readDerTlv(sec1Der, next.valueOffset, next.nextOffset);
                if (oid.tag != 0x06 || oid.nextOffset != next.nextOffset) {
                    throw new IllegalArgumentException("Expected NamedCurve OID in SEC1 [0] parameters");
                }
                curveOidTlv = Arrays.copyOfRange(sec1Der, oid.tlvOffset, oid.nextOffset);
            } else if (next.tag == 0xA1) {
                // [1] EXPLICIT BIT STRING publicKey
                publicKeyTaggedTlv = Arrays.copyOfRange(sec1Der, next.tlvOffset, next.nextOffset);
            } else {
                throw new IllegalArgumentException("Unexpected tag in SEC1 ECPrivateKey: 0x"
                        + Integer.toHexString(next.tag));
            }
            pos = next.nextOffset;
        }

        if (curveOidTlv == null && fallbackPublicKey != null) {
            curveOidTlv = extractEcCurveOidFromSpki(fallbackPublicKey.getEncoded());
        }
        if (curveOidTlv == null) {
            throw new IllegalArgumentException("Missing EC named curve OID");
        }

        // Rebuild RFC 5915 inner ECPrivateKey without [0] parameters (moved to AlgorithmIdentifier).
        byte[] versionBytes = Arrays.copyOfRange(sec1Der, versionTlv.tlvOffset, versionTlv.nextOffset);
        byte[] privKeyBytes = Arrays.copyOfRange(sec1Der, privKeyOctet.tlvOffset, privKeyOctet.nextOffset);
        byte[] innerEcSeqBody = publicKeyTaggedTlv != null
                ? concat(versionBytes, privKeyBytes, publicKeyTaggedTlv)
                : concat(versionBytes, privKeyBytes);
        byte[] innerEcPrivateKey = encodeDerTlv(0x30, innerEcSeqBody);

        byte[] algId = encodeDerTlv(0x30, concat(EC_PUBLIC_KEY_OID, curveOidTlv));
        byte[] privateKeyOctet = encodeDerTlv(0x04, innerEcPrivateKey);
        return encodeDerTlv(0x30, concat(DER_VERSION_ZERO, algId, privateKeyOctet));
    }

    private static byte[] extractEcCurveOidFromSpki(byte[] spkiDer) {
        if (spkiDer == null || spkiDer.length == 0) {
            return null;
        }
        DerTlv spki = readDerTlv(spkiDer, 0, spkiDer.length);
        if (spki.tag != 0x30) {
            return null;
        }
        DerTlv algSeq = readDerTlv(spkiDer, spki.valueOffset, spki.nextOffset);
        if (algSeq.tag != 0x30) {
            return null;
        }
        DerTlv algOid = readDerTlv(spkiDer, algSeq.valueOffset, algSeq.nextOffset);
        if (algOid.tag != 0x06 || algOid.nextOffset >= algSeq.nextOffset) {
            return null;
        }
        DerTlv curveOid = readDerTlv(spkiDer, algOid.nextOffset, algSeq.nextOffset);
        if (curveOid.tag != 0x06) {
            return null;
        }
        return Arrays.copyOfRange(spkiDer, curveOid.tlvOffset, curveOid.nextOffset);
    }

    private static final class DerTlv {
        final int tag;
        final int tlvOffset;
        final int valueOffset;
        final int valueLen;
        final int nextOffset;

        DerTlv(int tag, int tlvOffset, int valueOffset, int valueLen, int nextOffset) {
            this.tag = tag;
            this.tlvOffset = tlvOffset;
            this.valueOffset = valueOffset;
            this.valueLen = valueLen;
            this.nextOffset = nextOffset;
        }
    }

    private static DerTlv readDerTlv(byte[] data, int offset, int limit) {
        if (offset < 0 || offset + 2 > limit) {
            throw new IllegalArgumentException("Truncated DER TLV");
        }
        int tag = data[offset] & 0xFF;
        int lenByte = data[offset + 1] & 0xFF;
        int valueOffset;
        int valueLen;
        if ((lenByte & 0x80) == 0) {
            valueLen = lenByte;
            valueOffset = offset + 2;
        } else {
            int numBytes = lenByte & 0x7F;
            if (numBytes == 0 || numBytes > 4 || offset + 2 + numBytes > limit) {
                throw new IllegalArgumentException("Invalid DER length encoding");
            }
            valueLen = 0;
            for (int i = 0; i < numBytes; i++) {
                valueLen = (valueLen << 8) | (data[offset + 2 + i] & 0xFF);
            }
            valueOffset = offset + 2 + numBytes;
        }
        if (valueLen < 0 || valueOffset + valueLen > limit) {
            throw new IllegalArgumentException("DER value exceeds bounds");
        }
        return new DerTlv(tag, offset, valueOffset, valueLen, valueOffset + valueLen);
    }

    private static byte[] encodeDerTlv(int tag, byte[] content) {
        byte[] lenBytes = encodeDerLength(content.length);
        byte[] out = new byte[1 + lenBytes.length + content.length];
        out[0] = (byte) tag;
        System.arraycopy(lenBytes, 0, out, 1, lenBytes.length);
        System.arraycopy(content, 0, out, 1 + lenBytes.length, content.length);
        return out;
    }

    private static byte[] encodeDerLength(int len) {
        if (len < 0x80) {
            return new byte[]{(byte) len};
        } else if (len <= 0xFF) {
            return new byte[]{(byte) 0x81, (byte) len};
        } else if (len <= 0xFFFF) {
            return new byte[]{(byte) 0x82, (byte) (len >> 8), (byte) len};
        } else if (len <= 0xFFFFFF) {
            return new byte[]{(byte) 0x83, (byte) (len >> 16), (byte) (len >> 8), (byte) len};
        } else {
            return new byte[]{(byte) 0x84, (byte) (len >> 24), (byte) (len >> 16), (byte) (len >> 8), (byte) len};
        }
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) {
            total += p.length;
        }
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, offset, p.length);
            offset += p.length;
        }
        return out;
    }

    private static byte[] sha256(byte[] input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(input);
    }

    private static byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private static void copyFileWithFsync(File source, File dest) throws IOException {
        if (!isRealRegularFile(source)) {
            throw new IOException("Source is not a regular file: " + source.getName());
        }
        writeStreamExclusivelyWithFsync(dest, source);
    }

    /**
     * Creates {@code dest} exclusively ({@code O_CREAT | O_EXCL | O_NOFOLLOW} on Android API 21+
     * or {@code CREATE_NEW} via {@code FileChannel.open} on JVM 11+), failing atomically without
     * truncating or following any pre-existing file or symlink at {@code dest}.
     */
    private static void writeBytesExclusivelyWithFsync(File dest, byte[] content) throws IOException {
        if (probeEntryNoFollow(dest) != EntryKind.ABSENT) {
            throw new IOException("Destination already exists or cannot be probed: " + dest.getName());
        }
        // Strategy 1: Native Android API 21+ Os.open with O_CREAT | O_EXCL | O_NOFOLLOW.
        FileDescriptor nativeFd = openExclusiveAndroid(dest);
        if (nativeFd != null) {
            try (FileOutputStream fos = new FileOutputStream(nativeFd)) {
                fos.write(content);
                fos.flush();
                fos.getFD().sync();
            } finally {
                closeFdQuietly(nativeFd);
            }
            return;
        }

        // Strategy 2: Reflective NIO FileChannel.open(..., CREATE_NEW, WRITE) on JVM 11+ / API 26+.
        if (NioNoFollowProbe.EXCLUSIVE_CREATE_AVAILABLE) {
            try (FileChannel ch = openExclusiveNioChannel(dest)) {
                ByteBuffer buf = ByteBuffer.wrap(content);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            return;
        }

        throw new IOException("No exclusive file-creation mechanism available for " + dest.getName());
    }

    private static void writeStreamExclusivelyWithFsync(File dest, File source) throws IOException {
        if (probeEntryNoFollow(dest) != EntryKind.ABSENT) {
            throw new IOException("Destination already exists or cannot be probed: " + dest.getName());
        }
        FileDescriptor nativeFd = openExclusiveAndroid(dest);
        if (nativeFd != null) {
            try (FileInputStream fis = new FileInputStream(source);
                 FileOutputStream fos = new FileOutputStream(nativeFd)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
                fos.getFD().sync();
            } finally {
                closeFdQuietly(nativeFd);
            }
            return;
        }

        if (NioNoFollowProbe.EXCLUSIVE_CREATE_AVAILABLE) {
            try (FileInputStream fis = new FileInputStream(source);
                 FileChannel ch = openExclusiveNioChannel(dest)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                    while (bb.hasRemaining()) {
                        ch.write(bb);
                    }
                }
                ch.force(true);
            }
            return;
        }

        throw new IOException("No exclusive file-creation mechanism available for " + dest.getName());
    }

    private static FileDescriptor openExclusiveAndroid(File dest) throws IOException {
        try {
            int flags = OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW;
            // Returns null on pure-JVM mockable android.jar stubs; real Android returns a valid fd or throws ErrnoException.
            return Os.open(dest.getPath(), flags, 0600);
        } catch (ErrnoException e) {
            throw new IOException("Exclusive open failed for " + dest.getName() + ": " + e.getMessage(), e);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void closeFdQuietly(FileDescriptor fd) {
        if (fd != null && fd.valid()) {
            try {
                Os.close(fd);
            } catch (Throwable ignored) {
            }
        }
    }

    private static FileChannel openExclusiveNioChannel(File dest) throws IOException {
        try {
            Object path = NioNoFollowProbe.FILE_TO_PATH.invoke(dest);
            return (FileChannel) NioNoFollowProbe.FILE_CHANNEL_OPEN.invoke(
                    null, path, NioNoFollowProbe.CREATE_NEW_WRITE_OPTIONS);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("Exclusive open failed for " + dest.getName(), cause);
        } catch (Throwable t) {
            throw new IOException("Exclusive open failed for " + dest.getName(), t);
        }
    }

    private static boolean filesEqual(File a, File b) throws IOException {
        if (a.length() != b.length()) {
            return false;
        }
        return Arrays.equals(readAllBytes(a), readAllBytes(b));
    }

    private static void writeAtomicBytes(File target, byte[] content) throws IOException {
        File tmp = new File(target.getParentFile(), "." + target.getName() + ".tmp." + UUID.randomUUID());
        writeAtomicBytesWithTemp(target, tmp, content);
    }

    static void writeAtomicBytesWithTemp(File target, File tmp, byte[] content) throws IOException {
        EntryKind targetKind = probeEntryNoFollow(target);
        if (targetKind != EntryKind.ABSENT && targetKind != EntryKind.REGULAR_FILE) {
            throw new IOException("Refusing to overwrite non-regular target: " + target.getName());
        }
        writeBytesExclusivelyWithFsync(tmp, content);
        if (!DEFAULT_FILE_OPS.move(tmp, target)) {
            deleteTree(tmp);
            throw new IOException("Failed to rename " + tmp.getName() + " to " + target.getName());
        }
    }

    /**
     * Deletes {@code target} without ever following symbolic links. Uses descriptor-relative
     * {@code SecureDirectoryStream} ({@code openat(..., O_NOFOLLOW)}, {@code fstatat},
     * {@code unlinkat}) for all recursive directory deletion and stops immediately on any error
     * without falling back to pathname-based traversal. When {@code SecureDirectoryStream} is
     * unavailable, only non-recursive single-entry deletion (regular file, symlink, or empty
     * directory) is permitted.
     */
    static void deleteTree(File target) {
        deleteTree(target, NioNoFollowProbe.SECURE_DIR_AVAILABLE);
    }

    static void deleteTree(File target, boolean allowSecureDirStream) {
        if (target == null) {
            return;
        }
        EntryKind kind = probeEntryNoFollow(target);
        if (kind == EntryKind.ABSENT || kind == EntryKind.UNKNOWN) {
            return;
        }
        if (kind != EntryKind.DIRECTORY) {
            target.delete();
            return;
        }
        if (allowSecureDirStream) {
            // Stop immediately if descriptor-relative traversal encounters an error; never fall
            // back to pathname-based recursive deletion.
            deleteTreeSecureAnchored(target);
            return;
        }
        // Without SecureDirectoryStream, only non-recursive rmdir(2) on an empty directory is safe.
        target.delete();
    }

    private static boolean deleteTreeSecureAnchored(File target) {
        File parent = target.getParentFile();
        if (parent == null) {
            return false;
        }
        Closeable parentStream = null;
        try {
            Object parentPath = NioNoFollowProbe.FILE_TO_PATH.invoke(parent);
            Object streamObj = NioNoFollowProbe.FILES_NEW_DIR_STREAM.invoke(null, parentPath);
            if (!(streamObj instanceof Closeable)) {
                return false;
            }
            parentStream = (Closeable) streamObj;
            if (!NioNoFollowProbe.SECURE_DIR_STREAM_CLASS.isInstance(parentStream)) {
                return false;
            }
            Object targetPath = NioNoFollowProbe.FILE_TO_PATH.invoke(target);
            Object relTarget = NioNoFollowProbe.PATH_GET_FILE_NAME.invoke(targetPath);
            deleteEntryInSecureStream(parentStream, relTarget);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (parentStream != null) {
                try {
                    parentStream.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void deleteEntryInSecureStream(Object parentSds, Object relName) throws Exception {
        Object attrView = NioNoFollowProbe.SDS_GET_ATTR_VIEW.invoke(
                parentSds, relName, NioNoFollowProbe.BASIC_ATTR_VIEW_CLASS, NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
        Object attrs = NioNoFollowProbe.BASIC_VIEW_READ_ATTRS.invoke(attrView);
        if (Boolean.TRUE.equals(NioNoFollowProbe.IS_SYMLINK.invoke(attrs))
                || !Boolean.TRUE.equals(NioNoFollowProbe.IS_DIRECTORY.invoke(attrs))) {
            NioNoFollowProbe.SDS_DELETE_FILE.invoke(parentSds, relName);
            return;
        }
        Closeable childSds = null;
        try {
            Object opened = NioNoFollowProbe.SDS_NEW_DIR_STREAM.invoke(
                    parentSds, relName, NioNoFollowProbe.NOFOLLOW_OPTIONS_ARRAY);
            if (!(opened instanceof Closeable) || !(opened instanceof Iterable)) {
                return;
            }
            childSds = (Closeable) opened;
            List<Object> childRelNames = new ArrayList<>();
            for (Object childPath : (Iterable<?>) childSds) {
                childRelNames.add(NioNoFollowProbe.PATH_GET_FILE_NAME.invoke(childPath));
            }
            for (Object childRel : childRelNames) {
                deleteEntryInSecureStream(childSds, childRel);
            }
        } finally {
            if (childSds != null) {
                try {
                    childSds.close();
                } catch (IOException ignored) {
                }
            }
        }
        NioNoFollowProbe.SDS_DELETE_DIR.invoke(parentSds, relName);
    }
}
