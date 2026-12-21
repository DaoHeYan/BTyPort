package android.bluetooth;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Only the device API used by SppController; never packaged in the Android app. */
public class BluetoothDevice {
    private final String address;
    private final BluetoothSocket[] sockets;
    public final AtomicInteger connectionAttempts = new AtomicInteger();
    public BluetoothDevice(String address, BluetoothSocket... sockets) {
        this.address = address;
        this.sockets = sockets;
    }
    public String getAddress() { return address; }
    public String getName() { return address; }
    public BluetoothSocket createRfcommSocketToServiceRecord(UUID uuid) {
        return sockets[Math.min(connectionAttempts.getAndIncrement(), sockets.length - 1)];
    }
}
