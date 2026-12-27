package com.riyadm.openacr.priv;

oneway interface IDaemonCallback {
    /** The phone's audio mode changed, or another app took over the microphone during a call. */
    void onCallAudio(int mode, String packageName) = 1;
}
