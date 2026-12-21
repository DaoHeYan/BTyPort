package android.bluetooth;

/** Local JVM boundary for tests that issue real controller connection requests. */
public class BluetoothAdapter {
    public static boolean checkBluetoothAddress(String address) {
        return address != null && address.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}");
    }

    public BluetoothDevice getRemoteDevice(String address) { return new BluetoothDevice(address); }
    public void closeProfileProxy(int profile, BluetoothProfile proxy) {}
}
