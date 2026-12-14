package com.hyperairplay.ipc;

import android.os.ParcelFileDescriptor;
import com.hyperairplay.ipc.AirPlayDeviceParcel;
import com.hyperairplay.ipc.IAirPlayBridgeCallback;

interface IAirPlayBridgeService {
    void registerCallback(IAirPlayBridgeCallback callback);
    void unregisterCallback(IAirPlayBridgeCallback callback);
    List<AirPlayDeviceParcel> getCompatibleDevices();
    void triggerScan();
    void stopScan();
    ParcelFileDescriptor startPipeSession(String deviceId, int initialVolume);
    void setVolume(String deviceId, int volumePercent);
    void stopSession();
    int getActiveSessionState(String deviceId);
    int getVolume(String deviceId);
    String getActiveDeviceId();
    void reportMiLinkHookActive(boolean active, String detail);
    void stopPipeSessionIfActive(String deviceId);
}
