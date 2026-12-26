package com.zflip5.mirror.displaystate;

/** Read-only diagnostics exposed by the isolated Shizuku UserService. */
interface IDisplayStateShell {
    int getUid();
    String inspectDeviceState();
}
