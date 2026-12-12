package dev.glten;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Terminal front end. xterm.js renders the screen inside a WebView; bytes go
 * to and from the session hosted by {@link TerminalService}.
 */
public class MainActivity extends AppCompatActivity implements Session.Listener {

    private static final String TAG = "glten";
    private static final String PREFS = "glten";
    private static final String PREF_FONT_SIZE = "font_size";
    private static final int DEFAULT_FONT_SIZE = 13;
    private static final int MIN_FONT_SIZE = 8;
    private static final int MAX_FONT_SIZE = 28;

    private WebView webView;
    private View setupView;
    private ProgressBar progress;
    private TextView status;
    private Button action;
    private Environment environment;

    private TerminalService service;
    private Session session;
    private boolean bound;
    private boolean bindRequested;
    private boolean pageReady;
    private boolean installing;

    private volatile int rows = 24;
    private volatile int cols = 80;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicBoolean flushScheduled = new AtomicBoolean();
    private final ByteArrayOutputStream pendingOutput = new ByteArrayOutputStream();

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((TerminalService.LocalBinder) binder).service();
            bound = true;
            maybeStartSession();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);

        setupView = findViewById(R.id.setup);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        action = findViewById(R.id.action);
        webView = findViewById(R.id.terminal);

        environment = new Environment(this);
        configureWebView();
        action.setOnClickListener(v -> onActionClicked());

        if (environment.isInstalled()) {
            showTerminal();
        } else {
            showIntro();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindToService();
    }

    @Override
    protected void onStop() {
        if (session != null) {
            session.removeListener(this);
        }
        if (bindRequested) {
            unbindService(connection);
            bindRequested = false;
            bound = false;
            service = null;
        }
        super.onStop();
    }

    /** Starts the foreground service and binds to it exactly once per visible period. */
    private void bindToService() {
        if (bindRequested || !environment.isInstalled()) {
            return;
        }
        ContextCompat.startForegroundService(this, new Intent(this, TerminalService.class));
        bindService(new Intent(this, TerminalService.class), connection, Context.BIND_AUTO_CREATE);
        bindRequested = true;
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- terminal

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        // Keep the terminal grid tied to the real viewport, not to the system
        // font scale.
        settings.setTextZoom(100);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);

        webView.setBackgroundColor(getColor(R.color.bg));
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.setWebViewClient(new WebViewClient());
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        webView.loadUrl("file:///android_asset/terminal/index.html");
    }

    private void showTerminal() {
        setupView.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        webView.requestFocus();
    }

    private void maybeStartSession() {
        if (!bound || service == null || !pageReady || installing || !environment.isInstalled()) {
            return;
        }
        io.execute(() -> {
            try {
                Session started = service.ensureSession(rows, cols);
                main.post(() -> attach(started));
            } catch (IOException e) {
                Log.e(TAG, "cannot start session", e);
                main.post(() -> showError(getString(R.string.setup_failed) + ": " + e.getMessage()));
            }
        });
    }

    private void attach(Session started) {
        if (session != started) {
            if (session != null) {
                session.removeListener(this);
            }
            session = started;
            session.addListener(this);
        }
        webView.evaluateJavascript("window.psReset()", null);
        byte[] scrollback = started.scrollback();
        if (scrollback.length > 0) {
            push(scrollback);
        }
        started.resize(rows, cols);
        applyFontSize();
    }

    private void push(byte[] data) {
        if (!pageReady) {
            return;
        }
        String encoded = Base64.encodeToString(data, Base64.NO_WRAP);
        webView.evaluateJavascript("window.psWrite('" + encoded + "')", null);
    }

    @Override
    public void onOutput(byte[] data, int offset, int length) {
        synchronized (pendingOutput) {
            pendingOutput.write(data, offset, length);
        }
        if (flushScheduled.compareAndSet(false, true)) {
            main.post(this::flush);
        }
    }

    private void flush() {
        flushScheduled.set(false);
        byte[] chunk;
        synchronized (pendingOutput) {
            chunk = pendingOutput.toByteArray();
            pendingOutput.reset();
        }
        if (chunk.length > 0) {
            push(chunk);
        }
    }

    @Override
    public void onExited(int exitCode) {
        main.post(() -> {
            push(("\r\n\u001b[0;90m[session ended with exit code " + exitCode
                    + "]\u001b[0m\r\n").getBytes(StandardCharsets.UTF_8));
            if (session == null || !session.isAlive()) {
                session = null;
            }
        });
    }

    // ------------------------------------------------------------------ setup

    private void showIntro() {
        installing = false;
        setupView.setVisibility(View.VISIBLE);
        webView.setVisibility(View.GONE);
        progress.setIndeterminate(false);
        progress.setProgress(0);
        status.setText(R.string.setup_ready);
        action.setText(R.string.setup_start);
        action.setEnabled(true);
    }

    private void onActionClicked() {
        if (installing) {
            return;
        }
        if (environment.isInstalled()) {
            // The userland is there; only the session failed to start.
            showTerminal();
            bindToService();
            maybeStartSession();
        } else {
            startInstall();
        }
    }

    private void showError(String message) {
        installing = false;
        setupView.setVisibility(View.VISIBLE);
        webView.setVisibility(View.GONE);
        progress.setIndeterminate(false);
        progress.setProgress(0);
        status.setText(message);
        action.setText(R.string.setup_retry);
        action.setEnabled(true);
    }

    private void startInstall() {
        if (installing) {
            return;
        }
        installing = true;
        action.setEnabled(false);
        action.setText(R.string.setup_preparing);
        progress.setIndeterminate(true);
        status.setText(R.string.setup_preparing);

        io.execute(() -> {
            try {
                environment.install((stage, done, total) -> main.post(() -> {
                    if (total > 0) {
                        progress.setIndeterminate(false);
                        progress.setProgress((int) Math.min(1000, done * 1000 / total));
                        status.setText(stage + "\n"
                                + (done / (1024 * 1024)) + " / " + (total / (1024 * 1024)) + " MB");
                    } else {
                        progress.setIndeterminate(true);
                        status.setText(stage);
                    }
                }));
                main.post(() -> {
                    installing = false;
                    showTerminal();
                    bindToService();
                    maybeStartSession();
                });
            } catch (Exception e) {
                Log.e(TAG, "install failed", e);
                main.post(() -> showError(getString(R.string.setup_failed) + ": " + e.getMessage()));
            }
        });
    }

    // ------------------------------------------------------------------- menu

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_copy) {
            copySelection();
            return true;
        } else if (id == R.id.action_paste) {
            pasteClipboard();
            return true;
        } else if (id == R.id.action_font_up) {
            changeFontSize(1);
            return true;
        } else if (id == R.id.action_font_down) {
            changeFontSize(-1);
            return true;
        } else if (id == R.id.action_restart) {
            restartSession();
            return true;
        } else if (id == R.id.action_reinstall) {
            confirmReinstall();
            return true;
        } else if (id == R.id.action_about) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.about_title)
                    .setMessage(R.string.about_message)
                    .setPositiveButton(R.string.ok, null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void copySelection() {
        webView.evaluateJavascript("window.psSelection()", value -> {
            String text = jsonString(value);
            if (text.isEmpty()) {
                return;
            }
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("glten", text));
            }
        });
    }

    private void pasteClipboard() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            return;
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text != null && session != null) {
            session.write(text.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private void changeFontSize(int delta) {
        int size = Math.max(MIN_FONT_SIZE, Math.min(MAX_FONT_SIZE, fontSize() + delta));
        prefs().edit().putInt(PREF_FONT_SIZE, size).apply();
        applyFontSize();
    }

    private int fontSize() {
        return prefs().getInt(PREF_FONT_SIZE, DEFAULT_FONT_SIZE);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void applyFontSize() {
        if (pageReady) {
            webView.evaluateJavascript("window.psSetFontSize(" + fontSize() + ")", null);
        }
    }

    private void restartSession() {
        if (service != null) {
            service.stopSession();
        }
        session = null;
        showTerminal();
        maybeStartSession();
    }

    private void confirmReinstall() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.reset_title)
                .setMessage(R.string.reset_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.reset_confirm, (dialog, which) -> {
                    reinstall();
                })
                .show();
    }

    private void reinstall() {
        installing = true;
        action.setEnabled(false);
        action.setText(R.string.setup_preparing);
        progress.setIndeterminate(true);
        status.setText(R.string.setup_preparing);
        if (service != null) {
            service.stopSession();
        }
        session = null;
        io.execute(() -> {
            environment.uninstall();
            main.post(this::showIntro);
        });
    }

    private static String jsonString(String value) {
        if (value == null || value.equals("null")) {
            return "";
        }
        try {
            return new JSONArray("[" + value + "]").getString(0);
        } catch (JSONException e) {
            return "";
        }
    }

    // ----------------------------------------------------------------- bridge

    /** Entry points called from the terminal page. */
    public class Bridge {

        @JavascriptInterface
        public void onReady(int terminalCols, int terminalRows) {
            main.post(() -> {
                cols = terminalCols;
                rows = terminalRows;
                pageReady = true;
                applyFontSize();
                maybeStartSession();
            });
        }

        @JavascriptInterface
        public void write(String base64) {
            Session current = session;
            if (current != null) {
                current.write(Base64.decode(base64, Base64.NO_WRAP));
            }
        }

        @JavascriptInterface
        public void resize(int terminalCols, int terminalRows) {
            cols = terminalCols;
            rows = terminalRows;
            Session current = session;
            if (current != null) {
                current.resize(terminalRows, terminalCols);
            }
        }

        @JavascriptInterface
        public void copy(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            main.post(() -> {
                ClipboardManager clipboard =
                        (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("glten", text));
                }
            });
        }
    }
}
