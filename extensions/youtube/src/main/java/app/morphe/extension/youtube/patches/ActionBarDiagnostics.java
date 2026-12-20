/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.extension.youtube.patches;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.innertube.FeedCardLayoutOuterClass.Element;
import app.morphe.extension.youtube.innertube.FeedCardLayoutOuterClass.ElementModel;
import app.morphe.extension.youtube.patches.utils.FeedVideoCardsPatch;

/**
 * Temporary: records what the element hook and the Litho filter see of the action bar of the player,
 * to find why the action bar is not changed by the element hook on some accounts.
 * Shown from the menu of the Save button of the player.
 */
public final class ActionBarDiagnostics {

    private static final String[] MARKERS = {
            "video_action_bar",
            "id.video.add_to",
            "yt_outline_flag",
            "yt_outline_experimental_flag",
            "dollar_sign_heart",
            "id.elements.button",
    };
    private static final int MAX_ELEMENTS = 10;
    private static final int MAX_FILTER_ENTRIES = 30;
    private static final int ELEMENT_TEXT_LENGTH = 220;
    private static final int PATH_LENGTH = 260;

    private static final int MAX_DUMP_DEPTH = 7;
    private static final int MAX_DUMP_LINES = 160;
    private static final int STRING_SNIPPET_LENGTH = 48;
    /** The structure of the last action bar element, field numbers and sizes. */
    @Nullable
    private static volatile String actionBarDump;

    private static final AtomicInteger elementCount = new AtomicInteger();
    private static final List<String> elements = new ArrayList<>();
    private static final Set<String> filterEntries = new LinkedHashSet<>();

    private ActionBarDiagnostics() {
    }

    /**
     * Called for every element of the element hook.
     */
    static void onElement(byte[] bytes) {
        elementCount.incrementAndGet();
        try {
            String text = FeedVideoCardsPatch.getElementText(bytes);
            StringBuilder found = new StringBuilder();
            for (String marker : MARKERS) {
                if (text.contains(marker)) {
                    found.append(marker).append(' ');
                }
            }
            if (found.length() == 0) {
                return;
            }
            String model;
            try {
                ElementModel elementModel = Element.parseFrom(bytes).getType().getComponentType().getModel();
                model = "actionBarModel=" + elementModel.hasVideoActionBarModel()
                        + " lockupActionBar=" + elementModel.getLockupModel().getViewModel().hasVideoActionBarViewModel();
                if (elementModel.hasVideoActionBarModel()) {
                    var data = elementModel.getVideoActionBarModel().getVideoActionBarData();
                    StringBuilder dump = new StringBuilder();
                    dump.append("declared actions: ").append(data.getActionsCount()).append('\n');
                    for (var action : data.getActionsList()) {
                        var content = action.getContent();
                        dump.append("  button=").append(content.hasButton())
                                .append(" save=").append(content.hasSaveButton())
                                .append(" like=").append(content.hasLikeDislikeButtons() || content.hasLikeButton())
                                .append(" download=").append(content.hasDownloadButton())
                                .append(" overflow=").append(content.hasOverflow()).append('\n');
                    }
                    dump.append("videoActionBarModel fields:\n");
                    int[] lines = {0};
                    dumpMessage(elementModel.getVideoActionBarModel().toByteString(), 1, dump, lines);
                    actionBarDump = dump.toString();
                }
            } catch (Exception ex) {
                model = "parse failed: " + ex.getClass().getSimpleName();
            }
            String entry = "#" + elementCount.get() + " len=" + bytes.length + " [" + found.toString().trim() + "] "
                    + model + "\n  " + printable(text, ELEMENT_TEXT_LENGTH);
            synchronized (elements) {
                if (elements.size() >= MAX_ELEMENTS) {
                    elements.remove(0);
                }
                elements.add(entry);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "ActionBarDiagnostics onElement failure", ex);
        }
    }

    /**
     * Called by the Litho filter of the action bar buttons for each component of the action bar.
     */
    public static void onFilter(@Nullable String identifier, @Nullable String accessibility,
                                @Nullable CharSequence path, boolean filtered) {
        try {
            String entry = (filtered ? "HIDDEN " : "") + "acc=" + accessibility + " id=" + identifier
                    + "\n  path=" + printable(String.valueOf(path), PATH_LENGTH);
            synchronized (filterEntries) {
                if (filterEntries.size() < MAX_FILTER_ENTRIES) {
                    filterEntries.add(entry);
                }
            }
        } catch (Exception ex) {
            Logger.printException(() -> "ActionBarDiagnostics onFilter failure", ex);
        }
    }

    /**
     * Writes the field numbers, wire types and sizes of a message, and the fields in its fields
     * that are messages too, with a part of the fields that are text.
     */
    private static void dumpMessage(ByteString bytes, int depth, StringBuilder out, int[] lines) {
        try {
            CodedInputStream input = bytes.newCodedInput();
            while (!input.isAtEnd() && lines[0] < MAX_DUMP_LINES) {
                final int tag = input.readTag();
                if (tag == 0) {
                    break;
                }
                final int number = WireFormat.getTagFieldNumber(tag);
                final int wireType = WireFormat.getTagWireType(tag);
                String indent = new String(new char[depth * 2]).replace('\0', ' ');
                switch (wireType) {
                    case WireFormat.WIRETYPE_VARINT -> {
                        out.append(indent).append(number).append(": varint ").append(input.readInt64()).append('\n');
                        lines[0]++;
                    }
                    case WireFormat.WIRETYPE_FIXED64 -> {
                        input.readFixed64();
                        out.append(indent).append(number).append(": fixed64\n");
                        lines[0]++;
                    }
                    case WireFormat.WIRETYPE_FIXED32 -> {
                        input.readFixed32();
                        out.append(indent).append(number).append(": fixed32\n");
                        lines[0]++;
                    }
                    case WireFormat.WIRETYPE_LENGTH_DELIMITED -> {
                        ByteString field = input.readBytes();
                        String text = field.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
                        boolean isText = isPrintable(text);
                        out.append(indent).append(number).append(": len=").append(field.size());
                        if (isText) {
                            out.append(" \"").append(text, 0, Math.min(text.length(), STRING_SNIPPET_LENGTH)).append('"');
                        }
                        out.append('\n');
                        lines[0]++;
                        if (!isText && depth < MAX_DUMP_DEPTH && isMessage(field)) {
                            dumpMessage(field, depth + 1, out, lines);
                        }
                    }
                    default -> {
                        out.append(indent).append(number).append(": wire type ").append(wireType).append('\n');
                        return;
                    }
                }
            }
        } catch (Exception ex) {
            out.append("  dump failed: ").append(ex.getClass().getSimpleName()).append('\n');
        }
    }

    private static boolean isPrintable(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0, length = text.length(); i < length; i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return If the bytes read as a whole message, which most text and other bytes do not.
     */
    private static boolean isMessage(ByteString bytes) {
        try {
            CodedInputStream input = bytes.newCodedInput();
            while (!input.isAtEnd()) {
                final int tag = input.readTag();
                if (tag == 0 || WireFormat.getTagFieldNumber(tag) == 0 || !input.skipField(tag)) {
                    return false;
                }
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private static String printable(String text, int maxLength) {
        StringBuilder builder = new StringBuilder();
        boolean lastDot = false;
        for (int i = 0, length = text.length(); i < length && builder.length() < maxLength; i++) {
            char c = text.charAt(i);
            if (c >= 0x20 && c < 0x7F) {
                builder.append(c);
                lastDot = false;
            } else if (!lastDot) {
                builder.append('.');
                lastDot = true;
            }
        }
        return builder.toString();
    }

    static String getReport() {
        StringBuilder report = new StringBuilder();
        report.append("Elements hooked: ").append(elementCount.get()).append('\n');
        report.append("\n== Element hook, elements with markers ==\n");
        synchronized (elements) {
            if (elements.isEmpty()) {
                report.append("(none)\n");
            }
            for (String entry : elements) {
                report.append(entry).append('\n');
            }
        }
        report.append("\n== Action bar structure ==\n");
        String dump = actionBarDump;
        report.append(dump == null ? "(none)\n" : dump);
        report.append("\n== Litho filter, action bar components ==\n");
        synchronized (filterEntries) {
            if (filterEntries.isEmpty()) {
                report.append("(none)\n");
            }
            for (String entry : filterEntries) {
                report.append(entry).append('\n');
            }
            // The next video gets new entries.
            filterEntries.clear();
        }
        return report.toString();
    }

    static void show(Activity activity) {
        final String report = getReport();
        TextView text = new TextView(activity);
        text.setText(report);
        text.setTextIsSelectable(true);
        text.setTextSize(11);
        final int padding = Math.round(16 * activity.getResources().getDisplayMetrics().density);
        text.setPadding(padding, padding, padding, padding);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(text);
        new AlertDialog.Builder(activity)
                .setTitle("Action bar diagnostics")
                .setView(scroll)
                .setPositiveButton("Copy", (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    clipboard.setPrimaryClip(ClipData.newPlainText("Action bar diagnostics", report));
                    Utils.showToastShort("Copied");
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
