package com.riyadm.openacr.priv;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import com.riyadm.openacr.priv.IDaemonCallback;

interface IRecorderDaemon {
    int version() = 1;
    int uid() = 2;
    void attach(IBinder token, IDaemonCallback callback) = 3;
    /** @param nativeRate sample rate to ask the phone for, 0 for the same as rate */
    ParcelFileDescriptor start(String session, String rung, int rate, int nativeRate) = 4;
    void switchRung(String rung, int nativeRate) = 5;
    void stop(String session) = 6;
    Bundle probe() = 7;
    String[] spools() = 8;
    ParcelFileDescriptor openSpool(String name) = 9;
    void dropSpool(String name) = 10;
    Bundle prepareApp(in String[] steps) = 11;
    void quit() = 12;
    /** Starts the version of the daemon that belongs to the installed app. It replaces this one. */
    void relaunch() = 13;
    /** Shizuku calls this one to end the service. */
    void destroy() = 16777114;
}
