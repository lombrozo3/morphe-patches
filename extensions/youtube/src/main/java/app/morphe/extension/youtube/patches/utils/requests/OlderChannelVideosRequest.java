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
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.requests.Requester;
import app.morphe.extension.shared.requests.Route;

/**
 * Finds the videos of Watch later that were uploaded by the same channel as a video, before it,
 * and the video itself if it's in Watch later. The video itself does not need to be in Watch later.
 * <p>
 * The channel of each video of Watch later is in the playlist. The channel of a video that is not in
 * Watch later is the channel of the page it's on, such as the Videos tab of a channel, or else it's
 * fetched with {@link ChannelIdRequest}, or else with a player request.
 * <p>
 * The videos are compared by their publish times, from {@link VideoDetailsRequest}. If the publish time
 * of the video is not known, such as of an age restricted video, the order of the uploads playlist
 * of the channel is used instead, as described below. The order of the uploads of the channel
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
     * @param videos      The video if it's in Watch later, then the older videos of the channel
     *                    in Watch later, newest first.
     */
    public record Result(Status status, String channelName, List<Video> videos) {
    }

    /** The id of a channel is "UC" and 22 characters. Its uploads playlist is "UU" and the same characters. */
    private static final String CHANNEL_ID_PREFIX = "UC";
    private static final String UPLOADS_PLAYLIST_PREFIX = "UU";
    /** Waiting for the channel of a video that is not in Watch later, off the main thread. */
    private static final int CHANNEL_FETCH_TIMEOUT_SECONDS = 15;
    /** The channel of a video, signed in, as the requests of Watch later. */
    private static final Route.CompiledRoute GET_SIGNED_IN_VIDEO_CHANNEL = new Route(
            Route.Method.POST,
            "player?prettyPrint=false&fields=videoDetails(channelId,author)"
    ).compile();

    /**
     * The publish date of a video, signed in. Separate from the channel, so the channel is still found
     * if the response has no publish date.
     */
    private static final Route.CompiledRoute GET_SIGNED_IN_PUBLISH_DATE = new Route(
            Route.Method.POST,
            "player?prettyPrint=false&fields=microformat.playerMicroformatRenderer.publishDate"
    ).compile();

    /** The channel of a video, if {@link ChannelIdRequest} does not find it. */
    private static final Route.CompiledRoute GET_VIDEO_CHANNEL = new Route(
            Route.Method.POST,
            "player?prettyPrint=false&fields=videoDetails.channelId,videoDetails.author"
    ).compile();

    /** Length of a publish date without a time, such as 2026-12-20. */
    private static final int DATE_ONLY_LENGTH = 10;

    /** Waiting for the publish times of the videos, off the main thread. */
    private static final int DETAILS_FETCH_TIMEOUT_SECONDS = 60;

    private OlderChannelVideosRequest() {
    }

    /**
     * @param candidates The other videos of the channel in Watch later.
     * @return The candidates published before the video, newest first, or null if the publish time
     *         of the video could not be fetched. Candidates whose publish time is not known are left out.
     */
    @Nullable
    private static List<Video> findOlderByPublishTime(String videoId, Set<String> candidates,
                                                      Map<String, Video> videos,
                                                      Map<String, String> requestHeader) throws InterruptedException {
        Long signedInTime = fetchSignedInPublishTime(videoId, requestHeader);
        if (signedInTime != null) {
            Map<String, Long> olderTimes = new HashMap<>();
            for (String candidate : candidates) {
                Long time = fetchSignedInPublishTime(candidate, requestHeader);
                if (time == null) {
                    VideoDetailsRequest.VideoDetails details = VideoDetailsRequest.get(candidate);
                    time = details == null ? null : details.publishTimeSeconds;
                }
                if (time == null) {
                    Logger.printDebug(() -> "Publish time not known, not removed: " + candidate);
                } else if (time < signedInTime) {
                    olderTimes.put(candidate, time);
                }
            }
            return sortNewestFirst(olderTimes, videos);
        }

        List<String> videoIds = new ArrayList<>(candidates);
        videoIds.add(videoId);
        CountDownLatch done = new CountDownLatch(1);
        VideoDetailsRequest.fetch(videoIds, () -> false, isComplete -> {
            if (isComplete) {
                done.countDown();
            }
        });
        if (!done.await(DETAILS_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            Logger.printDebug(() -> "Publish times not fetched in time");
        }

        VideoDetailsRequest.VideoDetails details = VideoDetailsRequest.get(videoId);
        if (details == null) {
            return null;
        }
        final long publishTime = details.publishTimeSeconds;
        Map<String, Long> olderTimes = new HashMap<>();
        for (String candidate : candidates) {
            VideoDetailsRequest.VideoDetails candidateDetails = VideoDetailsRequest.get(candidate);
            if (candidateDetails == null) {
                Logger.printDebug(() -> "Publish time not known, not removed: " + candidate);
            } else if (candidateDetails.publishTimeSeconds < publishTime) {
                olderTimes.put(candidate, candidateDetails.publishTimeSeconds);
            }
        }
        return sortNewestFirst(olderTimes, videos);
    }

    private static List<Video> sortNewestFirst(Map<String, Long> publishTimes, Map<String, Video> videos) {
        List<String> ids = new ArrayList<>(publishTimes.keySet());
        ids.sort((a, b) -> Long.compare(publishTimes.get(b), publishTimes.get(a)));
        List<Video> sorted = new ArrayList<>();
        for (String id : ids) {
            sorted.add(videos.get(id));
        }
        Logger.printDebug(() -> "Found " + sorted.size() + " older videos by publish time");
        return sorted;
    }

    /**
     * @return The response of a signed in player request, or null if it failed.
     */
    @Nullable
    private static JSONObject fetchSignedInPlayer(Route.CompiledRoute route, String videoId,
                                                  Map<String, String> requestHeader) {
        try {
            byte[] body = PlaylistRoutes.videoBody(videoId);
            HttpURLConnection connection = PlaylistRoutes.getConnection(route, requestHeader);
            connection.setFixedLengthStreamingMode(body.length);
            connection.getOutputStream().write(body);
            final int responseCode = connection.getResponseCode();
            if (responseCode == Requester.HTTP_STATUS_CODE_SUCCESS) {
                return Requester.parseJSONObjectAndDisconnect(connection);
            }
            connection.disconnect();
            Logger.printInfo(() -> "Signed in player request failed with code: " + responseCode);
        } catch (Exception ex) {
            Logger.printInfo(() -> "Signed in player request failed: " + videoId, ex);
        }
        return null;
    }

    /**
     * @return The publish time of a video in seconds since the epoch, or null if it's not known.
     */
    @Nullable
    private static Long fetchSignedInPublishTime(String videoId, Map<String, String> requestHeader) {
        JSONObject json = fetchSignedInPlayer(GET_SIGNED_IN_PUBLISH_DATE, videoId, requestHeader);
        JSONObject microformat = json == null ? null : json.optJSONObject("microformat");
        JSONObject renderer = microformat == null ? null : microformat.optJSONObject("playerMicroformatRenderer");
        String publishDate = renderer == null ? "" : renderer.optString("publishDate");
        if (publishDate.isEmpty()) {
            return null;
        }
        try {
            // A date alone in some responses, otherwise a date and time with its offset.
            return publishDate.length() == DATE_ONLY_LENGTH
                    ? LocalDate.parse(publishDate).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
                    : OffsetDateTime.parse(publishDate).toEpochSecond();
        } catch (Exception ex) {
            Logger.printInfo(() -> "Publish date not parsed: " + publishDate, ex);
            return null;
        }
    }

    /**
     * @return The older videos, with the video itself first if it's in Watch later.
     */
    private static List<Video> withVideo(String videoId, Map<String, Video> videos, List<Video> older) {
        Video video = videos.get(videoId);
        if (video == null) {
            return older;
        }
        List<Video> all = new ArrayList<>(older.size() + 1);
        all.add(video);
        all.addAll(older);
        return all;
    }

    /**
     * @return The name and the id of the channel of a video, or null if they could not be fetched.
     */
    @Nullable
    private static Pair<String, String> fetchChannel(String videoId, Map<String, String> requestHeader) {
        JSONObject signedIn = fetchSignedInPlayer(GET_SIGNED_IN_VIDEO_CHANNEL, videoId, requestHeader);
        JSONObject signedInDetails = signedIn == null ? null : signedIn.optJSONObject("videoDetails");
        if (signedInDetails != null && signedInDetails.optString("channelId").startsWith(CHANNEL_ID_PREFIX)) {
            return new Pair<>(signedInDetails.optString("author"), signedInDetails.optString("channelId"));
        }
        Logger.printDebug(() -> "Signed in player request has no channel: " + videoId);

        try {
            Pair<String, String> channelInfo = ChannelIdRequest.fetchRequestIfNeeded(videoId).getFuture()
                    .get(CHANNEL_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (channelInfo != null && channelInfo.second != null && channelInfo.second.startsWith(CHANNEL_ID_PREFIX)) {
                return channelInfo;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ex) {
            Logger.printInfo(() -> "Channel id request failed: " + videoId, ex);
        }

        try {
            JSONObject json = ChannelSearchRoutes.fetch(GET_VIDEO_CHANNEL,
                    ChannelSearchRoutes.createVideoBody(videoId, java.util.Locale.US));
            JSONObject videoDetails = json == null ? null : json.optJSONObject("videoDetails");
            if (videoDetails != null) {
                return new Pair<>(videoDetails.optString("author"), videoDetails.optString("channelId"));
            }
            Logger.printDebug(() -> "Player response has no channel: " + videoId);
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

    /**
     * @param pageChannelId The channel of the page that shows the video, such as the Videos tab
     *                      of a channel, or null if the page is not of a channel.
     */
    public static Result fetch(String watchLaterPlaylistId, String videoId, @Nullable String pageChannelId,
                               Map<String, String> requestHeader) {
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
            if (foundChannelId == null && pageChannelId != null && pageChannelId.startsWith(CHANNEL_ID_PREFIX)) {
                foundChannelId = pageChannelId;
                foundChannelName = channelNames.getOrDefault(pageChannelId, "");
            }
            if (foundChannelId == null) {
                Pair<String, String> channelInfo = fetchChannel(videoId, requestHeader);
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
                return new Result(Status.OK, channelName, withVideo(videoId, videos, List.of()));
            }

            List<Video> olderByDate = findOlderByPublishTime(videoId, remaining, videos, requestHeader);
            if (olderByDate != null) {
                return new Result(Status.OK, channelName, withVideo(videoId, videos, olderByDate));
            }
            Logger.printDebug(() -> "Publish time of video not known, using the uploads playlist: " + videoId);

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
                return new Result(Status.OK, channelName, withVideo(videoId, videos, List.of()));
            }
            if (uploads == GetPlaylistItemsRequest.PagesResult.PARTIAL && !remaining.isEmpty()) {
                // A page failed, so the older videos are only of the pages before it.
                Logger.printDebug(() -> "Uploads of channel not fully fetched: " + channelId);
            }
            Logger.printDebug(() -> "Found " + older.size() + " older videos of channel " + channelId
                    + " in Watch later, before: " + videoId);
            return new Result(Status.OK, channelName, withVideo(videoId, videos, older));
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
