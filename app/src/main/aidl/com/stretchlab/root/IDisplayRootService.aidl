package com.stretchlab.root;

import android.view.MotionEvent;
import android.view.Surface;

interface IDisplayRootService {
    int createVirtualDisplay(in Surface surface, int width, int height, int dpi);
    String getLastError();
    boolean launchPackage(String packageName, int displayId);
    oneway void injectMotionEvent(in MotionEvent event, int displayId);
    oneway void injectBackKey(int displayId);
    void destroyVirtualDisplay();
    int getActiveDisplayId();
}
