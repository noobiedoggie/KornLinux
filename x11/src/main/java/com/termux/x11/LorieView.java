// Tiré de Termux:X11 (GPLv3), modifié pour KornLinux : pas de curseur affiché, pas de zoom, pas de souris ni de stylet,
// réglages remplacés par setScale, et la vue ne prend le clavier que si elle est visible.
package com.termux.x11;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.drawable.ColorDrawable;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.Editable;
import android.text.InputType;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.widget.FrameLayout;

import java.util.Set;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;

import dalvik.annotation.optimization.CriticalNative;
import dalvik.annotation.optimization.FastNative;

@SuppressLint({"WrongConstant", "ViewConstructor"})
@SuppressWarnings("deprecation")
public class LorieView extends FrameLayout {
    public static final int BUTTON_NONE = 0, BUTTON_LEFT = 1, BUTTON_RIGHT = 3;
    private static final int BUTTON_SCROLL = 4;

    // It is used in native code
    private void clientConnectedStateChanged() {}

    // It is used in native code
    private void serverHeartbeat(long uptimeMillis) {}

    private ClipboardManager clipboard;
    private long lastClipboardTimestamp = System.currentTimeMillis();
    private long mNativeContext;
    private final InputMethodManager mIMM = (InputMethodManager)getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Consumer<Surface> surfaceConsumer;
    private int scale = 100;
    private final Point p = new Point();
    private final Rect viewport = new Rect();
    private final Rect inputViewport = new Rect();
    private int obscuredBottom = 0;
    private float inputSourceLeft = 0.f, inputSourceTop = 0.f;
    private float inputSourceWidth = 0.f, inputSourceHeight = 0.f;
    boolean commitedText = false;
    /** KornLinux : ce que le clavier doit savoir de cet écran. */
    public String keyboardOptions = null;
    private final InputConnection mConnection = new BaseInputConnection(this, false) {
        private CharSequence currentComposingText = null;

        // We can not inspect X windows and get currently edited text
        // or even check if currently focused element in window is editable.
        @Override public Editable getEditable() {
            return null;
        }
        // Keeps track of nested begin/end batch edit to ensure this connection always has a
        // balanced impact on its associated TextView.
        // A negative value means that this connection has been finished by the InputMethodManager.
        private int mBatchEditNesting = 0;
        @Override
        public boolean beginBatchEdit() {
            synchronized (this) {
                if (mBatchEditNesting >= 0) {
                    mBatchEditNesting++;
                    if (mBatchEditNesting == 1) {
                        resetCursorPosition = false;
                        requestedPos = -1;
                    }
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean endBatchEdit() {
            synchronized (this) {
                if (mBatchEditNesting > 0) {
                    // When the connection is reset by the InputMethodManager and reportFinish
                    // is called, some endBatchEdit calls may still be asynchronously received from the
                    // IME. Do not take these into account, thus ensuring that this IC's final
                    // contribution to mTextView's nested batch edit count is zero.
                    mBatchEditNesting--;
                    if (mBatchEditNesting == 0) {
                        sendCursorPosition();
                        requestedPos = -1;
                    }
                    return mBatchEditNesting > 0;
                }
            }
            return false;
        }

        // Needed to trace current fake cursor position.
        int currentPos = 1, requestedPos;
        boolean resetCursorPosition;
        void sendCursorPosition() {
            if (resetCursorPosition) {
                mIMM.updateSelection(LorieView.this, -1, -1, -1, -1);
                currentPos = 1;
            }
            mIMM.updateSelection(LorieView.this, currentPos, currentPos, -1, -1);
        }

        // Needed to send arrow keys with IME's cursor control feature
        // Also gboard's word suggestions behave weird if there is no whitespace before cursor
        // and it always tries to remove whitespace after word so we put there ASCII letter.
        // Gboard stops suggesting words if it sees period after cursor.
        // Also in the case of whitespace it tries to remove it with `deleteSurroundingText`
        // so we can not use it here.
        @Override public CharSequence getTextBeforeCursor(int length, int flags) { return " "; }
        @Override public CharSequence getTextAfterCursor(int length, int flags) { return " "; }
        @Override public boolean setComposingRegion(int start, int end) { return true; }

        @Override
        public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                return new SurroundingText(beforeLength == 0 || afterLength == 0 ? " " : "  ", 1, 1, -1);
            else
                return null;
        }

        void sendKey(int k) {
            LorieView.this.sendKeyEvent(0, k, true);
            LorieView.this.sendKeyEvent(0, k, false);
        }

        @Override public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            if (requestedPos != -1 && requestedPos > currentPos && beforeLength > 0) {
                // sometimes gboard sees following whitespace and wants to remove it.
                // but we do not want to send backspace key events
                // because the whitespace is fake, it is required for cursor control
                requestedPos -= beforeLength;
                return true;
            }

            if (beforeLength == 1 && mBatchEditNesting > 0) {
                // in the case if this code was called between beginBatchEdit and endBatchEdit
                // most likely it was triggered by backspace key.
                // In the case of physical backspace we should cancel pending physical release
                keyReleaseHandler.removeMessages(KeyEvent.KEYCODE_DEL);
            }

            for (int i=0; i<beforeLength; i++)
                sendKey(KeyEvent.KEYCODE_DEL);
            for (int i=0; i<afterLength; i++)
                sendKey(KeyEvent.KEYCODE_FORWARD_DEL);

            currentPos -= beforeLength;
            if (currentPos <= 1)
                resetCursorPosition = true;

            return true;
        }

        @Override public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            return deleteSurroundingText(beforeLength, afterLength);
        }

        /**
         * X server itself does not provide any way to compose text.
         * But we can simply send text we want and erase it in the case if user does not need it.
         *
         * @noinspection SameReturnValue*/
        boolean replaceText(CharSequence newText, boolean reuse) {
            int oldLen = currentComposingText != null ? currentComposingText.length() : 0;
            int newLen = newText != null ? newText.length() : 0;
            if (oldLen > 0 && newLen > 0 && (currentComposingText.toString().startsWith(newText.toString())
                    || newText.toString().startsWith(currentComposingText.toString()))) {
                for (int i=0; i < oldLen - newLen; i++)
                    sendKey(KeyEvent.KEYCODE_DEL);
                if (newLen > oldLen)
                    sendTextEvent(newText.subSequence(oldLen, newLen).toString().getBytes(UTF_8));
            } else {
                for (int i = 0; i < oldLen; i++)
                    sendKey(KeyEvent.KEYCODE_DEL);
                if (newText != null)
                    sendTextEvent(newText.toString().getBytes(UTF_8));
            }

            currentComposingText = reuse ? newText : null;

            commitedText = true;
            return true;
        }

        public boolean setSelection(int start, int end) {
            // Samsung keyboard moves cursor by sending DPAD directional key events.
            // Gboard invokes `setSelection`. We should handle both ways.
            if (mBatchEditNesting == 0) { // outside of batchedit so most likely cursor control
                if (start == end) {
                    if (start < 1)
                        sendKey(KeyEvent.KEYCODE_DPAD_LEFT);
                    else if (start > 1)
                        sendKey(KeyEvent.KEYCODE_DPAD_RIGHT);
                }

                mIMM.updateSelection(LorieView.this, -1, -1, -1, -1);
                mIMM.updateSelection(LorieView.this, 1, 1, -1, -1);
                currentPos = 1;
            } else if (mBatchEditNesting > 0){
                // Most likely gboard following whitespace and wants to remove it
                if (start == end && start > currentPos)
                    requestedPos = start;
            }
            return true;
        }

        @Override public boolean setComposingText(CharSequence text, int newCursorPosition) {
            return replaceText(text, true);
        }

        @Override
        public boolean commitText(CharSequence text, int newPos) {
            if (newPos > 0)
                currentPos = Math.max(1, newPos - 1 + currentPos + text.length());
            else
                resetCursorPosition = true;
            if (mBatchEditNesting == 0)
                // beginBatchEdit was not called so it will not be reported otherwise
                sendCursorPosition();

            return replaceText(text, false);
        }

        @Override
        public boolean finishComposingText() {
            // We do not implement real composing, so no need to finish it.
            currentComposingText = null;
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            return LorieView.this.dispatchKeyEvent(event);
        }

        @Override
        public boolean requestCursorUpdates(int cursorUpdateMode) {
            mIMM.updateCursorAnchorInfo(LorieView.this, new CursorAnchorInfo.Builder()
                    .setComposingText(-1, null)
                    .setSelectionRange(currentPos, currentPos)
                    .build());
            return true;
        }

        @Override
        public boolean requestCursorUpdates(int cursorUpdateMode, int cursorUpdateFilter) {
            return requestCursorUpdates(cursorUpdateMode);
        }
    };
    @SuppressLint({"MissingSuperCall", "ViewConstructor"})
    private static class HoleSurfaceView extends SurfaceView {
        private final Rect hole = new Rect();
        private final int[] location = new int[2];

        HoleSurfaceView(Context context) { super(context); }

        void setHole(Rect rect) {
            if (hole.equals(rect))
                return;

            hole.set(rect);
            invalidate();
        }

        private void punchHole(Canvas canvas) {
            if (hole.isEmpty())
                return;

            canvas.save();
            canvas.clipRect(hole);
            canvas.drawColor(0, PorterDuff.Mode.CLEAR);
            canvas.restore();
        }

        @Override public void draw(Canvas canvas) { punchHole(canvas); }
        @Override protected void dispatchDraw(Canvas canvas) { punchHole(canvas); }

        @Override
        public boolean gatherTransparentRegion(Region region) {
            if (region != null && !hole.isEmpty()) {
                getLocationInWindow(location);
                region.op(location[0] + hole.left, location[1] + hole.top, location[0] + hole.right, location[1] + hole.bottom, Region.Op.UNION);
            }
            return true;
        }
    }

    private final HoleSurfaceView pictureView = new HoleSurfaceView(getContext());
    private final SurfaceHolder.Callback mSurfaceCallback = new SurfaceHolder.Callback() {
        @Override public void surfaceCreated(SurfaceHolder holder) {}

        @Override public void surfaceChanged(SurfaceHolder holder, int f, int width, int height) {
            surfaceConsumer.accept(holder.getSurface());
            updateViewport();
        }

        @Override public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceConsumer.accept(null);
        }
    };

    /** @param surfaceConsumer reçoit la surface où dessiner, ou null quand elle disparaît. */
    public LorieView(Context context, Consumer<Surface> surfaceConsumer) {
        super(context);
        this.surfaceConsumer = surfaceConsumer;
        pictureView.getHolder().addCallback(mSurfaceCallback);
        addView(pictureView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        clipboard = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        mNativeContext = nativeInit();
        setFiltering(mNativeContext, GLES20.GL_LINEAR);

        setFocusable(true);
        setFocusableInTouchMode(true);

        setBackground(new ColorDrawable(Color.TRANSPARENT) {
            public boolean isStateful() {
                return true;
            }
            public boolean hasFocusStateSpecified() {
                return true;
            }
        });
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER | InputDevice.SOURCE_CLASS_TRACKBALL);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        clipboard.removePrimaryClipChangedListener(clipboardListener);
        nativeDestroy(mNativeContext);
        mNativeContext = 0;
    }

    /** Branche la vue sur le serveur, une fois sa connexion obtenue. */
    public void attach(int fd) {
        connect(mNativeContext, fd);
        Surface surface = pictureView.getHolder().getSurface();
        surfaceConsumer.accept(surface != null && surface.isValid() ? surface : null);
        setClipboardSyncEnabled(mNativeContext, true, true);
        updateViewport();
        checkForClipboardChange();
    }

    /** Taille d'un point de l'écran Linux, en pour cent d'un point du téléphone. */
    public void setScale(int percent) {
        scale = percent;
        updateViewport();
    }

    /** Cachée, la vue rend sa surface et le serveur arrête de dessiner. */
    public void setActive(boolean active) {
        pictureView.setVisibility(active ? VISIBLE : INVISIBLE);
        if (active) requestFocus();
    }

    /** La surface où l'image est dessinée, pour en lire des points. */
    public SurfaceView getPicture() { return pictureView; }

    /** Convertit un point de cette vue en point de l'écran Linux. */
    public void toScreen(float[] point) {
        if (inputViewport.isEmpty()) return;
        point[0] = inputSourceLeft + (point[0] - inputViewport.left) * inputSourceWidth / inputViewport.width();
        point[1] = inputSourceTop + (point[1] - inputViewport.top) * inputSourceHeight / inputViewport.height();
    }

    /** Clavier ouvert, garde le point y de l'écran Linux visible, aux trois quarts de ce qui dépasse du clavier. */
    public void keepVisible(float y) { setZoomAnchor(mNativeContext, 0.f, y, 0.f, .75f); }

    /** Shows or hides the soft keyboard for this view, the same way focusing an editable field would. */
    public void setKeyboardVisible(boolean visible) {
        if (visible) {
            requestFocus();
            mIMM.showSoftInput(this, 0);
        } else
            mIMM.hideSoftInputFromWindow(getWindowToken(), 0);
    }

    public void toggleKeyboard() {
        WindowInsets insets = getRootWindowInsets();
        setKeyboardVisible(insets == null || !insets.isVisible(WindowInsets.Type.ime()));
    }

    // The X screen ends up slightly smaller than requested, libxcvt rounds the mode width down.
    private void setCvtDimensions(int width, int height) {
        int granularity = 8; // horizontal granularity of a cvt mode
        int rounded = Math.max(granularity, width - width % granularity);
        // 1366 is not a multiple of it, and libxcvt makes an exception for exactly this size.
        p.set(rounded == 1360 && height == 768 ? 1366 : rounded, height);
    }

    private void setRendererViewport(int viewportLeft, int viewportTop, int viewportWidth, int viewportHeight,
                                            float sourceLeft, float sourceTop, float sourceWidth, float sourceHeight) {
        handler.post(() -> {
            inputViewport.set(viewportLeft, viewportTop, viewportLeft + viewportWidth, viewportTop + viewportHeight);
            inputSourceLeft = sourceLeft;
            inputSourceTop = sourceTop;
            inputSourceWidth = sourceWidth;
            inputSourceHeight = sourceHeight;
            pictureView.setHole(inputViewport);
        });
    }

    /** Height of the picture the soft keyboard covers instead of the picture being shrunk for it. */
    public void setObscuredBottom(int height) {
        if (obscuredBottom == height)
            return;

        obscuredBottom = height;
        updateViewport();
    }

    private void updateViewport() {
        int width = getMeasuredWidth(), height = getMeasuredHeight();
        if (width == 0 || height == 0)
            return;

        setCvtDimensions(width * 100 / scale, height * 100 / scale);
        int drawW = width, drawH = height;
        if (drawW > drawH * p.x / p.y)
            drawW = drawH * p.x / p.y;
        else
            drawH = drawW * p.y / p.x;

        // The picture keeps its size when the soft keyboard covers the bottom, the server scrolls it instead.
        int visibleH = Math.max(0, height - obscuredBottom);
        int left = (width - drawW) / 2, top = Math.max(0, (visibleH - drawH) / 2);
        viewport.set(left, top, left + drawW, top + drawH);
        int hiddenBottom = Math.max(0, viewport.bottom - visibleH);
        if (hiddenBottom == 0 || inputSourceWidth == 0.f || inputSourceHeight == 0.f) {
            inputViewport.set(viewport);
            inputSourceLeft = inputSourceTop = 0.f;
            inputSourceWidth = p.x;
            inputSourceHeight = p.y;
        }
        setViewport(mNativeContext, viewport.left, viewport.top, viewport.width(), viewport.height(), p.x, p.y, hiddenBottom);
        pictureView.setHole(inputViewport);
        int framerate = (int) (getDisplay() != null ? getDisplay().getRefreshRate() : 60);
        sendWindowChange(mNativeContext, p.x, p.y, framerate, "builtin");
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        updateViewport();
    }

    /** Défilement, en 120es de cran de molette ; positif vers le bas et la droite. */
    public void scroll(float deltaX, float deltaY) { sendMouseEvent(mNativeContext, deltaX, deltaY, BUTTON_SCROLL, false, true); }

    static final Set<Integer> imeBuggyKeys = Set.of(
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent.KEYCODE_SHIFT_RIGHT
    );

    Handler keyReleaseHandler = new Handler(Looper.getMainLooper()) {
        @Override public void handleMessage(Message msg) {
            if (msg.what != 0)
                sendKeyEvent(0, msg.what, false);
        }
    };

    @Override
    public boolean dispatchKeyEventPreIme(KeyEvent event) {
        if (imeBuggyKeys.contains(event.getKeyCode())) {
            keyReleaseHandler.removeMessages(event.getKeyCode());

            // IME does not handle/send events for some keys correctly correctly.
            // So we should send key release manually in the case if IME will not send it...
            // I.e. in the case of CTRL+Backspace IME does not send Backspace release event.
            int action = event.getAction();
            if (action == KeyEvent.ACTION_UP)
                keyReleaseHandler.sendEmptyMessageDelayed(event.getKeyCode(), 50);
        }

        return super.dispatchKeyEventPreIme(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (imeBuggyKeys.contains(event.getKeyCode())) {
            // remove messages we posted in dispatchKeyEventPreIme
            int action = event.getAction();
            if (action == KeyEvent.ACTION_UP)
                keyReleaseHandler.removeMessages(event.getKeyCode());
        }

        switch (event.getKeyCode()) {
            // Laissées à Android.
            case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_VOLUME_UP: case KeyEvent.KEYCODE_VOLUME_DOWN: case KeyEvent.KEYCODE_POWER:
                return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE) {
            if (event.getCharacters() != null) sendTextEvent(event.getCharacters().getBytes(UTF_8));
            return true;
        }
        return sendKeyEvent(event.getScanCode(), event.getKeyCode(), event.getAction() == KeyEvent.ACTION_DOWN);
    }

    private final ClipboardManager.OnPrimaryClipChangedListener clipboardListener = this::checkForClipboardChange;

    // It is used in native code
    void setClipboardText(String text) {
        clipboard.setPrimaryClip(ClipData.newPlainText("KornLinux", text));

        // Android does not send PrimaryClipChanged event to the window which posted event
        // But in the case we are owning focus and clipboard is unchanged it will be replaced by the same value on X server side.
        // Not cool in the case if user installed some clipboard manager, clipboard content will be doubled.
        lastClipboardTimestamp = System.currentTimeMillis() + 150;
    }

    /** @noinspection unused*/ // It is used in native code
    void requestClipboard() {
        ClipDescription desc = clipboard.getPrimaryClipDescription();
        boolean isText = desc != null && (desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML));
        CharSequence clip = isText ? clipboard.getText() : null;
        String text = clip != null ? clip.toString() : "";

        // A requesting X11 client blocks on a SelectionNotify, so this must always answer, even
        // with an empty string, or the request is left unresolved.
        sendClipboardEvent(mNativeContext, text.getBytes(UTF_8));
        if (!text.isEmpty())
            Log.d("CLIP", "sending clipboard contents (" + text.length() + " chars)");
    }

    public void checkForClipboardChange() {
        ClipDescription desc = clipboard.getPrimaryClipDescription();
        long timestamp = desc == null ? 0 : desc.getTimestamp();
        if (desc != null &&
                lastClipboardTimestamp < timestamp &&
                desc.getMimeTypeCount() == 1 &&
                (desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                        desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML))) {
            lastClipboardTimestamp = timestamp;
            sendClipboardAnnounce(mNativeContext);
            Log.d("CLIP", "sending clipboard announce");
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);

        if (hasFocus && isShown())
            requestFocus();

        if (hasFocus) {
            clipboard.addPrimaryClipChangedListener(clipboardListener);
            checkForClipboardChange();
        } else
            clipboard.removePrimaryClipChangedListener(clipboardListener);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_NORMAL;
        outAttrs.privateImeOptions = keyboardOptions;
        outAttrs.actionLabel = "↵";
        // Note that IME_ACTION_NONE cannot be used as that makes it impossible to input newlines using the on-screen
        // keyboard on Android TV (see https://github.com/termux/termux-app/issues/221).
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return mConnection;
    }

    /**
     * Unfortunately there is no direct way to focus inside X windows.
     * As a workaround we will reset IME on X window focus change and any user interaction
     * with LorieView except sending keys, text (Unicode) and mouse movements.
     * We must reset IME to get rid of pending composing, predictive text and other status related stuff.
     * It is called from native code, not from Java.
     * @noinspection unused
     */
    void resetIme() {
        if (!commitedText)
            return;

        postDelayed(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                mIMM.invalidateInput(this);
            else
                mIMM.restartInput(this);
        }, 10);
    }

    @FastNative private native long nativeInit();
    @FastNative private native void nativeDestroy(long ptr);
    @FastNative private native void setFiltering(long ptr, int filtering);
    @FastNative private native void setClipboardSyncEnabled(long ptr, boolean enabled, boolean ignored);
    @FastNative private native void sendClipboardAnnounce(long ptr);
    @FastNative private native void sendClipboardEvent(long ptr, byte[] text);
    @FastNative private native void sendWindowChange(long ptr, int width, int height, int framerate, String name);
    @FastNative private native void setViewport(long ptr, int x, int y, int width, int height, int expectedWidth, int expectedHeight, int hiddenBottom);
    @FastNative private native void setRendererZoom(long ptr, int percent);
    @FastNative private native void setZoomAnchor(long ptr, float sourceX, float sourceY, float fracX, float fracY);
    @FastNative private native void clearZoomAnchor(long ptr);
    @FastNative private native void setFollowCursorPan(long ptr, boolean enabled);
    @FastNative private native long getCursorPosition(long ptr);
    @FastNative private native boolean getCursorState(long ptr, int[] state);
    @FastNative private native void sendSync(long ptr, int serial);

    @FastNative private static native void connect(long ptr, int fd);
    @FastNative private static native int getServerUid(long ptr);
    @CriticalNative private static native boolean connected(long ptr);
    @FastNative private static native void startLogcat(long ptr, int fd);

    /** Envoie un mot au clavier, s'il est ouvert ici. */
    public void tellKeyboard(String action) { mIMM.sendAppPrivateCommand(this, action, null); }

    /** Bouge le pointeur au point x, y de l'écran Linux. */
    public void movePointer(float x, float y) { sendMouseEvent(mNativeContext, x, y, BUTTON_NONE, false, false); }

    /** Appuie sur un bouton de la souris ou le relâche, là où est le pointeur. */
    public void sendButton(int button, boolean down) { sendMouseEvent(mNativeContext, 0, 0, button, down, true); }

    private boolean sendKeyEvent(int scanCode, int keyCode, boolean down) { return sendKeyEvent(mNativeContext, scanCode, keyCode, down); }
    private void sendTextEvent(byte[] text) { sendTextEvent(mNativeContext, text); }

    // It is used in native code
    private void onSyncReply(int serial) {}

    // La bibliothèque refuse de se charger s'il manque une seule de ces déclarations, même inutilisée.
    @FastNative private native void sendMouseEvent(long ptr, float x, float y, int whichButton, boolean buttonDown, boolean relative);
    @FastNative private native void sendTouchEvent(long ptr, int action, int id, int x, int y);
    @FastNative private native void sendStylusEvent(long ptr, float x, float y, int pressure, int tiltX, int tiltY, int orientation, int buttons, boolean eraser, boolean mouseMode);
    @FastNative private native void requestStylusEnabled(long ptr, boolean enabled);
    @FastNative private native void sendLockKeysState(long ptr, int state);
    @FastNative private native boolean sendKeyEvent(long ptr, int scanCode, int keyCode, boolean keyDown);
    @FastNative private native void sendTextEvent(long ptr, byte[] text);
    @CriticalNative private static native boolean requestConnection(long ptr);
    @CriticalNative private static native long getLastInputTimestamp();
    @CriticalNative private static native void markUserActivity();

    static class CriticalNativeProbe { @CriticalNative static native boolean probe(long value); }

    static {
        System.loadLibrary("Xlorie");
    }
}
