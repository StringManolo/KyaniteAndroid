package com.termux.x11;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.termux.x11.input.InputEventSender;
import com.termux.x11.input.TouchInputHandler;

/**
 * Hosts one {@link LorieView} (the X server's screen) outside of Termux:X11's own Activity.
 *
 * It keeps the name MainActivity because the copied Termux:X11 classes (LorieView, TouchInputHandler, InputEventSender)
 * refer to it, but it is a plain {@link ContextWrapper}: it can be built on top of an Activity (fullscreen desktop),
 * of a Service context (overlay window) or of the terminal activity (the desktop shown inside the terminal's window).
 * What the original Activity did for the view (service connection, input handler, key listener) is done here; the
 * toolbar, extra keys and preference screens are not part of Kyanite's desktop.
 */
public class MainActivity extends ContextWrapper {
    public static final String ACTION_CUSTOM = "com.termux.x11.CmdEntryPoint.ACTION_CUSTOM";
    public static final Handler handler = new Handler(Looper.getMainLooper());

    static {
        System.loadLibrary("Xlorie");
    }

    /**
     * Registered by libXlorie.so's JNI_OnLoad (RegisterNatives on com.termux.x11.MainActivity).
     * Termux:X11's own MainActivity declares it, and so must this host: if the method is missing, RegisterNatives
     * throws NoSuchMethodError, the pending exception makes ART abort the next JNI call and the X server dies
     * with exit 134 (SIGABRT) while loading the library. It is not called from here; it only has to exist.
     * (The native side calls ActivityOptions.setLaunchWindowingMode(options, WINDOWING_MODE_FREEFORM).)
     * Keep every native method that libXlorie.so registers on this class declared here when updating the .so.
     */
    @SuppressWarnings("unused")
    private static native void nativeSetLaunchWindowingModeFreeform(Object activityOptions);

    /**
     * Looked up by name by libXlorie.so's nativeInit (GetFieldID on this class) and written by the native code
     * (SetLongField on LorieView.activity) as the X server's heartbeat. Nothing in Java has to read it, but it has to
     * exist: a missing field leaves a pending NoSuchFieldError and the app aborts in LorieView's constructor.
     */
    @SuppressWarnings("unused")
    volatile long lastServerHeartbeat;

    /**
     * Called by libXlorie.so (nativeInit looks it up with GetMethodID on this class, and calls it on LorieView.activity)
     * when the X connection of the view comes or goes, from a native thread. If it is missing nativeInit calls
     * JNI FatalError ("method clientConnectedStateChanged ()V not found") and the whole app dies with SIGABRT.
     */
    @SuppressWarnings("unused")
    void clientConnectedStateChanged() {
        handler.post(() -> {
            if (destroyed || lorieView == null)
                return;
            callbacks.onConnectionChanged(lorieView.connected());
        });
    }

    public interface Callbacks {
        /** The X server asked to close the window (e.g. the "exit" action of a gesture). */
        void onExitRequested();
        /** The client side of the X connection came up / went away. */
        void onConnectionChanged(boolean connected);
    }

    public Prefs prefs;
    public TouchInputHandler mInputHandler;

    private final Callbacks callbacks;
    private ICmdEntryInterface service;
    private LorieView lorieView;
    private FrameLayout root;
    private boolean externalKeyboardConnected;
    private boolean destroyed;

    private final Runnable connectRetry = () -> {
        if (!destroyed && lorieView != null && !lorieView.connected())
            tryConnect();
    };

    public MainActivity(Context base, Prefs prefs, Callbacks callbacks) {
        super(base);
        this.prefs = prefs;
        this.callbacks = callbacks;
    }

    /** Unwraps the host a view's Context was created with, if any. */
    public static MainActivity findActivity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof MainActivity)
                return (MainActivity) context;
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }

    public String getTag() {
        return "";
    }

    public ComponentName getComponentName() {
        return new ComponentName(getPackageName(), "com.termux.x11.MainActivity");
    }

    public LorieView getLorieView() {
        return lorieView;
    }

    // ------------------------------------------------------------------ view

    /** Builds the view tree (call on the UI thread). Add the result to any ViewGroup. */
    public View createView() {
        lorieView = new LorieView(this);
        lorieView.setFocusable(true);
        lorieView.setFocusableInTouchMode(true);

        root = new FrameLayout(this);
        root.setFocusable(false);
        root.addView(lorieView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mInputHandler = new TouchInputHandler(this, new InputEventSender(this, lorieView));
        final FrameLayout parent = root;
        final LorieView view = lorieView;

        parent.setOnTouchListener((v, e) -> {
            // Avoid batched MotionEvent objects and reduce potential latency.
            if (e.getAction() == MotionEvent.ACTION_DOWN)
                parent.requestUnbufferedDispatch(e);
            return mInputHandler.handleTouchEvent(parent, view, e);
        });
        parent.setOnHoverListener((v, e) -> mInputHandler.handleTouchEvent(parent, view, e));
        parent.setOnGenericMotionListener((v, e) -> mInputHandler.handleTouchEvent(parent, view, e));
        view.setOnCapturedPointerListener((v, e) -> mInputHandler.handleTouchEvent(view, view, e));
        parent.setOnCapturedPointerListener((v, e) -> mInputHandler.handleTouchEvent(view, view, e));
        view.setOnKeyListener((v, k, e) -> mInputHandler.sendKeyEvent(e));
        view.setCallback((w, h, t) -> mInputHandler.handleInputTransformChanged(w, h, t));

        mInputHandler.reloadPreferences(prefs);
        return root;
    }

    /** Releases everything; the view must not be used afterwards. */
    public void destroy() {
        destroyed = true;
        handler.removeCallbacks(connectRetry);
        service = null;
        if (mInputHandler != null)
            mInputHandler.onDestroy();
        if (lorieView != null) {
            lorieView.connect(-1);
        }
    }

    public void onPreferencesChanged() {
        if (lorieView == null || mInputHandler == null)
            return;
        mInputHandler.reloadPreferences(prefs);
        lorieView.reloadPreferences(prefs);
    }

    // ------------------------------------------------------------------ X server connection

    public void connectToService(IBinder ibinder) {
        service = ICmdEntryInterface.Stub.asInterface(ibinder);
        try {
            if (service != null && service.asBinder().isBinderAlive()) {
                ParcelFileDescriptor logcat = service.getLogcatOutput();
                if (logcat != null)
                    lorieView.startLogcat(logcat.detachFd());
                tryConnect();
            }
        } catch (Exception e) {
            Log.e("X11Host", "Something went wrong while we were establishing connection", e);
        }
    }

    public void disconnectService() {
        service = null;
        handler.post(() -> {
            if (lorieView != null)
                lorieView.connect(-1);
            callbacks.onConnectionChanged(false);
        });
    }

    /** Starts looking for the X server (call once the view is on screen). */
    public void start() {
        tryConnect();
    }

    boolean tryConnect() {
        if (destroyed || lorieView == null)
            return false;
        if (lorieView.connected()) {
            handler.removeCallbacks(connectRetry);
            return false;
        }

        if (service == null) {
            lorieView.requestConnection();
            scheduleConnect();
            return true;
        }

        try {
            ParcelFileDescriptor fd = service.getXConnection();
            if (fd != null) {
                lorieView.connect(fd.detachFd());
                lorieView.sendSurface();
                lorieView.triggerCallback();
                lorieView.reloadPreferences(prefs);
                mInputHandler.reloadPreferences(prefs);
                callbacks.onConnectionChanged(true);
            } else
                scheduleConnect();
        } catch (Exception e) {
            Log.e("X11Host", "Something went wrong while we were establishing connection", e);
            service = null;
            scheduleConnect();
        }
        return false;
    }

    private void scheduleConnect() {
        handler.removeCallbacks(connectRetry);
        handler.postDelayed(connectRetry, 250);
    }

    /** The X server draws into the surface itself. */
    void windowChanged(Surface surface) {
        if (service == null)
            return;
        try {
            service.windowChanged(surface);
        } catch (RemoteException e) {
            Log.e("X11Host", "Failed to hand the surface over to the X server", e);
        }
    }

    void cursorWindowChanged(Surface surface) {
        if (service == null)
            return;
        try {
            service.cursorWindowChanged(surface);
        } catch (RemoteException e) {
            Log.e("X11Host", "Failed to hand the cursor surface over to the X server", e);
        }
    }

    // ------------------------------------------------------------------ used by the input classes

    public boolean handleKey(KeyEvent e) {
        return mInputHandler != null && mInputHandler.sendKeyEvent(e);
    }

    public void getRealMetrics(DisplayMetrics m) {
        if (lorieView != null && lorieView.getDisplay() != null)
            lorieView.getDisplay().getRealMetrics(m);
    }

    public void setCapturingEnabled(boolean enabled) {
        if (mInputHandler != null)
            mInputHandler.setCapturingEnabled(enabled);
    }

    public void setExternalKeyboardConnected(boolean connected) {
        externalKeyboardConnected = connected;
        if (lorieView == null)
            return;
        if (connected && !prefs.showIMEWhileExternalConnected.get())
            lorieView.setKeyboardVisible(false);
        lorieView.requestFocus();
    }

    public void toggleKeyboardVisibility() {
        if (lorieView == null)
            return;
        if (!externalKeyboardConnected || prefs.showIMEWhileExternalConnected.get())
            lorieView.toggleKeyboardVisible();
        else
            lorieView.setKeyboardVisible(false);
    }

    public void toggleExtraKeys() {
        // Kyanite's desktop has no extra-keys bar.
    }

    public void finish() {
        callbacks.onExitRequested();
    }
}
