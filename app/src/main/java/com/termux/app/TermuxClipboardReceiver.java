package com.termux.app;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import com.termux.app.debian.DebianProotConstants;
import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Broadcast receiver that gives the Debian proot distribution access to the Android clipboard.
 *
 * The guest tools ({@code termux-clipboard-set}/{@code termux-copy} and
 * {@code termux-clipboard-get}/{@code termux-paste}) broadcast to this receiver since a proot
 * guest cannot access the system clipboard service directly:
 *
 * - {@link DebianProotConstants#CLIPBOARD_SET_ACTION} sets the clipboard to the "text" extra,
 * - {@link DebianProotConstants#CLIPBOARD_GET_ACTION} writes the current clipboard content to
 *   the shared cache file that the guest tool then prints.
 */
public class TermuxClipboardReceiver extends BroadcastReceiver {

    private static final String LOG_TAG = "TermuxClipboardReceiver";

    public static final String EXTRA_TEXT = "text";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (action == null) return;

        ClipboardManager clipboardManager =
            (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboardManager == null) {
            Logger.logError(LOG_TAG, "Clipboard service unavailable");
            return;
        }

        switch (action) {
            case DebianProotConstants.CLIPBOARD_SET_ACTION:
                handleSetClipboard(context, clipboardManager, intent);
                break;

            case DebianProotConstants.CLIPBOARD_GET_ACTION:
                handleGetClipboard(context, clipboardManager);
                break;

            default:
                Logger.logError(LOG_TAG, "Unknown action \"" + action + "\"");
                break;
        }
    }

    private void handleSetClipboard(Context context, ClipboardManager clipboardManager, Intent intent) {
        String text = intent.getStringExtra(EXTRA_TEXT);
        if (text == null) text = "";
        clipboardManager.setPrimaryClip(ClipData.newPlainText(null, text));
        Logger.logDebug(LOG_TAG, "Clipboard updated from the Debian proot distribution (" + text.length() + " chars)");
        Toast.makeText(context, "Clipboard updated", Toast.LENGTH_SHORT).show();
    }

    private void handleGetClipboard(Context context, ClipboardManager clipboardManager) {
        StringBuilder builder = new StringBuilder();
        if (clipboardManager.hasPrimaryClip() && clipboardManager.getPrimaryClip() != null) {
            for (int i = 0; i < clipboardManager.getPrimaryClip().getItemCount(); i++) {
                ClipData.Item item = clipboardManager.getPrimaryClip().getItemAt(i);
                CharSequence text = item.coerceToText(context);
                if (text != null) {
                    if (builder.length() > 0) builder.append('\n');
                    builder.append(text);
                }
            }
        }

        File cacheFile = new File(DebianProotConstants.DEBIAN_CACHE_DIR_PATH, "clipboard.txt");
        try {
            File parent = cacheFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                throw new IOException("Failed to create " + parent.getAbsolutePath());
            try (FileOutputStream output = new FileOutputStream(cacheFile)) {
                output.write(builder.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            Logger.logErrorExtended(LOG_TAG, "Failed to write clipboard cache file: " + e.getMessage());
        }
    }
}
