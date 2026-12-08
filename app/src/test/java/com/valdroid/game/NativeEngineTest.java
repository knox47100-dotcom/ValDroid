package com.valdroid.game;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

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
}
