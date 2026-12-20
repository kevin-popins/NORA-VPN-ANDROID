package com.privatevpn.app.vpn.dataplane;

import android.os.ParcelFileDescriptor;
import com.privatevpn.app.vpn.dataplane.IEngineEvents;

oneway interface INativeEngine {
    void start(in ParcelFileDescriptor tun, String proxyUrl, int mtu, IEngineEvents events);
    void stop(IEngineEvents owner);
    void retire(IEngineEvents owner);
}
