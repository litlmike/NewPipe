package org.schabi.newpipe.download;

import static org.schabi.newpipe.extractor.stream.DeliveryMethod.PROGRESSIVE_HTTP;
import static org.schabi.newpipe.util.ListHelper.getStreamsOfSpecifiedDelivery;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.preference.PreferenceManager;

import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.newpipe.settings.NewPipeSettings;
import org.schabi.newpipe.streams.io.StoredDirectoryHelper;
import org.schabi.newpipe.util.FilenameUtils;
import org.schabi.newpipe.util.ListHelper;
import org.schabi.newpipe.util.StreamItemAdapter.StreamInfoWrapper;

import java.util.ArrayList;
import java.util.List;

import us.shandian.giga.get.MissionRecoveryInfo;
import us.shandian.giga.postprocessing.Postprocessing;
import us.shandian.giga.service.DownloadManagerService;
import us.shandian.giga.service.DownloadManagerService.DownloadManagerBinder;

/**
 * Performs a download using default settings without showing the DownloadDialog.
 * Falls back to the dialog if save folder is not configured.
 */
public final class DirectDownloadHelper {

    private DirectDownloadHelper() {
        // no instances
    }

    /**
     * Check whether direct download is enabled in settings.
     *
     * @param context the context to use for reading preferences
     * @return true if one-click download is enabled
     */
    public static boolean isEnabled(@NonNull final Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(context.getString(R.string.skip_download_dialog_key), false);
    }

    /**
     * Attempt a direct download with default settings.
     *
     * @param context the context for preferences and starting the download service
     * @param info    the stream info to download
     * @return true if the download was started, false if the caller should show the dialog
     */
    public static boolean startDownload(@NonNull final Context context,
                                        @NonNull final StreamInfo info) {
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        final String defaultMediaType = prefs.getString(
                context.getString(R.string.last_used_download_type),
                context.getString(R.string.last_download_type_video_key));

        final boolean isVideo = defaultMediaType.equals(
                context.getString(R.string.last_download_type_video_key));

        // Get available streams
        final List<VideoStream> videoStreams = ListHelper.getSortedStreamVideosList(
                context,
                getStreamsOfSpecifiedDelivery(info.getVideoStreams(), PROGRESSIVE_HTTP),
                getStreamsOfSpecifiedDelivery(info.getVideoOnlyStreams(), PROGRESSIVE_HTTP),
                false, false);
        final List<AudioStream> audioStreams =
                getStreamsOfSpecifiedDelivery(info.getAudioStreams(), PROGRESSIVE_HTTP);

        if (isVideo && videoStreams.isEmpty()) {
            return false; // fall back to dialog
        }
        if (!isVideo && audioStreams.isEmpty()) {
            return false;
        }

        // Bind to download service and start the mission
        final Intent intent = new Intent(context, DownloadManagerService.class);
        context.startService(intent);
        context.bindService(intent, new ServiceConnection() {
            @Override
            public void onServiceConnected(final ComponentName name, final IBinder service) {
                final DownloadManagerBinder mgr = (DownloadManagerBinder) service;

                final StoredDirectoryHelper storage = isVideo
                        ? mgr.getMainStorageVideo() : mgr.getMainStorageAudio();

                if (storage == null || storage.isDirect()
                        == NewPipeSettings.useStorageAccessFramework(context)
                        || storage.isInvalidSafStorage()) {
                    // No save folder configured — fall back to dialog
                    context.unbindService(this);
                    // Can't easily show dialog from here, toast the user
                    Toast.makeText(context,
                            context.getString(R.string.no_dir_yet),
                            Toast.LENGTH_LONG).show();
                    return;
                }

                try {
                    performDownload(context, info, isVideo, videoStreams, audioStreams,
                            storage, prefs);
                } finally {
                    context.unbindService(this);
                }
            }

            @Override
            public void onServiceDisconnected(final ComponentName name) {
                // nothing
            }
        }, Context.BIND_AUTO_CREATE);

        return true;
    }

    private static void performDownload(
            @NonNull final Context context,
            @NonNull final StreamInfo info,
            final boolean isVideo,
            @NonNull final List<VideoStream> videoStreams,
            @NonNull final List<AudioStream> audioStreams,
            @NonNull final StoredDirectoryHelper storage,
            @NonNull final SharedPreferences prefs) {

        final Stream selectedStream;
        final Stream secondaryStream;
        final char kind;
        String psName = null;
        String[] psArgs = null;
        long nearLength = 0;

        if (isVideo) {
            final int videoIndex = ListHelper.getDefaultResolutionIndex(context, videoStreams);
            final VideoStream video = videoStreams.get(videoIndex);
            selectedStream = video;
            kind = 'v';

            // Find matching audio for video-only streams
            if (video.isVideoOnly() && !audioStreams.isEmpty()) {
                final List<List<AudioStream>> groupedAudio =
                        ListHelper.getGroupedAudioStreams(context, audioStreams);
                final int trackIndex =
                        ListHelper.getDefaultAudioTrackGroup(context, groupedAudio);
                if (trackIndex >= 0 && trackIndex < groupedAudio.size()) {
                    final List<AudioStream> trackStreams = groupedAudio.get(trackIndex);
                    final StreamInfoWrapper<AudioStream> wrappedAudio =
                            new StreamInfoWrapper<>(trackStreams, context);
                    final int audioIndex = ListHelper.getDefaultAudioFormat(context, trackStreams);
                    final AudioStream audio = trackStreams.get(audioIndex);
                    secondaryStream = audio;

                    if (video.getFormat() == MediaFormat.MPEG_4) {
                        psName = Postprocessing.ALGORITHM_MP4_FROM_DASH_MUXER;
                    } else {
                        psName = Postprocessing.ALGORITHM_WEBM_MUXER;
                    }
                    psArgs = new String[]{
                            video.getFormat() != null ? video.getFormat().getSuffix() : "mp4",
                            "false"
                    };

                    final long audioSize = wrappedAudio.getSizeInBytes(audioIndex);
                    final StreamInfoWrapper<VideoStream> wrappedVideo =
                            new StreamInfoWrapper<>(videoStreams, context);
                    final long videoSize = wrappedVideo.getSizeInBytes(videoIndex);
                    if (audioSize > 0 && videoSize > 0) {
                        nearLength = audioSize + videoSize;
                    }
                } else {
                    secondaryStream = null;
                }
            } else {
                secondaryStream = null;
            }
        } else {
            // Audio download
            final int audioIndex = ListHelper.getDefaultAudioFormat(context, audioStreams);
            final AudioStream audio = audioStreams.get(audioIndex);
            selectedStream = audio;
            secondaryStream = null;
            kind = 'a';

            // Handle audio post-processing (m4a dash stripping, ogg demuxing)
            if (audio.getFormat() == MediaFormat.M4A) {
                psName = Postprocessing.ALGORITHM_M4A_NO_DASH;
            } else if (audio.getFormat() == MediaFormat.WEBMA_OPUS) {
                psName = Postprocessing.ALGORITHM_OGG_FROM_WEBM_DEMUXER;
            }
        }

        // Build filename
        final String title = FilenameUtils.createFilename(context, info.getName());
        final MediaFormat format = selectedStream.getFormat();
        final String suffix = format != null ? format.getSuffix()
                : (isVideo ? "mp4" : "m4a");
        final String filename = title + "." + suffix;

        // Build URLs and recovery info
        final String[] urls;
        final List<MissionRecoveryInfo> recoveryInfo;

        if (secondaryStream == null) {
            urls = new String[]{selectedStream.getContent()};
            recoveryInfo = List.of(new MissionRecoveryInfo(selectedStream));
        } else {
            urls = new String[]{selectedStream.getContent(), secondaryStream.getContent()};
            recoveryInfo = List.of(
                    new MissionRecoveryInfo(selectedStream),
                    new MissionRecoveryInfo(secondaryStream));
        }

        // Create the stored file
        try {
            final var storedFile = storage.createFile(filename,
                    format != null ? format.mimeType : "video/mp4");
            if (storedFile == null) {
                Toast.makeText(context,
                        context.getString(R.string.error_file_creation),
                        Toast.LENGTH_LONG).show();
                return;
            }

            final int threads = prefs.getInt(
                    context.getString(R.string.default_download_threads), 3);

            DownloadManagerService.startMission(context, urls, storedFile, kind, threads,
                    info, psName, psArgs, nearLength, new ArrayList<>(recoveryInfo));

            Toast.makeText(context,
                    context.getString(R.string.download_has_started),
                    Toast.LENGTH_SHORT).show();
        } catch (final Exception e) {
            Toast.makeText(context,
                    context.getString(R.string.error_file_creation) + ": " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }
}
