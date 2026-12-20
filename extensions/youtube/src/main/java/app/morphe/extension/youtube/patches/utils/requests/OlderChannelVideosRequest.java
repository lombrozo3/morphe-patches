/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.extension.youtube.patches.utils.requests;

import android.util.Pair;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Finds the videos of Watch later that were uploaded by the same channel as a video, before it.
 * The video itself does not need to be in Watch later.
 * <p>
 * The channel of each video of Watch later is in the playlist. The channel of a video that is not in
 * Watch later is fetched with {@link ChannelIdRequest}. The order of the uploads of the channel
 * is the order of its uploads playlist, which lists the newest upload first, so the videos after the
 * video in that playlist were uploaded before it. Exact upload dates are not needed.
 */
public final class OlderChannelVideosRequest {

    public enum Status {
        OK,
        /** Watch later or the uploads of the channel could not be fetched. */
        FAILED,
        /** The video is not in Watch later, or its channel is not known. */
        CHANNEL_NOT_FOUND,
        /** The video is not in the uploads of its channel, such as a video that is private now. */
        VIDEO_NOT_IN_UPLOADS
    }

    /**
     * @param title Title of the video, or an empty string if it's not known.
     * @param info  What is shown below the title in the playlist, such as when it was uploaded,
     *              or an empty string.
     */
    public record Video(String videoId, String title, String info) {
    }

    /**
     * @param channelName Name of the channel, or an empty string if it's not known.
     * @param videos      Older videos of the channel in Watch later, newest first.
     */
    public record Result(Status status, String channelName, List<Video> videos) {
    }

    /** The id of a channel is "UC" and 22 characters. Its uploads playlist is "UU" and the same characters. */
    private static final String CHANNEL_ID_PREFIX = "UC";
    private static final String UPLOADS_PLAYLIST_PREFIX = "UU";
    /** Waiting for the channel of a video that is not in Watch later, off the main thread. */
    private static final int CHANNEL_FETCH_TIMEOUT_SECONDS = 15;

    private OlderChannelVideosRequest() {
    }

    /**
     * @return The name and the id of the channel of a video, or null if they could not be fetched.
     */
    @Nullable
    private static Pair<String, String> fetchChannel(String videoId) {
        try {
            return ChannelIdRequest.fetchRequestIfNeeded(videoId).getFuture()
                    .get(CHANNEL_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            Logger.printInfo(() -> "Channel of video not fetched: " + videoId, ex);
        }
        return null;
    }

    /**
     * @return The text of a text object of a response, which is a simple text or runs of texts.
     */
    private static String getText(@Nullable JSONObject text) {
        if (text == null) {
            return "";
        }
        String simpleText = text.optString("simpleText");
        if (!simpleText.isEmpty()) {
            return simpleText;
        }
        JSONArray runs = text.optJSONArray("runs");
        if (runs == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0, length = runs.length(); i < length; i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run != null) {
                builder.append(run.optString("text"));
            }
        }
        return builder.toString();
    }

    public static Result fetch(String watchLaterPlaylistId, String videoId, Map<String, String> requestHeader) {
        Utils.verifyOffMainThread();
        final long startTime = System.currentTimeMillis();
        try {
            // Channel id and name of each video of Watch later.
            Map<String, String> videoChannels = new HashMap<>();
            Map<String, String> channelNames = new HashMap<>();
            Map<String, Video> videos = new HashMap<>();
            GetPlaylistItemsRequest.PagesResult watchLater = GetPlaylistItemsRequest.fetchPages(
                    PlaylistRoutes.BROWSE_PLAYLIST_VIDEO_CHANNELS, watchLaterPlaylistId, requestHeader,
                    (response, page) -> {
                        JSONArray contents = page.optJSONArray("contents");
                        if (contents == null) {
                            return true;
                        }
                        for (int i = 0, length = contents.length(); i < length; i++) {
                            JSONObject element = contents.optJSONObject(i);
                            JSONObject renderer = element == null ? null : element.optJSONObject("playlistVideoRenderer");
                            if (renderer == null) {
                                continue;
                            }
                            String id = renderer.optString("videoId");
                            JSONObject byline = renderer.optJSONObject("shortBylineText");
                            JSONArray runs = byline == null ? null : byline.optJSONArray("runs");
                            JSONObject run = runs == null ? null : runs.optJSONObject(0);
                            if (id.isEmpty() || run == null) {
                                continue;
                            }
                            JSONObject endpoint = run.optJSONObject("navigationEndpoint");
                            JSONObject browse = endpoint == null ? null : endpoint.optJSONObject("browseEndpoint");
                            String channelId = browse == null ? "" : browse.optString("browseId");
                            if (channelId.startsWith(CHANNEL_ID_PREFIX)) {
                                videoChannels.put(id, channelId);
                                videos.put(id, new Video(id, getText(renderer.optJSONObject("title")),
                                        getText(renderer.optJSONObject("videoInfo"))));
                                channelNames.put(channelId, run.optString("text"));
                            }
                        }
                        return true;
                    });
            if (watchLater != GetPlaylistItemsRequest.PagesResult.COMPLETE) {
                // A missing page could hold videos of the channel.
                return new Result(Status.FAILED, "", List.of());
            }

            String foundChannelId = videoChannels.get(videoId);
            String foundChannelName = foundChannelId == null ? "" : channelNames.getOrDefault(foundChannelId, "");
            if (foundChannelId == null) {
                Pair<String, String> channelInfo = fetchChannel(videoId);
                if (channelInfo != null && channelInfo.second != null
                        && channelInfo.second.startsWith(CHANNEL_ID_PREFIX)) {
                    foundChannelId = channelInfo.second;
                    foundChannelName = channelNames.getOrDefault(foundChannelId,
                            channelInfo.first == null ? "" : channelInfo.first);
                }
            }
            if (foundChannelId == null) {
                return new Result(Status.CHANNEL_NOT_FOUND, "", List.of());
            }
            final String channelId = foundChannelId;
            final String channelName = foundChannelName;

            Set<String> remaining = new HashSet<>();
            for (Map.Entry<String, String> entry : videoChannels.entrySet()) {
                if (channelId.equals(entry.getValue()) && !videoId.equals(entry.getKey())) {
                    remaining.add(entry.getKey());
                }
            }
            if (remaining.isEmpty()) {
                return new Result(Status.OK, channelName, List.of());
            }

            final String uploadsPlaylistId = UPLOADS_PLAYLIST_PREFIX + channelId.substring(CHANNEL_ID_PREFIX.length());
            final boolean[] foundVideo = {false};
            List<Video> older = new ArrayList<>();
            GetPlaylistItemsRequest.PagesResult uploads = GetPlaylistItemsRequest.fetchPages(
                    PlaylistRoutes.BROWSE_PLAYLIST_VIDEO_IDS, uploadsPlaylistId, requestHeader,
                    (response, page) -> {
                        JSONArray contents = page.optJSONArray("contents");
                        if (contents != null) {
                            for (int i = 0, length = contents.length(); i < length; i++) {
                                JSONObject element = contents.optJSONObject(i);
                                JSONObject renderer = element == null ? null : element.optJSONObject("playlistVideoRenderer");
                                String id = renderer == null ? "" : renderer.optString("videoId");
                                if (id.equals(videoId)) {
                                    foundVideo[0] = true;
                                } else if (remaining.remove(id) && foundVideo[0]) {
                                    older.add(videos.get(id));
                                }
                            }
                        }
                        // Every video of the channel in Watch later was found, before or after the video.
                        return !remaining.isEmpty();
                    });

            if (!foundVideo[0]) {
                if (uploads == GetPlaylistItemsRequest.PagesResult.FAILED) {
                    return new Result(Status.FAILED, channelName, List.of());
                }
                if (!remaining.isEmpty()) {
                    return new Result(uploads == GetPlaylistItemsRequest.PagesResult.COMPLETE
                            ? Status.VIDEO_NOT_IN_UPLOADS : Status.FAILED, channelName, List.of());
                }
                // Every other video of the channel in Watch later is newer.
                return new Result(Status.OK, channelName, List.of());
            }
            if (uploads == GetPlaylistItemsRequest.PagesResult.PARTIAL && !remaining.isEmpty()) {
                // A page failed, so the older videos are only of the pages before it.
                Logger.printDebug(() -> "Uploads of channel not fully fetched: " + channelId);
            }
            Logger.printDebug(() -> "Found " + older.size() + " older videos of channel " + channelId
                    + " in Watch later, before: " + videoId);
            return new Result(Status.OK, channelName, older);
        } catch (SocketTimeoutException ex) {
            Logger.printInfo(() -> "Connection timeout", ex);
        } catch (IOException ex) {
            Logger.printInfo(() -> "Network error", ex);
        } catch (Exception ex) {
            Logger.printException(() -> "OlderChannelVideosRequest failed", ex);
        } finally {
            Logger.printDebug(() -> "older channel videos fetch took: " + (System.currentTimeMillis() - startTime) + "ms");
        }
        return new Result(Status.FAILED, "", List.of());
    }
}
