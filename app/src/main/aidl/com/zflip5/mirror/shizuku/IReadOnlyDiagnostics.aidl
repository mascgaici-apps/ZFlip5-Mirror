package com.zflip5.mirror.shizuku;

interface IReadOnlyDiagnostics {
    void destroy() = 16777114;
    String collectReadOnlyDiagnostics() = 1;
    String collectTaskInventory() = 2;
    String moveOwnTaskToDisplay(int taskId, int displayId) = 3;
    String requestConcurrentStateWithWatchdog(int seconds) = 4;
    String restoreDeviceState() = 5;
    String createAndMoveProbeTask(int displayId) = 6;
}
