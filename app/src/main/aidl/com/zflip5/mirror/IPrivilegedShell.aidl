package com.zflip5.mirror;

import android.view.SurfaceControl;

interface IPrivilegedShell {
    String execute(String command);
    int getUid();
    String getTouchStatus();
    String startInnerMirror();
    String restoreDeviceState();
    String attachCoverSurface(in SurfaceControl hostSurface, int hostWidth, int hostHeight);
    boolean injectCoverTouch(int action, float x, float y, long downTime, long eventTime, int hostWidth, int hostHeight);
    boolean sendTouchEvent(int action, float x, float y);
    String detachCoverSurface();
}
