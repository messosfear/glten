package dev.glten;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hosts the shell session so it survives the activity (screen off, app
 * backgrounded, rotation) and keeps the process out of the background kill
 * list while apt is working.
 */
public class TerminalService extends Service {

    static final String ACTION_RESTART = "dev.glten.action.RESTART";
    private static final String TAG = "glten";
    private static final String CHANNEL_ID = "session";
    private static final int NOTIFICATION_ID = 1;

    class LocalBinder extends Binder {
        TerminalService service() {
            return TerminalService.this;
        }
    }

    private final LocalBinder binder = new LocalBinder();
    private Environment environment;
    private Session session;

    @Override
    public void onCreate() {
        super.onCreate();
        environment = new Environment(this);
        createChannel();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, buildNotification());
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            stopSession();
        }
        return START_STICKY;
    }

    Session session() {
        return session != null && session.isAlive() ? session : null;
    }

    /** Starts the Linux session if there is not one already. */
    synchronized Session ensureSession(int rows, int cols) throws IOException {
        Session existing = session();
        if (existing != null) {
            existing.resize(rows, cols);
            return existing;
        }
        if (!environment.isInstalled()) {
            throw new IOException("environment is not installed");
        }

        File ptyExec = new File(getApplicationInfo().nativeLibraryDir, "libptyexec.so");
        if (!ptyExec.isFile()) {
            throw new IOException("missing " + ptyExec);
        }

        List<String> command = ProotLauncher.command(
                environment.proot(), environment.rootfs(), environment.shmDir());

        Map<String, String> env = new HashMap<>();
        env.put("LD_LIBRARY_PATH", environment.libDir().getAbsolutePath());
        env.put("PROOT_TMP_DIR", environment.tmpDir().getAbsolutePath());
        // Some Android kernels reject PRoot's seccomp accelerator; the ptrace
        // path always works, just a little slower.
        env.put("PROOT_NO_SECCOMP", "1");
        env.put("HOME", environment.root().getAbsolutePath());
        env.put("TMPDIR", environment.tmpDir().getAbsolutePath());

        Log.i(TAG, "starting session: " + command);
        session = Session.start(ptyExec.getAbsolutePath(), rows, cols, command, env,
                environment.root());
        return session;
    }

    void stopSession() {
        if (session != null) {
            session.close();
            session = null;
        }
    }

    @Override
    public void onDestroy() {
        stopSession();
        super.onDestroy();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notif_channel_desc));
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_terminal)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(contentIntent)
                .build();
    }
}
