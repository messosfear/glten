package dev.glten;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One shell session: a {@code ptyexec} child that owns a pseudo terminal, plus
 * the control socket used to resize it.
 *
 * <p>Output is kept in a bounded ring buffer so a re-created activity can
 * repaint the screen after the WebView reloads.
 */
final class Session implements Closeable {

    interface Listener {
        void onOutput(byte[] data, int offset, int length);

        void onExited(int exitCode);
    }

    private static final String TAG = "glten";
    private static final int SCROLLBACK_LIMIT = 256 * 1024;
    private static final long CONTROL_CONNECT_TIMEOUT_MS = 3000;

    private final Process process;
    private final OutputStream stdin;
    private final LocalSocket control;
    private final OutputStream controlOut;
    private final Object writeLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream scrollback = new ByteArrayOutputStream();

    static Session start(String ptyExec, int rows, int cols, List<String> command,
                         Map<String, String> environment, File workingDir) throws IOException {
        String controlName = "glten-" + android.os.Process.myPid() + "-"
                + Long.toHexString(System.nanoTime());

        List<String> argv = new ArrayList<>(command.size() + 4);
        argv.add(ptyExec);
        argv.add(Integer.toString(rows));
        argv.add(Integer.toString(cols));
        argv.add(controlName);
        argv.addAll(command);

        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workingDir);
        builder.redirectErrorStream(true);
        // Keep the inherited Android environment (ANDROID_ROOT, TZ, ...) and
        // layer the PRoot specific settings on top.
        builder.environment().putAll(environment);

        Process process = builder.start();
        LocalSocket control = connect(controlName);
        OutputStream controlOut = null;
        if (control != null) {
            try {
                controlOut = control.getOutputStream();
            } catch (IOException e) {
                closeQuietly(control);
                control = null;
            }
        }
        return new Session(process, control, controlOut);
    }

    private Session(Process process, LocalSocket control, OutputStream controlOut) {
        this.process = process;
        this.stdin = process.getOutputStream();
        this.control = control;
        this.controlOut = controlOut;
        startReader();
    }

    void addListener(Listener listener) {
        listeners.add(listener);
    }

    void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** Everything written so far, trimmed to the newest {@link #SCROLLBACK_LIMIT} bytes. */
    byte[] scrollback() {
        synchronized (scrollback) {
            return scrollback.toByteArray();
        }
    }

    void write(byte[] data) {
        synchronized (writeLock) {
            try {
                stdin.write(data);
                stdin.flush();
            } catch (IOException e) {
                Log.w(TAG, "write failed", e);
            }
        }
    }

    void resize(int rows, int cols) {
        if (controlOut == null || rows <= 0 || cols <= 0) {
            return;
        }
        synchronized (writeLock) {
            try {
                controlOut.write(("resize " + rows + " " + cols + "\n")
                        .getBytes(StandardCharsets.US_ASCII));
                controlOut.flush();
            } catch (IOException e) {
                Log.w(TAG, "resize failed", e);
            }
        }
    }

    boolean isAlive() {
        return !closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (writeLock) {
            if (controlOut != null) {
                try {
                    controlOut.write("kill\n".getBytes(StandardCharsets.US_ASCII));
                    controlOut.flush();
                } catch (IOException ignored) {
                }
            }
        }
        process.destroy();
        closeQuietly(control);
        try {
            stdin.close();
        } catch (IOException ignored) {
        }
    }

    private void startReader() {
        Thread reader = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try (InputStream in = process.getInputStream()) {
                int read;
                while ((read = in.read(buffer)) > 0) {
                    byte[] chunk = Arrays.copyOf(buffer, read);
                    appendScrollback(chunk);
                    for (Listener listener : listeners) {
                        listener.onOutput(chunk, 0, read);
                    }
                }
            } catch (IOException e) {
                Log.d(TAG, "session stream closed: " + e.getMessage());
            } finally {
                int exitCode = -1;
                try {
                    exitCode = process.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                closed.set(true);
                for (Listener listener : listeners) {
                    listener.onExited(exitCode);
                }
            }
        }, "glten-session");
        reader.setDaemon(true);
        reader.start();
    }

    private void appendScrollback(byte[] chunk) {
        synchronized (scrollback) {
            if (scrollback.size() + chunk.length > SCROLLBACK_LIMIT) {
                byte[] existing = scrollback.toByteArray();
                int keep = Math.max(0, SCROLLBACK_LIMIT - chunk.length);
                int from = Math.max(0, existing.length - keep);
                scrollback.reset();
                scrollback.write(existing, from, existing.length - from);
            }
            scrollback.write(chunk, 0, chunk.length);
        }
    }

    private static LocalSocket connect(String name) {
        long deadline = System.currentTimeMillis() + CONTROL_CONNECT_TIMEOUT_MS;
        LocalSocketAddress address = new LocalSocketAddress(name,
                LocalSocketAddress.Namespace.ABSTRACT);
        while (System.currentTimeMillis() < deadline) {
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(address);
                return socket;
            } catch (IOException e) {
                closeQuietly(socket);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        // Not fatal: the session still runs, it just cannot follow window size changes.
        Log.w(TAG, "control socket " + name + " unavailable");
        return null;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
            }
        }
    }
}
