package android.bluetooth;

import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.Executor;

/** Only the HID operations exercised by JVM recovery tests; no platform acceptance claim. */
public class BluetoothHidDevice implements BluetoothProfile {
    public static final byte SUBCLASS1_COMBO = (byte) 0xc0;
    public int state = BluetoothProfile.STATE_CONNECTED;
    public boolean accepted = true;
    public RuntimeException failure;
    public Runnable duringConnect;
    public Runnable duringDisconnect;
    public int disconnectCalls;
    public int connectCalls;
    public final List<String> connectedAddresses = new ArrayList<>();
    public final List<String> disconnectedAddresses = new ArrayList<>();
    public volatile int unregisterCalls;
    public boolean unregisterAccepted = true;
    public Runnable duringUnregister;
    public boolean registerAccepted = true;
    public final List<BluetoothHidDeviceAppSdpSettings> registrations = new ArrayList<>();
    public final List<Callback> callbacks = new ArrayList<>();
    public boolean registerApp(BluetoothHidDeviceAppSdpSettings sdp,
            BluetoothHidDeviceAppQosSettings in, BluetoothHidDeviceAppQosSettings out,
            Executor executor, Callback callback) {
        registrations.add(sdp);
        callbacks.add(callback);
        return registerAccepted;
    }
    public boolean unregisterApp() {
        unregisterCalls++;
        if (duringUnregister != null) duringUnregister.run();
        return unregisterAccepted;
    }
    public int getConnectionState(BluetoothDevice device) { return state; }
    public List<BluetoothDevice> getConnectedDevices() { return Collections.emptyList(); }
    public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] states) { return Collections.emptyList(); }
    public boolean connect(BluetoothDevice device) {
        connectCalls++;
        connectedAddresses.add(device.getAddress());
        if (duringConnect != null) duringConnect.run();
        if (failure != null) throw failure;
        return accepted;
    }
    public boolean disconnect(BluetoothDevice device) {
        disconnectCalls++;
        disconnectedAddresses.add(device.getAddress());
        if (duringDisconnect != null) duringDisconnect.run();
        return true;
    }
    public int reportErrorCalls;
    public int replyReportCalls;
    public byte lastReportError;
    public byte[] lastReplyReport;
    public RuntimeException controlReportFailure;

    public boolean reportError(BluetoothDevice device, byte error) {
        reportErrorCalls++;
        lastReportError = error;
        if (controlReportFailure != null) throw controlReportFailure;
        return true;
    }

    public boolean replyReport(BluetoothDevice device, byte type, byte id, byte[] data) {
        replyReportCalls++;
        lastReplyReport = data;
        if (controlReportFailure != null) throw controlReportFailure;
        return true;
    }

    public static class Callback {
        public void onAppStatusChanged(BluetoothDevice device, boolean registered) {}
        public void onConnectionStateChanged(BluetoothDevice device, int state) {}
        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {}
        public void onGetReport(BluetoothDevice device, byte type, byte id, int size) {}
    }
}
