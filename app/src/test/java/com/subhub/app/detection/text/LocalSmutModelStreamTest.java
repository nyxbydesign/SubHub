package com.subhub.app.detection.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.Test;

public final class LocalSmutModelStreamTest {
    @Test public void fragmentedReadsPreserveLastEmbeddingAndRejectPartialOrExtraData() throws Exception {
        byte[] model = model();
        var input = new ByteArrayInputStream(model) {
            @Override public int available() { return 0; }

            @Override public int read(byte[] out, int start, int count) {
                return super.read(out, start, Math.min(37, count));
            }
        };
        var decoded = LocalSmutModel.ModelData.read(input);
        assertEquals(0.5f, decoded.score("a"), 0f);
        assertEquals(1d / (1 + Math.exp(-1)), decoded.score("q"), 0.000001);
        for (int length : new int[]{5, 27, 32000, model.length - 1, model.length + 1}) {
            assertThrows(IOException.class, () -> LocalSmutModel.ModelData.read(
                    new ByteArrayInputStream(Arrays.copyOf(model, length))));
        }
    }

    private static byte[] model() {
        // Only the last token in the second embedding block feeds the single hidden unit.
        ByteBuffer bytes = ByteBuffer.allocate(40000).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put("SHSMUT1\0".getBytes(StandardCharsets.US_ASCII));
        bytes.putInt(1).putInt(17).putInt(1024).putInt(1);
        for (char token = 'a'; token <= 'q'; token++) bytes.putShort((short) 1).put((byte) token);
        short one = 0x3c00;
        bytes.position(bytes.position() + (17 * 1024 - 1) * 2);
        bytes.putShort(one);
        bytes.position(bytes.position() + 1023 * 2);
        bytes.putShort(one).putShort((short) 0);
        bytes.putShort(one).putShort((short) 0).putInt(0);
        return Arrays.copyOf(bytes.array(), bytes.position());
    }
}
