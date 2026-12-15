package com.zflip5.mirror;

import android.view.SurfaceControl;

interface IPrivilegedShell {
    String execute(String command);
    int getUid();
    String startInnerMirror();
    String attachCoverSurface(in SurfaceControl hostSurface, int hostWidth, int hostHeight);
    String detachCoverSurface();
}
