package com.oneui.dsumanager.root;

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-Java parser & extractor for Android A/B OTA payload.bin (CrAU v2).
 * Supports REPLACE, REPLACE_BZ, REPLACE_XZ, and ZERO operations with multi-extent writes.
 */
public final class PayloadParser {

    public static final int OP_REPLACE = 0;
    public static final int OP_REPLACE_BZ = 1;
    public static final int OP_ZERO = 6;
    public static final int OP_REPLACE_XZ = 8;

    private static final Set<String> FALLBACK_DYNAMIC_PARTS = new HashSet<>(Arrays.asList(
            "system", "vendor", "product", "system_ext", "odm",
            "system_dlkm", "vendor_dlkm", "odm_dlkm"
    ));

    private PayloadParser() {}

    public static final class Extent {
        public final long startBlock;
        public final long numBlocks;

        public Extent(long startBlock, long numBlocks) {
            this.startBlock = startBlock;
            this.numBlocks = numBlocks;
        }
    }

    public static final class InstallOp {
        public int type = -1;
        public long dataOffset = 0L;
        public long dataLength = 0L;
        public final List<Extent> dstExtents = new ArrayList<>();
    }

    public static final class PartitionInfo {
        public String name = "";
        public long size = 0L;
        public final List<InstallOp> ops = new ArrayList<>();
    }

    public static final class Manifest {
        public long blockSize = 4096L;
        public long dataStartOffset = 0L; // Relative to start of payload.bin
        public final List<PartitionInfo> dynamicPartitions = new ArrayList<>();
        public long totalDynamicBytes = 0L;
        public long maxPartitionBytes = 0L;
    }

    public interface ProgressCallback {
        void onProgress(String partName, long doneBytes, long totalBytes);
    }

    /**
     * Finds the raw byte offset of a ZIP_STORED entry's data inside a zip file,
     * or returns -1 if the entry is missing or compressed.
     */
    public static long findStoredZipEntryOffset(File zipFile, String targetName) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(zipFile, "r")) {
            long fileLen = raf.length();
            int maxSearch = (int) Math.min(fileLen, 65557L);
            long searchStart = fileLen - maxSearch;
            byte[] tail = new byte[maxSearch];
            raf.seek(searchStart);
            raf.readFully(tail);

            int eocdPos = -1;
            for (int i = tail.length - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b
                        && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocdPos = i;
                    break;
                }
            }
            if (eocdPos < 0) return -1L;

            long cdOffset = readU32LE(tail, eocdPos + 16);
            int totalEntries = readU16LE(tail, eocdPos + 10);

            // Handle ZIP64 EOCD locator if present
            if (cdOffset == 0xFFFFFFFFL && eocdPos >= 20) {
                int loc = eocdPos - 20;
                if (tail[loc] == 0x50 && tail[loc + 1] == 0x4b
                        && tail[loc + 2] == 0x06 && tail[loc + 3] == 0x07) {
                    long z64Off = readU64LE(tail, loc + 8);
                    raf.seek(z64Off);
                    byte[] z64 = new byte[56];
                    raf.readFully(z64);
                    if (z64[0] == 0x50 && z64[1] == 0x4b && z64[2] == 0x06 && z64[3] == 0x06) {
                        totalEntries = (int) readU64LE(z64, 32);
                        cdOffset = readU64LE(z64, 48);
                    }
                }
            }

            raf.seek(cdOffset);
            byte[] hdr = new byte[46];
            for (int idx = 0; idx < totalEntries; idx++) {
                raf.readFully(hdr);
                if (hdr[0] != 0x50 || hdr[1] != 0x4b || hdr[2] != 0x01 || hdr[3] != 0x02) {
                    break;
                }
                int method = readU16LE(hdr, 10);
                int nameLen = readU16LE(hdr, 28);
                int extraLen = readU16LE(hdr, 30);
                int commentLen = readU16LE(hdr, 32);
                long localHeaderOff = readU32LE(hdr, 42);

                byte[] nameBytes = new byte[nameLen];
                raf.readFully(nameBytes);
                String name = new String(nameBytes, StandardCharsets.UTF_8);

                byte[] extraBytes = extraLen > 0 ? new byte[extraLen] : new byte[0];
                if (extraLen > 0) raf.readFully(extraBytes);
                if (commentLen > 0) raf.skipBytes(commentLen);

                if (targetName.equals(name)) {
                    if (method != 0) return -1L; // Not ZIP_STORED
                    if (localHeaderOff == 0xFFFFFFFFL) {
                        localHeaderOff = findZip64LocalOffset(extraBytes);
                        if (localHeaderOff < 0) return -1L;
                    }
                    long saved = raf.getFilePointer();
                    raf.seek(localHeaderOff);
                    byte[] lfh = new byte[30];
                    raf.readFully(lfh);
                    raf.seek(saved);
                    if (lfh[0] != 0x50 || lfh[1] != 0x4b || lfh[2] != 0x03 || lfh[3] != 0x04) {
                        return -1L;
                    }
                    int lfhNameLen = readU16LE(lfh, 26);
                    int lfhExtraLen = readU16LE(lfh, 28);
                    return localHeaderOff + 30L + lfhNameLen + lfhExtraLen;
                }
            }
        }
        return -1L;
    }

    private static long findZip64LocalOffset(byte[] extra) {
        int i = 0;
        while (i + 4 <= extra.length) {
            int id = readU16LE(extra, i);
            int sz = readU16LE(extra, i + 2);
            i += 4;
            if (id == 0x0001 && sz >= 8 && i + sz <= extra.length) {
                // Local header offset is after u64 uncompressed, u64 compressed (if present)
                return readU64LE(extra, i + sz - 8);
            }
            i += sz;
        }
        return -1L;
    }

    /**
     * Parses a CrAU v2 payload.bin manifest starting at payloadBaseOffset inside payloadContainer.
     */
    public static Manifest parseManifest(File payloadContainer, long payloadBaseOffset) throws Exception {
        byte[] manifestBytes;
        long dataStartOffset;

        try (RandomAccessFile raf = new RandomAccessFile(payloadContainer, "r")) {
            raf.seek(payloadBaseOffset);
            byte[] hdr = new byte[24];
            raf.readFully(hdr);
            if (hdr[0] != 'C' || hdr[1] != 'r' || hdr[2] != 'A' || hdr[3] != 'U') {
                throw new IllegalStateException("Invalid payload.bin magic (expected CrAU)");
            }
            long version = readU64BE(hdr, 4);
            if (version != 2L) {
                throw new IllegalStateException("Unsupported payload.bin version: " + version);
            }
            long manifestLen = readU64BE(hdr, 12);
            long metaSigLen = readU32BE(hdr, 20);
            if (manifestLen <= 0 || manifestLen > 32L * 1024L * 1024L) {
                throw new IllegalStateException("Invalid payload manifest length: " + manifestLen);
            }
            manifestBytes = new byte[(int) manifestLen];
            raf.readFully(manifestBytes);
            dataStartOffset = 24L + manifestLen + metaSigLen;
        }

        Manifest out = new Manifest();
        out.dataStartOffset = dataStartOffset;

        List<PartitionInfo> allParts = new ArrayList<>();
        Set<String> dynNames = new HashSet<>();

        ProtoReader r = new ProtoReader(manifestBytes, 0, manifestBytes.length);
        while (r.hasMore()) {
            int tag = (int) r.readVarint();
            int fn = tag >>> 3;
            int wt = tag & 7;
            if (fn == 3 && wt == 0) {
                out.blockSize = r.readVarint();
            } else if (fn == 13 && wt == 2) {
                int len = (int) r.readVarint();
                allParts.add(parsePartitionUpdate(manifestBytes, r.pos, len));
                r.pos += len;
            } else if (fn == 15 && wt == 2) {
                int len = (int) r.readVarint();
                parseDynamicMetadata(manifestBytes, r.pos, len, dynNames);
                r.pos += len;
            } else {
                r.skipField(wt);
            }
        }

        Set<String> filter = dynNames.isEmpty() ? FALLBACK_DYNAMIC_PARTS : dynNames;
        for (PartitionInfo p : allParts) {
            if (!filter.contains(p.name)) continue;
            if (p.size <= 0L) continue;
            // Verify all ops are supported
            for (InstallOp op : p.ops) {
                if (op.type != OP_REPLACE && op.type != OP_REPLACE_BZ
                        && op.type != OP_REPLACE_XZ && op.type != OP_ZERO) {
                    throw new IllegalStateException(
                            "Unsupported payload op type " + op.type + " in partition " + p.name
                                    + " (incremental OTAs are not supported)");
                }
            }
            out.dynamicPartitions.add(p);
            out.totalDynamicBytes += p.size;
            if (p.size > out.maxPartitionBytes) out.maxPartitionBytes = p.size;
        }

        if (out.dynamicPartitions.isEmpty()) {
            throw new IllegalStateException("No dynamic OS partitions found inside payload.bin");
        }
        return out;
    }

    private static PartitionInfo parsePartitionUpdate(byte[] buf, int start, int len) throws Exception {
        PartitionInfo p = new PartitionInfo();
        ProtoReader r = new ProtoReader(buf, start, start + len);
        while (r.hasMore()) {
            int tag = (int) r.readVarint();
            int fn = tag >>> 3;
            int wt = tag & 7;
            if (fn == 1 && wt == 2) {
                int sl = (int) r.readVarint();
                p.name = new String(buf, r.pos, sl, StandardCharsets.UTF_8);
                r.pos += sl;
            } else if (fn == 7 && wt == 2) {
                int il = (int) r.readVarint();
                ProtoReader ir = new ProtoReader(buf, r.pos, r.pos + il);
                while (ir.hasMore()) {
                    int itag = (int) ir.readVarint();
                    int ifn = itag >>> 3;
                    int iwt = itag & 7;
                    if (ifn == 1 && iwt == 0) {
                        p.size = ir.readVarint();
                    } else {
                        ir.skipField(iwt);
                    }
                }
                r.pos += il;
            } else if (fn == 8 && wt == 2) {
                int ol = (int) r.readVarint();
                p.ops.add(parseInstallOp(buf, r.pos, ol));
                r.pos += ol;
            } else {
                r.skipField(wt);
            }
        }
        return p;
    }

    private static InstallOp parseInstallOp(byte[] buf, int start, int len) throws Exception {
        InstallOp op = new InstallOp();
        ProtoReader r = new ProtoReader(buf, start, start + len);
        while (r.hasMore()) {
            int tag = (int) r.readVarint();
            int fn = tag >>> 3;
            int wt = tag & 7;
            if (fn == 1 && wt == 0) {
                op.type = (int) r.readVarint();
            } else if (fn == 2 && wt == 0) {
                op.dataOffset = r.readVarint();
            } else if (fn == 3 && wt == 0) {
                op.dataLength = r.readVarint();
            } else if (fn == 6 && wt == 2) {
                int el = (int) r.readVarint();
                long sb = 0L, nb = 0L;
                ProtoReader er = new ProtoReader(buf, r.pos, r.pos + el);
                while (er.hasMore()) {
                    int etag = (int) er.readVarint();
                    int efn = etag >>> 3;
                    int ewt = etag & 7;
                    if (efn == 1 && ewt == 0) sb = er.readVarint();
                    else if (efn == 2 && ewt == 0) nb = er.readVarint();
                    else er.skipField(ewt);
                }
                op.dstExtents.add(new Extent(sb, nb));
                r.pos += el;
            } else {
                r.skipField(wt);
            }
        }
        return op;
    }

    private static void parseDynamicMetadata(byte[] buf, int start, int len, Set<String> dynNames) throws Exception {
        ProtoReader r = new ProtoReader(buf, start, start + len);
        while (r.hasMore()) {
            int tag = (int) r.readVarint();
            int fn = tag >>> 3;
            int wt = tag & 7;
            if (fn == 1 && wt == 2) {
                int gl = (int) r.readVarint();
                ProtoReader gr = new ProtoReader(buf, r.pos, r.pos + gl);
                while (gr.hasMore()) {
                    int gtag = (int) gr.readVarint();
                    int gfn = gtag >>> 3;
                    int gwt = gtag & 7;
                    if (gfn == 3 && gwt == 2) {
                        int nl = (int) gr.readVarint();
                        dynNames.add(new String(buf, gr.pos, nl, StandardCharsets.UTF_8));
                        gr.pos += nl;
                    } else {
                        gr.skipField(gwt);
                    }
                }
                r.pos += gl;
            } else {
                r.skipField(wt);
            }
        }
    }

    /**
     * Extracts a single partition from payload.bin into outFile using random-access extent writes.
     */
    public static void extractPartition(
            File payloadContainer,
            long payloadBaseOffset,
            Manifest manifest,
            PartitionInfo part,
            File outFile,
            ProgressCallback callback
    ) throws Exception {
        long blockSize = manifest.blockSize;
        long absDataStart = payloadBaseOffset + manifest.dataStartOffset;
        byte[] copyBuf = new byte[256 * 1024];
        byte[] zeroBuf = new byte[64 * 1024];
        long doneBytes = 0L;
        long lastReport = 0L;

        try (RandomAccessFile in = new RandomAccessFile(payloadContainer, "r");
             RandomAccessFile out = new RandomAccessFile(outFile, "rw")) {
            out.setLength(part.size);

            for (InstallOp op : part.ops) {
                if (op.type == OP_ZERO) {
                    for (Extent ex : op.dstExtents) {
                        long pos = ex.startBlock * blockSize;
                        long rem = ex.numBlocks * blockSize;
                        out.seek(pos);
                        while (rem > 0L) {
                            int w = (int) Math.min(zeroBuf.length, rem);
                            out.write(zeroBuf, 0, w);
                            rem -= w;
                            doneBytes += w;
                        }
                    }
                } else {
                    if (op.dataLength <= 0L || op.dataLength > 256L * 1024L * 1024L) {
                        throw new IllegalStateException("Invalid op dataLength: " + op.dataLength);
                    }
                    byte[] compressed = new byte[(int) op.dataLength];
                    in.seek(absDataStart + op.dataOffset);
                    in.readFully(compressed);

                    InputStream dec;
                    if (op.type == OP_REPLACE) {
                        dec = new ByteArrayInputStream(compressed);
                    } else if (op.type == OP_REPLACE_BZ) {
                        dec = new BZip2CompressorInputStream(new ByteArrayInputStream(compressed));
                    } else if (op.type == OP_REPLACE_XZ) {
                        dec = new XZInputStream(new ByteArrayInputStream(compressed));
                    } else {
                        throw new IllegalStateException("Unsupported op type: " + op.type);
                    }

                    try (InputStream stream = dec) {
                        for (Extent ex : op.dstExtents) {
                            long pos = ex.startBlock * blockSize;
                            long rem = ex.numBlocks * blockSize;
                            out.seek(pos);
                            while (rem > 0L) {
                                int want = (int) Math.min(copyBuf.length, rem);
                                int n = stream.read(copyBuf, 0, want);
                                if (n <= 0) {
                                    throw new EOFException("Unexpected EOF decoding " + part.name
                                            + " op=" + op.type + " rem=" + rem);
                                }
                                out.write(copyBuf, 0, n);
                                rem -= n;
                                doneBytes += n;
                            }
                        }
                    }
                }

                long now = System.currentTimeMillis();
                if (callback != null && (now - lastReport >= 150 || doneBytes >= part.size)) {
                    lastReport = now;
                    callback.onProgress(part.name, Math.min(doneBytes, part.size), part.size);
                }
            }
            out.getFD().sync();
        }
        if (callback != null) {
            callback.onProgress(part.name, part.size, part.size);
        }
    }

    private static final class ProtoReader {
        final byte[] buf;
        int pos;
        final int end;

        ProtoReader(byte[] buf, int pos, int end) {
            this.buf = buf;
            this.pos = pos;
            this.end = end;
        }

        boolean hasMore() {
            return pos < end;
        }

        long readVarint() throws Exception {
            long val = 0L;
            int shift = 0;
            while (pos < end) {
                int b = buf[pos++] & 0xFF;
                val |= ((long) (b & 0x7F)) << shift;
                if ((b & 0x80) == 0) return val;
                shift += 7;
                if (shift >= 64) throw new IllegalStateException("Malformed protobuf varint");
            }
            throw new EOFException("Truncated protobuf varint");
        }

        void skipField(int wireType) throws Exception {
            switch (wireType) {
                case 0:
                    readVarint();
                    break;
                case 1:
                    pos += 8;
                    break;
                case 2:
                    long len = readVarint();
                    pos += (int) len;
                    break;
                case 5:
                    pos += 4;
                    break;
                default:
                    throw new IllegalStateException("Unsupported protobuf wire type: " + wireType);
            }
            if (pos > end) throw new EOFException("Protobuf field overflow");
        }
    }

    private static int readU16LE(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static long readU32LE(byte[] b, int o) {
        return (b[o] & 0xFFL)
                | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16)
                | ((b[o + 3] & 0xFFL) << 24);
    }

    private static long readU64LE(byte[] b, int o) {
        return readU32LE(b, o) | (readU32LE(b, o + 4) << 32);
    }

    private static long readU32BE(byte[] b, int o) {
        return ((b[o] & 0xFFL) << 24)
                | ((b[o + 1] & 0xFFL) << 16)
                | ((b[o + 2] & 0xFFL) << 8)
                | (b[o + 3] & 0xFFL);
    }

    private static long readU64BE(byte[] b, int o) {
        return (readU32BE(b, o) << 32) | readU32BE(b, o + 4);
    }
}
