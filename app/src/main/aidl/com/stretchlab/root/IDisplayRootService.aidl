package com.stretchlab.root;

import android.view.MotionEvent;
import android.view.Surface;

interface IDisplayRootService {
    int createVirtualDisplay(in Surface surface, int width, int height, int dpi);
    void updateSurface(in Surface surface);
    String getLastError();
    boolean launchPackage(String packageName, int displayId);
    void injectMotionEvent(in MotionEvent event, int displayId);
    oneway void injectBackKey(int displayId);
    void setRefreshRateLock(boolean enable);
    float[] readEspFrame(String packageName, in long[] offsets);
    void closeEspReader();
    void destroyVirtualDisplay();
    int getActiveDisplayId();
}
