package com.jpitsg.sysman;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Save and Share for pictures kept by Notification History and the Notification Backup
 * history, used by the history cards and by {@link ImageViewerActivity}.
 */
final class NotificationImages {
    private NotificationImages() {
    }

    /** The system share sheet for {@code file}, read through {@link NotificationImageProvider}. */
    static Intent shareChooser(Context context, File file) {
        Uri uri = NotificationImageProvider.uriFor(file.getName());
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType(NotificationImageProvider.mimeOf(file));
        share.putExtra(Intent.EXTRA_STREAM, uri);
        // ClipData (with the read grant) lets the system share sheet render the
        // image preview; without it some OEM sheets show a placeholder "?".
        share.setClipData(ClipData.newUri(context.getContentResolver(), "Notification image", uri));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(share, "Share image");
    }

    /**
     * Asks the system file picker where to save {@code file}: the user picks any folder
     * (Downloads, Pictures, a cloud drive) and can rename it there.
     */
    static Intent saveRequest(File file, String suggestedName) {
        String mime = NotificationImageProvider.mimeOf(file);
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*".equals(mime) ? "image/jpeg" : mime);
        intent.putExtra(Intent.EXTRA_TITLE, withExtension(suggestedName, mime));
        return intent;
    }

    /** Copies {@code file} to the document the picker returned. */
    static void copy(Context context, File file, Uri target) throws Exception {
        try (InputStream input = new FileInputStream(file);
             OutputStream output = context.getContentResolver().openOutputStream(target, "w")) {
            if (output == null) {
                throw new IllegalStateException("Output stream unavailable");
            }
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            output.flush();
        }
    }

    /** The suggested name with the extension the picture's real format calls for. */
    static String withExtension(String name, String mime) {
        String extension;
        if ("image/png".equals(mime)) {
            extension = ".png";
        } else if ("image/gif".equals(mime)) {
            extension = ".gif";
        } else if ("image/webp".equals(mime)) {
            extension = ".webp";
        } else {
            extension = ".jpg";
        }
        String base = name == null || name.isEmpty() ? "system-manager-image" : name;
        int dot = base.lastIndexOf('.');
        if (dot > 0 && base.length() - dot <= 5) {
            base = base.substring(0, dot);
        }
        return base + extension;
    }
}
