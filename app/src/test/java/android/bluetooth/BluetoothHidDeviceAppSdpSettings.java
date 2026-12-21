package android.bluetooth;

/** Records only the immutable SDP bytes passed to the production Binder boundary. */
public class BluetoothHidDeviceAppSdpSettings {
    public final byte[] descriptor;
    public BluetoothHidDeviceAppSdpSettings(String name, String description, String provider,
            byte subclass, byte[] descriptor) {
        this.descriptor = descriptor.clone();
    }
}
