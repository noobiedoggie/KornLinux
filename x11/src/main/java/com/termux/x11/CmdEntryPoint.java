// Tiré de Termux:X11 (GPLv3), réduit pour KornLinux : le serveur est lancé par un service Android, sans ligne de commande.
package com.termux.x11;

import android.os.ConditionVariable;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.view.Surface;

import dalvik.annotation.optimization.CriticalNative;

public class CmdEntryPoint extends ICmdEntryInterface.Stub {
    private final ConditionVariable ready = new ConditionVariable();

    /** À créer sur un fil qui a un Looper, avec TMPDIR et XKB_CONFIG_ROOT déjà réglés. */
    public CmdEntryPoint(String... args) {
        if (!start(args))
            throw new IllegalStateException("Le serveur graphique n'a pas démarré");
    }

    /** Les demandes attendent que le serveur soit prêt. */
    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        ready.block();
        return super.onTransact(code, data, reply, flags);
    }

    // Appelées par la bibliothèque.
    void setDocumentTag(String tag) { ready.open(); }
    private void sendBroadcast() {}
    private void sendBroadcastDelayed() {}

    public native boolean start(String[] args);
    public native void windowChanged(Surface surface);
    public native void cursorWindowChanged(Surface surface);
    public native ParcelFileDescriptor getXConnection();
    public native ParcelFileDescriptor getLogcatOutput();
    public native void reportFatalError(String message);
    public boolean isProbing() { return false; }
    public void probeDrawn(int pixel) {}
    @CriticalNative private static native boolean connected();

    static { System.loadLibrary("Xlorie"); }
}
