package io.github.forsigh.waze.extension.audioapps;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A small diagnostic log the panel's "Logs" row hands to the user. logcat is a ring that a busy phone
 * empties in minutes, so what the mod decides (radar route, alerts, errors) is also appended to a file
 * of its own, two files of {@value #MAX_BYTES} bytes at most. The report adds the build, the device
 * and this app's own logcat; positions never go in: decimals with four or more digits are masked.
 */
public final class DebugLog {
    private static final String TAG = "ForsighLog";
    private static final String FILE = "forsigh_debug.log";
    private static final int MAX_BYTES = 200 * 1024;
    /** The share sheet carries text through a binder call: stay well under its 1 MB limit. */
    private static final int SHARE_CHARS = 200 * 1024;
    private static final Pattern COORD = Pattern.compile("-?\\d{1,3}\\.\\d{4,}");
    private static final Object LOCK = new Object();
    private static File dir;

    private DebugLog() {
    }

    /** Where the files live; set once from any context (the application's). */
    public static void init(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            if (dir == null) dir = context.getApplicationContext().getFilesDir();
        }
    }

    /** One line, to logcat (info) and to the file. Never throws. */
    public static void log(String tag, String message) {
        Log.i(tag, message);
        File d = dir;
        if (d == null) return;
        try {
            String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date())
                    + " " + tag + ": " + message + "\n";
            synchronized (LOCK) {
                File f = new File(d, FILE);
                if (f.length() > MAX_BYTES) {
                    File old = new File(d, FILE + ".1");
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    //noinspection ResultOfMethodCallIgnored
                    f.renameTo(old);
                    f = new File(d, FILE);
                }
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {
            // A log must never be the thing that breaks a drive.
        }
    }

    /** The whole report: header, the mod's file, this app's recent logcat. Positions are masked. */
    public static String report(Context context, String header) {
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append("Forsigh Patches log\n");
        sb.append(header).append('\n');
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE).append(" (API ")
                .append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Generated: ").append(new Date()).append("\n\n");
        sb.append("=== Mod log ===\n");
        synchronized (LOCK) {
            File d = dir != null ? dir : context.getFilesDir();
            for (String name : new String[]{FILE + ".1", FILE}) {
                try {
                    File f = new File(d, name);
                    if (f.exists()) {
                        sb.append(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                    }
                } catch (Throwable t) {
                    sb.append("(unreadable ").append(name).append(": ").append(t).append(")\n");
                }
            }
        }
        sb.append("\n=== logcat (this app, last lines) ===\n");
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", "1500", "--pid",
                    String.valueOf(android.os.Process.myPid())).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
        } catch (Throwable t) {
            sb.append("(logcat unavailable: ").append(t).append(")\n");
        }
        return COORD.matcher(sb).replaceAll("<pos>");
    }

    /** Opens the share sheet with the report as text (its tail when it is long). */
    public static void share(Context context, String report) {
        String text = report.length() > SHARE_CHARS ? report.substring(report.length() - SHARE_CHARS) : report;
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Forsigh Patches log");
        send.putExtra(Intent.EXTRA_TEXT, text);
        Intent chooser = Intent.createChooser(send, "Share the log");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(chooser);
    }

    /** Saves the report as a text file in Downloads; returns its name, or null when that failed. */
    public static String saveToDownloads(Context context, String report) {
        String name = "forsigh-log-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download");
            Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            try (OutputStream out = context.getContentResolver().openOutputStream(uri)) {
                if (out == null) return null;
                out.write(report.getBytes(StandardCharsets.UTF_8));
            }
            return name;
        } catch (Throwable t) {
            Log.w(TAG, "save failed: " + t);
            return null;
        }
    }
}
