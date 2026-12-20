package com.privatevpn.app.vpn.dataplane;

oneway interface IEngineEvents {
    void started();
    void stopResult(int code);
    void exited(int code);
    void rejected();
}
