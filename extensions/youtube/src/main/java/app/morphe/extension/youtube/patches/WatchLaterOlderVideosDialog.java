/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.extension.youtube.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.requests.Requester;
import app.morphe.extension.youtube.patches.utils.requests.OlderChannelVideosRequest;

/**
 * The dialogs of removing the older videos of a channel from Watch later: a loader while they are found,
 * and a list of them with their thumbnails and tick boxes. Used only on the main thread.
 */
final class WatchLaterOlderVideosDialog {

    /** Width of the dialogs, as a part of the screen. */
    private static final float DIALOG_WIDTH_OF_SCREEN = 0.94f;
    /** Widest the dialogs get, such as on tablets and unfolded phones. */
    private static final int MAX_DIALOG_WIDTH_DP = 720;
    private static final int THUMBNAIL_WIDTH_DP = 128;
    private static final int THUMBNAIL_HEIGHT_DP = 72;
    private static final int THUMBNAIL_CORNER_DP = 8;
    private static final int THUMBNAIL_PLACEHOLDER_COLOR = 0x33888888;
    private static final int ROW_PADDING_DP = 8;
    private static final int CONTENT_PADDING_DP = 16;
    private static final int THUMBNAIL_TIMEOUT_MS = 10_000;
    /** 320x180 and 16:9, without the black bars of the 4:3 thumbnails. */
    private static final String THUMBNAIL_URL = "https://i.ytimg.com/vi/%s/mqdefault.jpg";

    private WatchLaterOlderVideosDialog() {
    }

    private static int dp(Context context, float dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                context.getResources().getDisplayMetrics()));
    }

    /**
     * Makes the dialog wider than the default dialog width.
     */
    private static void widen(AlertDialog dialog) {
        Window window = dialog.getWindow();
        if (window == null) {
            return;
        }
        Context context = dialog.getContext();
        final int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        final int width = Math.min(Math.round(screenWidth * DIALOG_WIDTH_OF_SCREEN), dp(context, MAX_DIALOG_WIDTH_DP));
        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /**
     * Shows a loader while the older videos are found.
     *
     * @param onCancel Called if the loader is canceled, such as with the back button.
     */
    static AlertDialog showLoader(Activity activity, Runnable onCancel) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        Context context = builder.getContext();
        final int padding = dp(context, CONTENT_PADDING_DP);

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.HORIZONTAL);
        content.setGravity(Gravity.CENTER_VERTICAL);
        content.setPadding(padding * 3 / 2, padding * 3 / 2, padding * 3 / 2, padding * 3 / 2);

        ProgressBar progress = new ProgressBar(context);
        progress.setIndeterminate(true);
        content.addView(progress, new LinearLayout.LayoutParams(dp(context, 40), dp(context, 40)));

        TextView text = new TextView(context);
        text.setText(str("morphe_feed_watch_later_older_finding"));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        textParams.setMarginStart(padding);
        content.addView(text, textParams);

        AlertDialog dialog = builder
                .setView(content)
                .setNegativeButton(android.R.string.cancel, (d, which) -> onCancel.run())
                .setOnCancelListener(d -> onCancel.run())
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
        widen(dialog);
        return dialog;
    }

    /**
     * Shows the older videos with their thumbnails, all ticked.
     *
     * @param onRemove Called with the ticked videos when Remove is tapped.
     */
    static void showList(Activity activity, String title, List<OlderChannelVideosRequest.Video> videos,
                         Consumer<List<String>> onRemove) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        Context context = builder.getContext();
        Set<String> ticked = new HashSet<>();
        for (OlderChannelVideosRequest.Video video : videos) {
            ticked.add(video.videoId());
        }

        ListView list = new ListView(context);
        list.setDivider(null);
        VideoAdapter adapter = new VideoAdapter(context, videos, ticked);
        list.setAdapter(adapter);

        AlertDialog dialog = builder
                .setTitle(title)
                .setView(list)
                .setPositiveButton(str("morphe_feed_watch_later_bulk_remove"), null)
                .setNeutralButton(str("morphe_feed_watch_later_older_untick_all"), null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();

        Runnable updateButtons = () -> {
            Button remove = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            Button all = dialog.getButton(DialogInterface.BUTTON_NEUTRAL);
            if (remove != null) {
                remove.setText(str("morphe_feed_watch_later_older_remove_count", ticked.size()));
                remove.setEnabled(!ticked.isEmpty());
            }
            if (all != null) {
                all.setText(str(ticked.isEmpty()
                        ? "morphe_feed_watch_later_older_tick_all"
                        : "morphe_feed_watch_later_older_untick_all"));
            }
        };
        list.setOnItemClickListener((parent, view, position, id) -> {
            String videoId = videos.get(position).videoId();
            if (!ticked.remove(videoId)) {
                ticked.add(videoId);
            }
            adapter.notifyDataSetChanged();
            updateButtons.run();
        });

        dialog.setOnShowListener(d -> {
            // These buttons do not close the dialog by themselves.
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                List<String> videoIds = new ArrayList<>();
                for (OlderChannelVideosRequest.Video video : videos) {
                    if (ticked.contains(video.videoId())) {
                        videoIds.add(video.videoId());
                    }
                }
                if (videoIds.isEmpty()) {
                    return;
                }
                dialog.dismiss();
                onRemove.accept(videoIds);
            });
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
                if (ticked.isEmpty()) {
                    for (OlderChannelVideosRequest.Video video : videos) {
                        ticked.add(video.videoId());
                    }
                } else {
                    ticked.clear();
                }
                adapter.notifyDataSetChanged();
                updateButtons.run();
            });
            updateButtons.run();
        });
        dialog.show();
        widen(dialog);
    }

    private static final class VideoAdapter extends BaseAdapter {
        private final Context context;
        private final List<OlderChannelVideosRequest.Video> videos;
        private final Set<String> ticked;
        private final Map<String, Bitmap> thumbnails = new HashMap<>();
        /** Videos whose thumbnail is loading or could not be loaded. */
        private final Set<String> requested = new HashSet<>();

        VideoAdapter(Context context, List<OlderChannelVideosRequest.Video> videos, Set<String> ticked) {
            this.context = context;
            this.videos = videos;
            this.ticked = ticked;
        }

        @Override
        public int getCount() {
            return videos.size();
        }

        @Override
        public Object getItem(int position) {
            return videos.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        private static final class Row {
            CheckBox checkBox;
            ImageView thumbnail;
            TextView title;
            TextView info;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row;
            View view = convertView;
            if (view == null) {
                row = new Row();
                view = createRow(row);
                view.setTag(row);
            } else {
                row = (Row) view.getTag();
            }

            OlderChannelVideosRequest.Video video = videos.get(position);
            final String videoId = video.videoId();
            row.checkBox.setChecked(ticked.contains(videoId));
            row.title.setText(video.title().isEmpty() ? videoId : video.title());
            row.info.setText(video.info());
            row.info.setVisibility(video.info().isEmpty() ? View.GONE : View.VISIBLE);

            Bitmap thumbnail = thumbnails.get(videoId);
            if (thumbnail != null) {
                row.thumbnail.setImageBitmap(thumbnail);
            } else {
                row.thumbnail.setImageDrawable(null);
                loadThumbnail(videoId);
            }
            return view;
        }

        private View createRow(Row row) {
            final int padding = dp(context, ROW_PADDING_DP);
            LinearLayout layout = new LinearLayout(context);
            layout.setOrientation(LinearLayout.HORIZONTAL);
            layout.setGravity(Gravity.CENTER_VERTICAL);
            layout.setPadding(padding, padding, padding * 2, padding);

            row.checkBox = new CheckBox(context);
            // The row is tapped instead, which ticks the box.
            row.checkBox.setClickable(false);
            row.checkBox.setFocusable(false);
            layout.addView(row.checkBox);

            row.thumbnail = new ImageView(context);
            row.thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
            row.thumbnail.setBackgroundColor(THUMBNAIL_PLACEHOLDER_COLOR);
            final int corner = dp(context, THUMBNAIL_CORNER_DP);
            row.thumbnail.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), corner);
                }
            });
            row.thumbnail.setClipToOutline(true);
            LinearLayout.LayoutParams thumbnailParams = new LinearLayout.LayoutParams(
                    dp(context, THUMBNAIL_WIDTH_DP), dp(context, THUMBNAIL_HEIGHT_DP));
            thumbnailParams.setMarginStart(padding / 2);
            layout.addView(row.thumbnail, thumbnailParams);

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            textsParams.setMarginStart(padding * 3 / 2);
            layout.addView(texts, textsParams);

            row.title = new TextView(context);
            row.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            row.title.setMaxLines(2);
            row.title.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(row.title);

            row.info = new TextView(context);
            row.info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            row.info.setAlpha(0.7f);
            row.info.setMaxLines(1);
            row.info.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(row.info);
            return layout;
        }

        private void loadThumbnail(String videoId) {
            if (!requested.add(videoId)) {
                return;
            }
            Utils.runOnBackgroundThread(() -> {
                Bitmap bitmap = downloadThumbnail(videoId);
                if (bitmap == null) {
                    return;
                }
                Utils.runOnMainThread(() -> {
                    thumbnails.put(videoId, bitmap);
                    notifyDataSetChanged();
                });
            });
        }
    }

    private static Bitmap downloadThumbnail(String videoId) {
        final String url = String.format(THUMBNAIL_URL, videoId);
        HttpURLConnection connection = null;
        try {
            connection = Requester.openConnection(url);
            connection.setConnectTimeout(THUMBNAIL_TIMEOUT_MS);
            connection.setReadTimeout(THUMBNAIL_TIMEOUT_MS);
            try (InputStream input = connection.getInputStream()) {
                return BitmapFactory.decodeStream(input);
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "Could not fetch thumbnail: " + url, ex);
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
