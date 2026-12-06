package maps;

import internal.AsciiString;
import internal.DataPayload;

/** A payload padded to about {@code size} bytes of heap, so that orders are spaced like Ember's order data. */
final class OrderPayload extends DataPayload {
    /** Header, key and key bytes already take about this much; the body makes up the rest. */
    private static final int BASE_FOOTPRINT = 128;

    @SuppressWarnings({"unused", "FieldCanBeLocal"}) // keeps the body alive, so a GC does not compact the spacing away
    private final byte[] body;

    OrderPayload(AsciiString key, int size) {
        super(key);
        this.body = new byte[Math.max(0, size - BASE_FOOTPRINT)];
    }
}
