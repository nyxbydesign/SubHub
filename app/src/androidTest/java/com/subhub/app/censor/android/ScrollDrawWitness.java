package com.subhub.app.censor.android;

import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/** Pixel-readable identity of a synthetic draw. Contains no sampling or presentation timestamp. */
final class ScrollDrawWitness {
    static final int CELL = 2;
    static final int COLUMNS = 16;
    static final int ROWS = 8;
    static final int WIDTH = COLUMNS * CELL;
    static final int HEIGHT = ROWS * CELL;
    static final int WHITE = 0xffffffff;
    static final int BLACK = 0xff000000;
    private static final int MAGIC = 0xd439;
    private static final int PAYLOAD_BYTES = 12;
    private static final int WIRE_BYTES = 16;

    record Draw(int run, int serial, int scrollX, int scrollY) {
        byte[] encode() {
            if (run <= 0 || serial <= 0 || serial > 0xffff
                    || scrollX != (short) scrollX || scrollY != (short) scrollY) {
                throw new IllegalArgumentException("Synthetic scroll draw out of range");
            }
            ByteBuffer wire = ByteBuffer.allocate(WIRE_BYTES);
            wire.putShort((short) MAGIC).putInt(run).putShort((short) serial)
                    .putShort((short) scrollX).putShort((short) scrollY);
            wire.putInt(checksum(wire.array()));
            return wire.array();
        }
    }

    static int color(byte[] wire, int index) {
        return (wire[index / 8] & 1 << (7 - index % 8)) != 0 ? WHITE : BLACK;
    }

    static Draw decode(int[] argb, int expectedRun) {
        if (argb.length != WIDTH * HEIGHT) return null;
        byte[] wire = new byte[WIRE_BYTES];
        for (int i = 0; i < COLUMNS * ROWS; i++) {
            int offset = i / COLUMNS * CELL * WIDTH + i % COLUMNS * CELL;
            int color = endpoint(argb[offset]);
            if (color == 0 || endpoint(argb[offset + 1]) != color
                    || endpoint(argb[offset + WIDTH]) != color || endpoint(argb[offset + WIDTH + 1]) != color) return null;
            if (color == WHITE) wire[i / 8] |= (byte) (1 << (7 - i % 8));
        }
        ByteBuffer fields = ByteBuffer.wrap(wire);
        int magic = Short.toUnsignedInt(fields.getShort());
        int run = fields.getInt();
        int serial = Short.toUnsignedInt(fields.getShort());
        int x = fields.getShort(), y = fields.getShort();
        return magic == MAGIC && run > 0 && run == expectedRun && serial > 0 && fields.getInt() == checksum(wire)
                ? new Draw(run, serial, x, y) : null;
    }

    // Hardware composition can dither nominal black and white by a few channel levels.
    // Every opaque pixel in a cell still has to agree, followed by run and CRC checks.
    private static int endpoint(int pixel) {
        if ((pixel >>> 24) != 255) return 0;
        int r = pixel >>> 16 & 255, g = pixel >>> 8 & 255, b = pixel & 255;
        if (r <= 7 && g <= 7 && b <= 7) return BLACK;
        if (r >= 248 && g >= 248 && b >= 248) return WHITE;
        return 0;
    }

    private static int checksum(byte[] bytes) {
        CRC32 checksum = new CRC32();
        checksum.update(bytes, 0, PAYLOAD_BYTES);
        return (int) checksum.getValue();
    }
}
