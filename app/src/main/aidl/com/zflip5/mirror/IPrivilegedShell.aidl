package com.zflip5.mirror;

import android.view.SurfaceControl;

interface IPrivilegedShell {
    String execute(String command);
    int getUid();
    String getTouchStatus();
    String getTouchDiagnostics();
    int getInputViewportOrientation();
    int[] getInputViewportGeometry();
    float[] getMirrorTransform();
    String getRuntimeProfile();
    String startInnerMirror();
    String restoreDeviceState();
    String attachCoverSurface(in SurfaceControl hostSurface, int hostWidth, int hostHeight);
    boolean injectCoverTouch(int action, float x, float y, long downTime, long eventTime, int hostWidth, int hostHeight);
    boolean sendTouchEvent(int action, float x, float y, float coverX, float coverY, int coverWidth, int coverHeight, int rotation, int physicalWidth, int physicalHeight, int logicalWidth, int logicalHeight, long downTime, long eventTime);
    boolean updateMirrorTransform(float scale, float positionX, float positionY);
    boolean sendMultiTouchEvent(int action, in int[] pointerIds, in float[] xs, in float[] ys, in float[] pressures, in float[] sizes, int pointerCount, long downTime, long eventTime);
    boolean hasActiveMirror();
    boolean setMirrorWindowLocked(boolean locked);
    boolean isMirrorWindowLocked();
    boolean resetMirrorTransform();
    String detachCoverSurface();
    String detachCoverSurfaceForReattach();
}
