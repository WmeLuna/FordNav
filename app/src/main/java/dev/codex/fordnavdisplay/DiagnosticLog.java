package dev.codex.fordnavdisplay;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Local, bounded diagnostics for navigation notifications and AVRCP session changes. */
final class DiagnosticLog {
    private static final String TAG = "FordNavDisplay";
    private static final String FILE_NAME = "ford-nav-diagnostics.log";
    private static final long MAX_BYTES = 512 * 1024;
    private static final long KEEP_BYTES = 256 * 1024;
    private static final Object LOCK = new Object();
    private static boolean uncaughtHandlerInstalled;

    private DiagnosticLog() { }

    static void info(Context context, String event, String detail) {
        write(context, "INFO", event, detail, null);
    }

    static void installUncaughtHandler(Context context) {
        synchronized (LOCK) {
            if (uncaughtHandlerInstalled) return;
            uncaughtHandlerInstalled = true;
            final Context app = context.getApplicationContext();
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                write(app, "ERROR", "uncaught_exception thread=" + thread.getName(),
                        error.getClass().getName() + ": " + error.getMessage(), error);
                if (previous != null) previous.uncaughtException(thread, error);
            });
        }
    }

    static void error(Context context, String event, Throwable error) {
        String detail = error == null ? "unknown error" : error.getClass().getSimpleName() + ": " + error.getMessage();
        write(context, "ERROR", event, detail, error);
    }

    static String read(Context context) {
        synchronized (LOCK) {
            try {
                File file = new File(context.getFilesDir(), FILE_NAME);
                if (!file.exists()) return "No diagnostic events recorded yet.";
                byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (Exception e) {
                Log.e(TAG, "Unable to read local diagnostics", e);
                return "Unable to read diagnostics: " + e.getMessage();
            }
        }
    }

    private static void write(Context context, String level, String event, String detail, Throwable error) {
        String timestamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(new Date());
        String line = timestamp + " " + level + " " + safe(event) + " | " + safe(detail) + "\n";
        synchronized (LOCK) {
            try {
                File file = new File(context.getFilesDir(), FILE_NAME);
                if (file.exists() && file.length() + line.length() > MAX_BYTES) {
                    byte[] old = java.nio.file.Files.readAllBytes(file.toPath());
                    int start = (int) Math.max(0, old.length - KEEP_BYTES);
                    int newline = start;
                    while (newline < old.length && old[newline] != '\n') newline++;
                    try (FileOutputStream out = new FileOutputStream(file, false)) {
                        if (newline < old.length) out.write(old, newline + 1, old.length - newline - 1);
                    }
                }
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                Log.e(TAG, "Unable to write local diagnostics", e);
            }
        }
        if (error != null) Log.e(TAG, event + ": " + detail, error);
        else if ("ERROR".equals(level)) Log.e(TAG, event + ": " + detail);
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ').trim();
    }
}
