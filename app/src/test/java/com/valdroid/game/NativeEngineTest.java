package com.valdroid.game;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class NativeEngineTest {
    private static byte[] serializedHeader(int formatVersion, int targetPlatform, boolean littleEndian) {
        byte[] header = new byte[96];
        header[8] = (byte) (formatVersion >>> 24);
        header[9] = (byte) (formatVersion >>> 16);
        header[10] = (byte) (formatVersion >>> 8);
        header[11] = (byte) formatVersion;
        header[16] = (byte) (littleEndian ? 0 : 1);
        byte[] unityVersion = "6000.0.75f1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(unityVersion, 0, header, 48, unityVersion.length);
        int off = 48 + unityVersion.length + 1;
        if (littleEndian) {
            header[off] = (byte) targetPlatform;
            header[off + 1] = (byte) (targetPlatform >>> 8);
            header[off + 2] = (byte) (targetPlatform >>> 16);
            header[off + 3] = (byte) (targetPlatform >>> 24);
        } else {
            header[off] = (byte) (targetPlatform >>> 24);
            header[off + 1] = (byte) (targetPlatform >>> 16);
            header[off + 2] = (byte) (targetPlatform >>> 8);
            header[off + 3] = (byte) targetPlatform;
        }
        return header;
    }

    @Test public void findsLinux64TargetInLittleEndianHeader() {
        byte[] header = serializedHeader(22, 24, true);
        assertEquals(60, NativeEngine.targetPlatformOffset(header, header.length));
    }

    @Test public void findsLinux64TargetInBigEndianHeader() {
        byte[] header = serializedHeader(22, 24, false);
        assertEquals(60, NativeEngine.targetPlatformOffset(header, header.length));
    }

    @Test public void doesNotRewriteAndroidTarget() {
        byte[] header = serializedHeader(22, 13, true);
        assertEquals(-1, NativeEngine.targetPlatformOffset(header, header.length));
    }

    @Test public void rejectsOldSerializedFileFormat() {
        byte[] header = serializedHeader(21, 24, true);
        assertEquals(-1, NativeEngine.targetPlatformOffset(header, header.length));
    }

    @Test public void rejectsTruncatedHeader() {
        byte[] header = serializedHeader(22, 24, true);
        assertEquals(-1, NativeEngine.targetPlatformOffset(header, 55));
    }

    @Test public void rejectsNonPrintableUnityVersion() {
        byte[] header = serializedHeader(22, 24, true);
        header[50] = 0x01;
        assertEquals(-1, NativeEngine.targetPlatformOffset(header, header.length));
    }

    @Test public void rejectsInvalidEndianMarker() {
        byte[] header = serializedHeader(22, 24, true);
        header[16] = 2;
        assertEquals(-1, NativeEngine.targetPlatformOffset(header, header.length));
    }

    @Test public void rejectsLengthLargerThanBuffer() {
        byte[] header = serializedHeader(22, 24, true);
        assertEquals(-1, NativeEngine.targetPlatformOffset(header, header.length + 1));
    }

    @Test public void rejectsNullHeader() {
        assertEquals(-1, NativeEngine.targetPlatformOffset(null, 96));
    }

    @Test public void validatesZipEntryPayloadCrc() throws Exception {
        File archive = File.createTempFile("valdroid-entry-", ".zip");
        byte[] payload = "ValDroid archive integrity test".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
            CRC32 crc = new CRC32();
            crc.update(payload);
            try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(archive))) {
                ZipEntry entry = new ZipEntry("required.bin");
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(payload.length);
                entry.setCompressedSize(payload.length);
                entry.setCrc(crc.getValue());
                out.putNextEntry(entry);
                out.write(payload);
                out.closeEntry();
            }
            try (ZipFile zip = new ZipFile(archive)) {
                assertTrue(NativeEngine.isValidZipEntry(zip, "required.bin"));
                assertFalse(NativeEngine.isValidZipEntry(zip, "missing.bin"));
            }

            byte[] raw = Files.readAllBytes(archive.toPath());
            int payloadOffset = indexOf(raw, payload);
            assertTrue(payloadOffset >= 0);
            raw[payloadOffset] ^= 0x01;
            Files.write(archive.toPath(), raw);
            try (ZipFile zip = new ZipFile(archive)) {
                assertFalse(NativeEngine.isValidZipEntry(zip, "required.bin"));
            }
        } finally {
            Files.deleteIfExists(archive.toPath());
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer: for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++)
                if (haystack[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
