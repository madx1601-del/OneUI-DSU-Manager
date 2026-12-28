package com.oneui.dsumanager.root;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import android.os.StatFs;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Root app_process helper that talks directly to Android's
 * android.os.image.IDynamicSystemService ("dynamic_system") via reflection.
 *
 * Supported input formats:
 *   1. Single raw GSI image (*.img)
 *   2. Gzip-compressed single GSI image (*.img.gz / *.gz)
 *   3. Multi-partition DSU zip (*.zip containing *.img)
 *   4. Android A/B OTA zip (*.zip containing payload.bin, e.g. custom ROMs)
 *
 * Always terminates with System.exit(0) / System.exit(1) to avoid lingering
 * Binder/ART worker threads.
 */
public final class DsuHelper {

    private static final String DSU_SLOT = "dsu";
    private static final String DSU_DATA_DIR = "/data/gsi/dsu/dsu";
    private static final String DSU_META_DIR = "/metadata/gsi/dsu";
    private static final String META_ENC_PARENT = "/metadata/vold/metadata_encryption/dsu";
    private static final String META_ENC_DIR = "/metadata/vold/metadata_encryption/dsu/dsu";
    private static final String KEEP_DATA_BAK = "/data/gsi/.dsu_keep_userdata_bak";
    private static final String KEEP_META_ENC_BAK = "/metadata/vold/metadata_encryption/.dsu_keep_enc_bak";
    private static final String TMP_DIR = "/data/local/tmp";
    private static final int CHUNK_SIZE = 1024 * 1024; // 1 MB

    private DsuHelper() {}

    public static void main(String[] args) {
        try {
            if (args == null || args.length == 0) {
                System.out.println("ERROR Usage: DsuHelper <status|inspect|install|enable|disable|discard|reboot> ...");
                System.exit(1);
                return;
            }
            String cmd = args[0];
            switch (cmd) {
                case "status":
                    cmdStatus();
                    break;
                case "inspect":
                    if (args.length < 2) throw new IllegalArgumentException("Usage: inspect <filePath>");
                    cmdInspect(args[1]);
                    break;
                case "install":
                    if (args.length < 5) {
                        throw new IllegalArgumentException(
                                "Usage: install <filePath> <userdataBytes> <keepUserdata:0|1> <sticky:0|1>");
                    }
                    cmdInstall(
                            args[1],
                            Long.parseLong(args[2]),
                            "1".equals(args[3]),
                            "1".equals(args[4])
                    );
                    break;
                case "enable":
                    boolean sticky = args.length >= 2 && "1".equals(args[1]);
                    cmdEnable(sticky);
                    break;
                case "disable":
                    cmdDisable();
                    break;
                case "discard":
                    cmdDiscard();
                    break;
                case "reboot":
                    System.out.println("OK REBOOTING");
                    System.out.flush();
                    execShell("svc power reboot || reboot");
                    break;
                default:
                    System.out.println("ERROR Unknown command: " + cmd);
                    System.exit(1);
                    return;
            }
            System.out.flush();
            System.exit(0);
        } catch (Throwable t) {
            String msg = t.getMessage();
            if (msg == null || msg.isEmpty()) msg = t.getClass().getSimpleName();
            System.out.println("ERROR " + msg.replace('\n', ' '));
            t.printStackTrace(System.err);
            System.out.flush();
            System.err.flush();
            System.exit(1);
        }
    }

    // -------------------------------------------------------------------------
    // DynamicSystemService reflection wrapper
    // -------------------------------------------------------------------------

    private static Object getDynamicSystemService() throws Exception {
        Class<?> smClass = Class.forName("android.os.ServiceManager");
        Method getService = smClass.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, "dynamic_system");
        if (binder == null) {
            throw new IllegalStateException("dynamic_system binder service is null");
        }
        Class<?> stubClass = Class.forName("android.os.image.IDynamicSystemService$Stub");
        Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
        Object svc = asInterface.invoke(null, binder);
        if (svc == null) {
            throw new IllegalStateException("IDynamicSystemService.asInterface returned null");
        }
        return svc;
    }

    private static boolean callBool(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = target.getClass().getMethod(name, types);
        Object res = m.invoke(target, args);
        return Boolean.TRUE.equals(res);
    }

    private static boolean callNoArgBool(Object target, String name) throws Exception {
        return callBool(target, name, new Class<?>[0]);
    }

    private static long callNoArgLong(Object target, String name) throws Exception {
        Method m = target.getClass().getMethod(name);
        Object res = m.invoke(target);
        return res instanceof Number ? ((Number) res).longValue() : 0L;
    }

    private static String callNoArgString(Object target, String name) {
        try {
            Method m = target.getClass().getMethod(name);
            Object res = m.invoke(target);
            return res == null ? "" : String.valueOf(res);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int callCreatePartition(Object svc, String name, long size, boolean readOnly)
            throws Exception {
        Method m = svc.getClass().getMethod("createPartition", String.class, long.class, boolean.class);
        Object res = m.invoke(svc, name, size, readOnly);
        if (res instanceof Integer) return (Integer) res;
        if (res instanceof Boolean) return ((Boolean) res) ? 0 : -1;
        return -1;
    }

    private static boolean setEnableSafe(Object svc, boolean enable, boolean oneShot) throws Exception {
        return callBool(
                svc, "setEnable",
                new Class<?>[]{boolean.class, boolean.class},
                enable, oneShot
        );
    }

    // -------------------------------------------------------------------------
    // Status & Inspect
    // -------------------------------------------------------------------------

    private static void cmdStatus() throws Exception {
        Object svc = getDynamicSystemService();
        boolean installed = callNoArgBool(svc, "isInstalled");
        boolean enabled = callNoArgBool(svc, "isEnabled");
        boolean inUse = callNoArgBool(svc, "isInUse");
        String slot = callNoArgString(svc, "getActiveDsuSlot");
        long scratch = callNoArgLong(svc, "suggestScratchSize");

        String oneShotRaw = readSmallFile(new File(DSU_META_DIR, "one_shot_boot")).trim();
        boolean oneShot = !"0".equals(oneShotRaw);
        boolean sticky = enabled && !oneShot;

        long userdataBytes = findUserdataBackingSize();
        long freeBytes = 0L;
        long totalBytes = 0L;
        try {
            StatFs sf = new StatFs("/data");
            freeBytes = sf.getAvailableBytes();
            totalBytes = sf.getTotalBytes();
        } catch (Throwable ignored) {}

        String partitions = "";
        if (installed) {
            List<String> list = readActivePartitionsFromGsiTool();
            if (!list.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String p : list) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(p);
                }
                partitions = sb.toString();
            }
        }

        boolean hasMetaEnc = new File(META_ENC_DIR).isDirectory();
        System.out.println("STATUS_BEGIN");
        System.out.println("installed=" + installed);
        System.out.println("enabled=" + enabled);
        System.out.println("in_use=" + inUse);
        System.out.println("one_shot=" + oneShot);
        System.out.println("sticky=" + sticky);
        System.out.println("active_slot=" + slot);
        System.out.println("scratch_size=" + scratch);
        System.out.println("userdata_bytes=" + userdataBytes);
        System.out.println("data_free_bytes=" + freeBytes);
        System.out.println("data_total_bytes=" + totalBytes);
        System.out.println("partitions=" + partitions);
        System.out.println("has_meta_enc=" + hasMetaEnc);
        System.out.println("STATUS_END");
    }

    private static void cmdInspect(String filePath) throws Exception {
        File f = new File(filePath);
        if (!f.isFile()) throw new IllegalArgumentException("File not found: " + filePath);
        String lower = f.getName().toLowerCase(Locale.US);
        String format = "unknown";
        long totalBytes = f.length();
        StringBuilder parts = new StringBuilder();

        if (lower.endsWith(".gz")) {
            verifyGzipHeader(f);
            format = "gz";
            parts.append("system");
        } else if (lower.endsWith(".img")) {
            format = "img";
            parts.append("system");
        } else if (lower.endsWith(".zip")) {
            try (ZipFile zf = new ZipFile(f)) {
                ZipEntry payload = zf.getEntry("payload.bin");
                if (payload != null) {
                    format = "ota_payload";
                    long storedOff = PayloadParser.findStoredZipEntryOffset(f, "payload.bin");
                    if (storedOff >= 0L) {
                        PayloadParser.Manifest m = PayloadParser.parseManifest(f, storedOff);
                        totalBytes = m.totalDynamicBytes;
                        for (PayloadParser.PartitionInfo p : m.dynamicPartitions) {
                            if (parts.length() > 0) parts.append(',');
                            parts.append(p.name);
                        }
                    } else {
                        parts.append("(compressed payload.bin)");
                    }
                } else {
                    format = "dsu_zip";
                    totalBytes = 0L;
                    Enumeration<? extends ZipEntry> en = zf.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        if (e.isDirectory()) continue;
                        String n = e.getName();
                        int s = n.lastIndexOf('/');
                        String base = s >= 0 ? n.substring(s + 1) : n;
                        if (!base.toLowerCase(Locale.US).endsWith(".img")) continue;
                        String pn = base.substring(0, base.length() - 4);
                        if (pn.equalsIgnoreCase("userdata")) continue;
                        if (parts.length() > 0) parts.append(',');
                        parts.append(pn);
                        if (e.getSize() > 0) totalBytes += e.getSize();
                    }
                }
            }
        }

        System.out.println("INSPECT_BEGIN");
        System.out.println("format=" + format);
        System.out.println("file_size=" + f.length());
        System.out.println("os_bytes=" + totalBytes);
        System.out.println("partitions=" + parts);
        System.out.println("INSPECT_END");
    }

    // -------------------------------------------------------------------------
    // Enable / Disable / Discard
    // -------------------------------------------------------------------------

    private static void cmdEnable(boolean sticky) throws Exception {
        Object svc = getDynamicSystemService();
        if (!callNoArgBool(svc, "isInstalled")) {
            throw new IllegalStateException("No DSU is installed");
        }
        boolean oneShot = !sticky;
        if (!setEnableSafe(svc, true, oneShot)) {
            throw new IllegalStateException("setEnable(true, " + oneShot + ") failed");
        }
        writeSmallFile(new File(DSU_META_DIR, "one_shot_boot"), oneShot ? "1" : "0");
        System.out.println("OK ENABLED sticky=" + sticky);
    }

    private static void cmdDisable() throws Exception {
        Object svc = getDynamicSystemService();
        if (!callNoArgBool(svc, "isInstalled")) {
            System.out.println("OK DISABLED");
            return;
        }
        if (!setEnableSafe(svc, false, true)) {
            throw new IllegalStateException("setEnable(false, true) failed");
        }
        System.out.println("OK DISABLED");
    }

    private static void cmdDiscard() throws Exception {
        Object svc = getDynamicSystemService();
        try {
            if (callNoArgBool(svc, "isInUse")) {
                throw new IllegalStateException("Cannot discard DSU while currently booted inside it");
            }
        } catch (NoSuchMethodException ignored) {}

        deleteRecursive(new File(KEEP_DATA_BAK));
        deleteRecursive(new File(KEEP_META_ENC_BAK));

        if (callNoArgBool(svc, "isInstalled")) {
            if (!callNoArgBool(svc, "remove")) {
                int rc = execShell("gsi_tool wipe");
                if (rc != 0) {
                    throw new IllegalStateException("Failed to remove DSU (remove() & gsi_tool wipe failed)");
                }
            }
        }
        System.out.println("OK DISCARDED");
    }

    // -------------------------------------------------------------------------
    // Install (raw .img, .img.gz, DSU .zip, A/B OTA payload.bin .zip)
    // -------------------------------------------------------------------------

    private static final class PartItem {
        final String name;
        final long size;
        final ZipEntry zipEntry;
        final File rawFile;
        final PayloadParser.PartitionInfo payloadPart;

        PartItem(String name, long size, ZipEntry zipEntry, File rawFile,
                 PayloadParser.PartitionInfo payloadPart) {
            this.name = name;
            this.size = size;
            this.zipEntry = zipEntry;
            this.rawFile = rawFile;
            this.payloadPart = payloadPart;
        }
    }

    private static void cmdInstall(String filePath, long requestedUserdataBytes, boolean keepUserdata, boolean sticky)
            throws Exception {
        File input = new File(filePath);
        if (!input.isFile()) {
            throw new IllegalArgumentException("Input file not found: " + filePath);
        }
        String lower = input.getName().toLowerCase(Locale.US);
        boolean isZip = lower.endsWith(".zip");
        boolean isImg = lower.endsWith(".img");
        boolean isGz = lower.endsWith(".gz");
        if (!isZip && !isImg && !isGz) {
            throw new IllegalArgumentException("Unsupported file type (expected .zip, .img, or .img.gz): " + input.getName());
        }

        Object svc = getDynamicSystemService();
        boolean wasInstalled = callNoArgBool(svc, "isInstalled");
        boolean inUse = callNoArgBool(svc, "isInUse");
        if (inUse) {
            throw new IllegalStateException("Cannot install while booted inside DSU. Reboot to HyperOS first.");
        }

        ZipFile zipFile = null;
        File tempPayloadFile = null;
        File tempGzImg = null;
        File tempPartImg = null;
        File backedUpUserdata = null;
        File backedUpMetaEnc = null;
        boolean installStarted = false;
        boolean committed = false;

        try {
            List<PartItem> parts = new ArrayList<>();
            long totalOsBytes = 0L;
            long extraTempNeeded = 0L;
            File payloadContainer = null;
            long payloadBaseOffset = 0L;
            PayloadParser.Manifest payloadManifest = null;

            if (isZip) {
                zipFile = new ZipFile(input);
                ZipEntry payloadEntry = zipFile.getEntry("payload.bin");
                if (payloadEntry != null) {
                    System.out.println("LOG Detected Android A/B OTA package (payload.bin)");
                    System.out.flush();

                    long storedOff = PayloadParser.findStoredZipEntryOffset(input, "payload.bin");
                    if (storedOff >= 0L) {
                        payloadContainer = input;
                        payloadBaseOffset = storedOff;
                        System.out.println("LOG Reading payload.bin directly inside zip (zero extra extraction)");
                    } else {
                        System.out.println("LOG payload.bin is compressed — extracting temporarily...");
                        tempPayloadFile = new File(TMP_DIR, ".dsu_tmp_payload.bin");
                        extractZipEntryToFile(zipFile, payloadEntry, tempPayloadFile, "payload.bin");
                        payloadContainer = tempPayloadFile;
                        payloadBaseOffset = 0L;
                    }
                    System.out.flush();

                    payloadManifest = PayloadParser.parseManifest(payloadContainer, payloadBaseOffset);
                    totalOsBytes = payloadManifest.totalDynamicBytes;
                    extraTempNeeded = payloadManifest.maxPartitionBytes;
                    for (PayloadParser.PartitionInfo p : payloadManifest.dynamicPartitions) {
                        parts.add(new PartItem(p.name, p.size, null, null, p));
                    }
                    System.out.println("LOG Found " + parts.size() + " dynamic OS partitions in payload.bin");
                    System.out.flush();
                } else {
                    Enumeration<? extends ZipEntry> en = zipFile.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        if (e.isDirectory()) continue;
                        String entryName = e.getName();
                        int slash = entryName.lastIndexOf('/');
                        String base = slash >= 0 ? entryName.substring(slash + 1) : entryName;
                        if (!base.toLowerCase(Locale.US).endsWith(".img")) continue;
                        String partName = base.substring(0, base.length() - 4);
                        if (partName.equalsIgnoreCase("userdata")) continue;
                        long sz = e.getSize();
                        if (sz <= 0) {
                            throw new IllegalStateException("ZIP entry has unknown or empty size: " + entryName);
                        }
                        parts.add(new PartItem(partName, sz, e, null, null));
                        totalOsBytes += sz;
                    }
                }
            } else if (isGz) {
                verifyGzipHeader(input);
                System.out.println("LOG Detected gzip-compressed GSI image (.gz)");
                System.out.flush();
                tempGzImg = new File(TMP_DIR, ".dsu_tmp_system.img");
                long exactSize = decompressGzipToFile(input, tempGzImg, "system");
                if (exactSize <= 0L) {
                    throw new IllegalStateException("Decompressed .gz image is empty");
                }
                parts.add(new PartItem("system", exactSize, null, tempGzImg, null));
                totalOsBytes = exactSize;
                System.out.println("LOG Decompressed system image: " + formatGiB(exactSize));
                System.out.flush();
            } else {
                long sz = input.length();
                if (sz <= 0) throw new IllegalStateException("Image file is empty: " + filePath);
                parts.add(new PartItem("system", sz, null, input, null));
                totalOsBytes = sz;
            }

            if (parts.isEmpty()) {
                throw new IllegalStateException("No flashable OS partitions found in " + input.getName());
            }

            long existingUserdataSize = findUserdataBackingSize();
            boolean actuallyKeep = keepUserdata && wasInstalled && existingUserdataSize > 0L;
            long targetUserdataBytes = actuallyKeep ? existingUserdataSize : requestedUserdataBytes;
            if (targetUserdataBytes < 1024L * 1024L * 1024L) {
                targetUserdataBytes = 8L * 1024L * 1024L * 1024L;
            }

            // Free-space check (includes peak temp extraction size for payload.bin)
            StatFs sf = new StatFs("/data");
            long avail = sf.getAvailableBytes();
            long reclaimable = wasInstalled ? findOsBackingSize() : 0L;
            long oldAll = wasInstalled ? (reclaimable + existingUserdataSize) : 0L;
            long need = totalOsBytes + targetUserdataBytes + extraTempNeeded + (512L * 1024L * 1024L);
            long effectiveAvail = avail + (actuallyKeep ? reclaimable : oldAll);
            if (effectiveAvail < need) {
                throw new IllegalStateException(
                        "Not enough free space. Available: " + formatGiB(avail)
                                + ", needed: ~" + formatGiB(need));
            }

            System.out.println("LOG Partitions to flash: " + parts.size()
                    + " (" + formatGiB(totalOsBytes) + "), userdata: " + formatGiB(targetUserdataBytes)
                    + (actuallyKeep ? " [KEEP]" : " [FRESH]"));
            System.out.flush();

            // Back up existing userdata & metadata encryption dir if keeping userdata
            if (actuallyKeep) {
                File oldUd = findUserdataBackingFile();
                if (oldUd == null || !oldUd.isFile()) {
                    throw new IllegalStateException("Could not locate existing userdata_gsi backing image");
                }
                deleteRecursive(new File(KEEP_DATA_BAK));
                deleteRecursive(new File(KEEP_META_ENC_BAK));
                File bakUd = new File(KEEP_DATA_BAK);
                System.out.println("PROGRESS backup userdata 0 " + existingUserdataSize);
                if (!oldUd.renameTo(bakUd)) {
                    throw new IllegalStateException("Failed to move existing userdata image aside");
                }
                backedUpUserdata = bakUd;

                File encDir = new File(META_ENC_DIR);
                if (encDir.isDirectory()) {
                    File bakEnc = new File(KEEP_META_ENC_BAK);
                    if (!encDir.renameTo(bakEnc)) {
                        bakUd.renameTo(oldUd);
                        backedUpUserdata = null;
                        throw new IllegalStateException("Failed to move metadata encryption dir aside");
                    }
                    backedUpMetaEnc = bakEnc;
                }
                System.out.println("LOG Preserved existing userdata (" + formatGiB(existingUserdataSize) + ")");
                System.out.flush();
            }

            // Remove previous DSU slot
            if (wasInstalled) {
                System.out.println("LOG Removing previous DSU slot...");
                System.out.flush();
                if (!callNoArgBool(svc, "remove")) {
                    execShell("gsi_tool wipe");
                }
                try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            }

            // Start installation
            if (!callBool(svc, "startInstallation", new Class<?>[]{String.class}, DSU_SLOT)) {
                throw new IllegalStateException("startInstallation(dsu) failed");
            }
            installStarted = true;

            SharedMemory shm = SharedMemory.create("dsu_buf", CHUNK_SIZE);
            ByteBuffer bb = shm.mapReadWrite();
            Method getFdDup = SharedMemory.class.getMethod("getFdDup");
            ParcelFileDescriptor pfd = (ParcelFileDescriptor) getFdDup.invoke(shm);
            try {
                byte[] buf = new byte[CHUNK_SIZE];
                long globalDone = 0L;

                for (PartItem item : parts) {
                    InputStream in;
                    if (item.payloadPart != null) {
                        tempPartImg = new File(TMP_DIR, ".dsu_part_" + item.name + ".img");
                        tempPartImg.delete();
                        System.out.println("LOG Decoding " + item.name + " from payload.bin (" + formatGiB(item.size) + ")...");
                        System.out.flush();
                        PayloadParser.extractPartition(
                                payloadContainer, payloadBaseOffset, payloadManifest,
                                item.payloadPart, tempPartImg,
                                (pn, done, total) -> {
                                    System.out.println("PROGRESS extract " + pn + " " + done + " " + total);
                                    System.out.flush();
                                }
                        );
                        in = new BufferedInputStream(new FileInputStream(tempPartImg), CHUNK_SIZE);
                    } else if (item.zipEntry != null) {
                        in = new BufferedInputStream(zipFile.getInputStream(item.zipEntry), CHUNK_SIZE);
                    } else {
                        in = new BufferedInputStream(new FileInputStream(item.rawFile), CHUNK_SIZE);
                    }

                    System.out.println("LOG Flashing partition: " + item.name + " (" + formatGiB(item.size) + ")");
                    System.out.flush();
                    int rc = callCreatePartition(svc, item.name, item.size, true);
                    if (rc != 0) {
                        try { in.close(); } catch (Throwable ignored) {}
                        throw new IllegalStateException("createPartition(" + item.name + ") failed: code=" + rc);
                    }
                    if (!callBool(svc, "setAshmem",
                            new Class<?>[]{ParcelFileDescriptor.class, long.class}, pfd, (long) CHUNK_SIZE)) {
                        try { in.close(); } catch (Throwable ignored) {}
                        throw new IllegalStateException("setAshmem failed on " + item.name);
                    }

                    long partDone = 0L;
                    long lastReport = 0L;
                    try {
                        while (partDone < item.size) {
                            int want = (int) Math.min(CHUNK_SIZE, item.size - partDone);
                            int n = readFullyChunk(in, buf, want);
                            if (n <= 0) {
                                throw new IllegalStateException(
                                        "Unexpected EOF reading " + item.name + " at " + partDone + "/" + item.size);
                            }
                            bb.position(0);
                            bb.put(buf, 0, n);
                            if (!callBool(svc, "submitFromAshmem", new Class<?>[]{long.class}, (long) n)) {
                                throw new IllegalStateException("submitFromAshmem failed on " + item.name);
                            }
                            partDone += n;
                            globalDone += n;
                            long now = System.currentTimeMillis();
                            if (now - lastReport >= 150 || partDone == item.size) {
                                lastReport = now;
                                System.out.println("PROGRESS flash " + item.name + " " + globalDone + " " + totalOsBytes);
                                System.out.flush();
                            }
                        }
                    } finally {
                        try { in.close(); } catch (Throwable ignored) {}
                        if (tempPartImg != null) {
                            tempPartImg.delete();
                            tempPartImg = null;
                        }
                    }

                    if (!callNoArgBool(svc, "closePartition")) {
                        throw new IllegalStateException("closePartition(" + item.name + ") failed");
                    }
                }

                // Allocate userdata partition
                System.out.println("LOG Allocating userdata (" + formatGiB(targetUserdataBytes) + ")...");
                System.out.flush();
                System.out.println("PROGRESS userdata userdata 0 " + targetUserdataBytes);
                System.out.flush();
                int udRc = callCreatePartition(svc, "userdata", targetUserdataBytes, false);
                if (udRc != 0) {
                    throw new IllegalStateException("createPartition(userdata) failed: code=" + udRc);
                }
                if (!callNoArgBool(svc, "closePartition")) {
                    throw new IllegalStateException("closePartition(userdata) failed");
                }
            } finally {
                try { SharedMemory.unmap(bb); } catch (Throwable ignored) {}
                try { pfd.close(); } catch (Throwable ignored) {}
                try { shm.close(); } catch (Throwable ignored) {}
            }

            if (!callNoArgBool(svc, "finishInstallation")) {
                throw new IllegalStateException("finishInstallation failed");
            }
            installStarted = false;

            if (actuallyKeep && backedUpUserdata != null) {
                File newUd = findUserdataBackingFile();
                if (newUd == null || !newUd.isFile()) {
                    throw new IllegalStateException("New userdata_gsi backing image not found after install");
                }
                System.out.println("LOG Restoring userdata into new DSU slot (skipping zero blocks)...");
                System.out.flush();
                sparseCopyInPlace(backedUpUserdata, newUd, existingUserdataSize);
                backedUpUserdata.delete();
                backedUpUserdata = null;

                if (backedUpMetaEnc != null && backedUpMetaEnc.isDirectory()) {
                    File targetEnc = new File(META_ENC_DIR);
                    if (targetEnc.exists()) deleteRecursive(targetEnc);
                    new File(META_ENC_PARENT).mkdirs();
                    if (!backedUpMetaEnc.renameTo(targetEnc)) {
                        throw new IllegalStateException("Failed to restore metadata encryption directory");
                    }
                    backedUpMetaEnc = null;
                    execShell("restorecon -RF " + META_ENC_DIR + " 2>/dev/null || true");
                }
                System.out.println("LOG Userdata restored successfully");
                System.out.flush();
            }

            boolean oneShot = !sticky;
            if (!setEnableSafe(svc, true, oneShot)) {
                throw new IllegalStateException("setEnable(true, " + oneShot + ") failed");
            }
            writeSmallFile(new File(DSU_META_DIR, "one_shot_boot"), oneShot ? "1" : "0");
            committed = true;

            System.out.println("OK INSTALL_COMPLETE sticky=" + sticky + " kept_userdata=" + actuallyKeep);
        } finally {
            if (zipFile != null) try { zipFile.close(); } catch (Throwable ignored) {}
            if (tempPartImg != null) tempPartImg.delete();
            if (tempGzImg != null) tempGzImg.delete();
            if (tempPayloadFile != null) tempPayloadFile.delete();
            if (!committed) {
                if (installStarted) try { callNoArgBool(svc, "abort"); } catch (Throwable ignored) {}
                if (backedUpUserdata != null && backedUpUserdata.exists()) {
                    File origUd = new File(DSU_DATA_DIR, "userdata_gsi.img.0000");
                    origUd.getParentFile().mkdirs();
                    if (!origUd.exists()) backedUpUserdata.renameTo(origUd);
                }
                if (backedUpMetaEnc != null && backedUpMetaEnc.exists()) {
                    File origEnc = new File(META_ENC_DIR);
                    origEnc.getParentFile().mkdirs();
                    if (!origEnc.exists()) backedUpMetaEnc.renameTo(origEnc);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void verifyGzipHeader(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            int b0 = fis.read();
            int b1 = fis.read();
            if (b0 != 0x1F || b1 != 0x8B) {
                throw new IllegalStateException("Not a valid gzip file: " + f.getName());
            }
        }
    }

    private static long decompressGzipToFile(File gzFile, File outFile, String label) throws Exception {
        long compTotal = gzFile.length();
        CountingInputStream counter = new CountingInputStream(new BufferedInputStream(new FileInputStream(gzFile), CHUNK_SIZE));
        byte[] buf = new byte[CHUNK_SIZE];
        long outBytes = 0L;
        long lastReport = 0L;

        try (GZIPInputStream gzis = new GZIPInputStream(counter, CHUNK_SIZE);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            int n;
            while ((n = gzis.read(buf)) > 0) {
                fos.write(buf, 0, n);
                outBytes += n;
                long now = System.currentTimeMillis();
                if (now - lastReport >= 150) {
                    lastReport = now;
                    System.out.println("PROGRESS extract " + label + " " + counter.bytesRead + " " + compTotal);
                    System.out.flush();
                }
            }
            fos.getFD().sync();
        }
        System.out.println("PROGRESS extract " + label + " " + compTotal + " " + compTotal);
        System.out.flush();
        return outBytes;
    }

    private static void extractZipEntryToFile(ZipFile zf, ZipEntry entry, File outFile, String label) throws Exception {
        long total = entry.getSize() > 0 ? entry.getSize() : 1L;
        byte[] buf = new byte[CHUNK_SIZE];
        long done = 0L;
        long lastReport = 0L;
        try (InputStream in = new BufferedInputStream(zf.getInputStream(entry), CHUNK_SIZE);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (now - lastReport >= 150) {
                    lastReport = now;
                    System.out.println("PROGRESS extract " + label + " " + done + " " + total);
                    System.out.flush();
                }
            }
            fos.getFD().sync();
        }
    }

    private static final class CountingInputStream extends InputStream {
        private final InputStream delegate;
        long bytesRead = 0L;

        CountingInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() throws java.io.IOException {
            int b = delegate.read();
            if (b >= 0) bytesRead++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            int n = delegate.read(b, off, len);
            if (n > 0) bytesRead += n;
            return n;
        }

        @Override
        public void close() throws java.io.IOException {
            delegate.close();
        }
    }

    private static void sparseCopyInPlace(File src, File dst, long size) throws Exception {
        byte[] buf = new byte[CHUNK_SIZE];
        long offset = 0L;
        long writtenNonZero = 0L;
        long lastReport = 0L;

        try (RandomAccessFile in = new RandomAccessFile(src, "r");
             RandomAccessFile out = new RandomAccessFile(dst, "rw")) {
            while (offset < size) {
                int want = (int) Math.min(CHUNK_SIZE, size - offset);
                int n = in.read(buf, 0, want);
                if (n <= 0) break;
                if (!isAllZero(buf, n)) {
                    out.seek(offset);
                    out.write(buf, 0, n);
                    writtenNonZero += n;
                }
                offset += n;
                long now = System.currentTimeMillis();
                if (now - lastReport >= 200 || offset >= size) {
                    lastReport = now;
                    System.out.println("PROGRESS restore userdata " + offset + " " + size);
                    System.out.flush();
                }
            }
            out.getFD().sync();
        }
        System.out.println("LOG Restored " + formatGiB(writtenNonZero) + " non-zero data blocks");
        System.out.flush();
    }

    private static boolean isAllZero(byte[] buf, int len) {
        for (int i = 0; i < len; i++) {
            if (buf[i] != 0) return false;
        }
        return true;
    }

    private static int readFullyChunk(InputStream in, byte[] buf, int want) throws Exception {
        int total = 0;
        while (total < want) {
            int n = in.read(buf, total, want - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static File findUserdataBackingFile() {
        File ptr = new File(DSU_DATA_DIR, "userdata_gsi.img");
        if (ptr.isFile() && ptr.length() > 0 && ptr.length() < 4096) {
            String first = readSmallFile(ptr).trim();
            if (!first.isEmpty()) {
                String line = first.split("\\r?\\n")[0].trim();
                File f = new File(DSU_DATA_DIR, line);
                if (f.isFile()) return f;
            }
        }
        File f0 = new File(DSU_DATA_DIR, "userdata_gsi.img.0000");
        if (f0.isFile()) return f0;
        return null;
    }

    private static long findUserdataBackingSize() {
        File f = findUserdataBackingFile();
        return f != null ? f.length() : 0L;
    }

    private static long findOsBackingSize() {
        long total = 0L;
        File dir = new File(DSU_DATA_DIR);
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith("userdata_gsi")) continue;
            if (f.isFile()) total += f.length();
        }
        return total;
    }

    private static String readSmallFile(File f) {
        if (!f.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(4096, f.length())];
            int n = fis.read(buf);
            if (n <= 0) return "";
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeSmallFile(File f, String content) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.setLength(0);
            raf.write(content.getBytes(StandardCharsets.UTF_8));
            raf.getFD().sync();
        } catch (Throwable ignored) {}
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }

    private static List<String> readActivePartitionsFromGsiTool() {
        List<String> out = new ArrayList<>();
        try {
            Process p = new ProcessBuilder("gsi_tool", "status").redirectErrorStream(true).start();
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("installed:")) {
                        String name = line.substring("installed:".length()).trim();
                        if (name.endsWith("_gsi")) {
                            name = name.substring(0, name.length() - 4);
                        }
                        if (!name.isEmpty() && !out.contains(name)) {
                            out.add(name);
                        }
                    }
                }
            }
            p.waitFor();
        } catch (Throwable ignored) {}
        return out;
    }

    private static int execShell(String cmd) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            return p.waitFor();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String formatGiB(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
