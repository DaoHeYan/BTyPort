package android.bluetooth;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/** JVM-only Bluetooth boundary: run the real SppController with controllable blocking I/O. */
public class BluetoothSocket {
    public final CountDownLatch inputRequested = new CountDownLatch(1);
    public final CountDownLatch allowInput = new CountDownLatch(1);
    public final CountDownLatch closeStarted = new CountDownLatch(1);
    public final CountDownLatch allowClose = new CountDownLatch(1);
    public final CountDownLatch helloWritten = new CountDownLatch(1);
    private final CountDownLatch closed = new CountDownLatch(1);
    public volatile boolean blockInput;
    public volatile boolean blockClose;
    public volatile boolean failInput;
    public volatile boolean failClose;
    public volatile boolean connected;
    public volatile boolean autoWelcome = true;
    private final BlockingQueue<Integer> incoming = new LinkedBlockingQueue<>();

    public void connect() { connected = true; }
    public boolean isConnected() { return connected; }
    public InputStream getInputStream() throws IOException {
        inputRequested.countDown();
        if (blockInput) await(allowInput);
        if (failInput) throw new IOException("Simulated connection failure");
        return new InputStream() {
            @Override public int read() throws IOException {
                try {
                    Integer value = incoming.poll(10, TimeUnit.SECONDS);
                    if (value == null) throw new IOException("Test read timed out");
                    if (value < 0) throw new IOException("Socket closed");
                    return value;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        };
    }
    public OutputStream getOutputStream() {
        return new OutputStream() {
            private int written;
            @Override public void write(int value) throws IOException {
                if (closed.getCount() == 0) throw new IOException("Socket closed");
                if (++written == 8) {
                    if (autoWelcome) receiveWelcome();
                    helloWritten.countDown();
                }
            }
        };
    }
    public void close() throws IOException {
        closeStarted.countDown();
        if (blockClose) await(allowClose);
        connected = false;
        closed.countDown();
        incoming.offer(-1);
        if (failClose) throw new IOException("Simulated close failure");
    }
    public void receiveWelcome() { receiveFrame(0x08, new byte[] {1, 0, 0, 0x2f}); }
    public void receiveFrame(int type, byte[] payload) {
        byte[] frame = new io.github.daoheyan.btyport.protocol.SppFrame((byte) type, payload).toBytes();
        for (byte value : frame) incoming.offer(value & 0xff);
    }
    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IOException("Test gate timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
