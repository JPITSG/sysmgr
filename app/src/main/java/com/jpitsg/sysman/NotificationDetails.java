package com.jpitsg.sysman;

import android.app.Notification;
import android.app.Person;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.StatusBarNotification;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What a notification showed the user, kept for the Notification Backup history.
 * The backup record flattens everything into one title and one text line; this keeps
 * the parts a person reads: the collapsed title and text, the expanded title and body
 * with its line breaks, who sent each message of a conversation, the header's sub text
 * and the attached picture. None of it is sent to the server.
 */
final class NotificationDetails {
    private static final int MAX_TITLE_CHARS = 1000;
    private static final int MAX_TEXT_CHARS = 4000;
    private static final int MAX_SUB_TEXT_CHARS = 300;
    /** Longest edge a picture is decoded at; the history shows it card-wide, never larger. */
    static final int MAX_PICTURE_EDGE = 1280;

    /** Collapsed title, as the notification showed it. */
    final String title;
    /** Collapsed text. */
    final String text;
    /** Expanded title, only when it differs from {@link #title}. */
    final String bigTitle;
    /** Expanded content, one line per row, only when it says more than {@link #text}. */
    final String body;
    /** The header's sub text: an account, a count, a channel. */
    final String subText;
    /** Where the attached picture is, or null; {@link Picture#load} reads it. */
    final Picture picture;

    private NotificationDetails(String title, String text, String bigTitle, String body, String subText,
                                Picture picture) {
        this.title = title;
        this.text = text;
        this.bigTitle = bigTitle;
        this.body = body;
        this.subText = subText;
        this.picture = picture;
    }

    /**
     * Reads the user-visible content of a notification. {@code fallback} is what the
     * backup record carries; it is used when the notification's own fields are empty
     * (a custom layout with only ticker text, say), so an entry never shows less than
     * the server received.
     */
    static NotificationDetails extract(StatusBarNotification sbn, NotificationPayload fallback) {
        Notification notification = sbn == null ? null : sbn.getNotification();
        Bundle extras = notification == null ? null : notification.extras;
        if (extras == null) {
            return fromFallback(fallback);
        }

        String title = line(charSequence(extras, Notification.EXTRA_TITLE));
        String bigTitle = line(charSequence(extras, Notification.EXTRA_TITLE_BIG));
        String conversation = line(charSequence(extras, Notification.EXTRA_CONVERSATION_TITLE));
        String text = line(charSequence(extras, Notification.EXTRA_TEXT));
        String subText = line(charSequence(extras, Notification.EXTRA_SUB_TEXT));
        String summary = line(charSequence(extras, Notification.EXTRA_SUMMARY_TEXT));

        if (title.isEmpty()) {
            title = !bigTitle.isEmpty() ? bigTitle : conversation;
        }

        List<String> lines = messageLines(extras);
        if (lines.isEmpty()) {
            CharSequence[] textLines = charSequenceArray(extras, Notification.EXTRA_TEXT_LINES);
            if (textLines != null) {
                for (CharSequence value : textLines) {
                    addLine(lines, line(value));
                }
            }
        }
        if (lines.isEmpty()) {
            addLine(lines, paragraph(charSequence(extras, Notification.EXTRA_BIG_TEXT)));
        }
        if (lines.isEmpty()) {
            // Without a big text, the expanded notification shows its text with the line
            // breaks the collapsed line runs together.
            String full = paragraph(charSequence(extras, Notification.EXTRA_TEXT));
            if (full.indexOf('\n') >= 0) {
                lines.add(full);
            }
        }
        if (!summary.isEmpty() && !summary.equals(subText) && !summary.equals(text) && !lines.contains(summary)) {
            if (lines.isEmpty()) {
                addLine(lines, text);
            }
            lines.add(summary);
        }

        String body = join(lines);
        if (body.equals(text)) {
            body = "";
        }
        if (bigTitle.equals(title)) {
            bigTitle = "";
        }
        Picture picture = Picture.of(extras);
        if (title.isEmpty() && text.isEmpty() && body.isEmpty()) {
            NotificationDetails plain = fromFallback(fallback);
            return new NotificationDetails(plain.title, plain.text, "", "", "", picture);
        }
        return new NotificationDetails(
                clamp(title, MAX_TITLE_CHARS),
                clamp(text, MAX_TEXT_CHARS),
                clamp(bigTitle, MAX_TITLE_CHARS),
                clamp(body, MAX_TEXT_CHARS),
                clamp(subText, MAX_SUB_TEXT_CHARS),
                picture);
    }

    private static NotificationDetails fromFallback(NotificationPayload fallback) {
        String title = fallback == null ? "" : clamp(fallback.title, MAX_TITLE_CHARS);
        String text = fallback == null ? "" : clamp(fallback.text, MAX_TEXT_CHARS);
        return new NotificationDetails(title, text, "", "", "", null);
    }

    /**
     * The picture attached to a notification: a big picture, or failing that the
     * newest image in a conversation. {@link #of} only notes where it is;
     * {@link #load} reads it, possibly from another app's content provider, so it
     * runs off the main thread. Best effort: an image the app has not shared with
     * notification listeners is simply skipped.
     */
    static final class Picture {
        private final Bitmap bitmap;
        private final Icon icon;
        private final Uri uri;

        private Picture(Bitmap bitmap, Icon icon, Uri uri) {
            this.bitmap = bitmap;
            this.icon = icon;
            this.uri = uri;
        }

        static Picture of(Bundle extras) {
            Bitmap bitmap = parcelable(extras, Notification.EXTRA_PICTURE, Bitmap.class);
            Icon icon = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? parcelable(extras, Notification.EXTRA_PICTURE_ICON, Icon.class) : null;
            Uri uri = newestMessageImage(extras);
            if (!usable(bitmap) && icon == null && uri == null) {
                return null;
            }
            return new Picture(usable(bitmap) ? bitmap : null, icon, uri);
        }

        Bitmap load(Context context) {
            if (bitmap != null && usable(bitmap)) {
                return bitmap;
            }
            Bitmap fromIcon = iconBitmap(context, icon);
            if (fromIcon != null) {
                return fromIcon;
            }
            return uri == null ? null : decodeUri(context, uri);
        }
    }

    // ------------------------------------------------------------
    //  Conversations
    // ------------------------------------------------------------

    private static final class Message {
        final String sender;
        final String text;
        final Uri imageUri;

        Message(String sender, String text, Uri imageUri) {
            this.sender = sender;
            this.text = text;
            this.imageUri = imageUri;
        }
    }

    /**
     * One row per message, oldest first, the way the expanded notification lists them.
     * Rows carry the sender's name whenever more than one person is talking.
     */
    private static List<String> messageLines(Bundle extras) {
        List<String> lines = new ArrayList<>();
        List<Message> messages = new ArrayList<>();
        messages.addAll(messages(extras, Notification.EXTRA_HISTORIC_MESSAGES));
        messages.addAll(messages(extras, Notification.EXTRA_MESSAGES));
        if (messages.isEmpty()) {
            return lines;
        }
        String self = selfName(extras);
        Set<String> senders = new HashSet<>();
        for (Message message : messages) {
            senders.add(message.sender.isEmpty() ? self : message.sender);
        }
        boolean named = senders.size() > 1 || booleanExtra(extras, Notification.EXTRA_IS_GROUP_CONVERSATION);
        for (Message message : messages) {
            String text = message.text;
            if (text.isEmpty()) {
                continue;
            }
            String sender = message.sender.isEmpty() ? self : message.sender;
            addLine(lines, named ? sender + ": " + text : text);
        }
        return lines;
    }

    private static Uri newestMessageImage(Bundle extras) {
        List<Message> messages = messages(extras, Notification.EXTRA_MESSAGES);
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).imageUri != null) {
                return messages.get(i).imageUri;
            }
        }
        return null;
    }

    private static List<Message> messages(Bundle extras, String key) {
        List<Message> result = new ArrayList<>();
        Parcelable[] bundles;
        try {
            bundles = extras.getParcelableArray(key);
        } catch (RuntimeException e) {
            return result;
        }
        if (bundles == null || bundles.length == 0) {
            return result;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                for (Notification.MessagingStyle.Message message
                        : Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles)) {
                    Person person = message.getSenderPerson();
                    result.add(new Message(
                            person == null ? "" : line(person.getName()),
                            line(message.getText()),
                            imageUri(message.getDataMimeType(), message.getDataUri())));
                }
                return result;
            } catch (RuntimeException ignored) {
                result.clear();
                // Fall through to reading the bundles by key, as older releases store them.
            }
        }
        for (Parcelable parcelable : bundles) {
            if (!(parcelable instanceof Bundle)) {
                continue;
            }
            Bundle bundle = (Bundle) parcelable;
            String sender = line(charSequence(bundle, "sender"));
            if (sender.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Person person = parcelable(bundle, "sender_person", Person.class);
                sender = person == null ? "" : line(person.getName());
            }
            String mime = null;
            try {
                mime = bundle.getString("type");
            } catch (RuntimeException ignored) {
                // Leave it without an image.
            }
            result.add(new Message(sender, line(charSequence(bundle, "text")),
                    imageUri(mime, parcelable(bundle, "uri", Uri.class))));
        }
        return result;
    }

    private static Uri imageUri(String mimeType, Uri uri) {
        return uri != null && mimeType != null && mimeType.startsWith("image/") ? uri : null;
    }

    /** Messages without a sender are the phone owner's own; the notification calls them by this name. */
    @SuppressWarnings("deprecation")
    private static String selfName(Bundle extras) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Person user = parcelable(extras, Notification.EXTRA_MESSAGING_PERSON, Person.class);
            String name = user == null ? "" : line(user.getName());
            if (!name.isEmpty()) {
                return name;
            }
        }
        String legacy = line(charSequence(extras, Notification.EXTRA_SELF_DISPLAY_NAME));
        return legacy.isEmpty() ? "You" : legacy;
    }

    // ------------------------------------------------------------
    //  Pictures
    // ------------------------------------------------------------

    private static Bitmap iconBitmap(Context context, Icon icon) {
        if (icon == null) {
            return null;
        }
        Drawable drawable;
        try {
            drawable = icon.loadDrawable(context);
        } catch (RuntimeException e) {
            return null;
        }
        if (drawable == null) {
            return null;
        }
        if (drawable instanceof BitmapDrawable) {
            Bitmap bitmap = ((BitmapDrawable) drawable).getBitmap();
            return usable(bitmap) ? bitmap : null;
        }
        int width = drawable.getIntrinsicWidth();
        int height = drawable.getIntrinsicHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        float scale = Math.min(1f, MAX_PICTURE_EDGE / (float) Math.max(width, height));
        int outWidth = Math.max(1, Math.round(width * scale));
        int outHeight = Math.max(1, Math.round(height * scale));
        try {
            Bitmap bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, outWidth, outHeight);
            drawable.draw(canvas);
            return bitmap;
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    private static Bitmap decodeUri(Context context, Uri uri) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                return null;
            }
            BitmapFactory.decodeStream(in, null, bounds);
        } catch (Exception e) {
            return null;
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (options.inSampleSize * 2) >= MAX_PICTURE_EDGE) {
            options.inSampleSize *= 2;
        }
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                return null;
            }
            Bitmap bitmap = BitmapFactory.decodeStream(in, null, options);
            return usable(bitmap) ? bitmap : null;
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    private static boolean usable(Bitmap bitmap) {
        return bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() > 0 && bitmap.getHeight() > 0;
    }

    // ------------------------------------------------------------
    //  Extras
    // ------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private static <T> T parcelable(Bundle bundle, String key, Class<T> type) {
        try {
            Object value = bundle.getParcelable(key);
            return type.isInstance(value) ? type.cast(value) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static CharSequence charSequence(Bundle bundle, String key) {
        try {
            return bundle.getCharSequence(key);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static CharSequence[] charSequenceArray(Bundle bundle, String key) {
        try {
            return bundle.getCharSequenceArray(key);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean booleanExtra(Bundle bundle, String key) {
        try {
            return bundle.getBoolean(key, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------
    //  Text
    // ------------------------------------------------------------

    /** One line of text: breaks become spaces, runs of space collapse. */
    private static String line(CharSequence value) {
        if (value == null) {
            return "";
        }
        return value.toString().replaceAll("[\\s\\u00A0]+", " ").trim();
    }

    /** Text that keeps its line breaks, without trailing space or more than one blank line in a row. */
    private static String paragraph(CharSequence value) {
        if (value == null) {
            return "";
        }
        String text = value.toString().replace("\r\n", "\n").replace('\r', '\n');
        text = text.replaceAll("[ \\t\\u00A0]+\\n", "\n").replaceAll("\\n{3,}", "\n\n");
        return text.trim();
    }

    private static void addLine(List<String> lines, String value) {
        if (value != null && !value.isEmpty()) {
            lines.add(value);
        }
    }

    private static String join(List<String> lines) {
        StringBuilder builder = new StringBuilder();
        for (String value : lines) {
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append(value);
        }
        return builder.toString();
    }

    private static String clamp(String value, int max) {
        String text = value == null ? "" : value;
        return text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
