package com.hyperairplay.ipc;

import com.hyperairplay.ipc.AirPlayDeviceParcel;

interface IAirPlayBridgeCallback {
    oneway void onDevicesChanged(in List<AirPlayDeviceParcel> compatibleDevices);
    oneway void onSessionStateChanged(String deviceId, int state, String streamMode, int latencyMs, String message);
    oneway void onVolumeChanged(String deviceId, int volumePercent);
    oneway void onLatencySyncChanged(boolean active, long timestampOffsetMs, long outputLatencyMs, String streamMode);
}
