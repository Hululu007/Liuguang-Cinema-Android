package cn.liuguang.cinema.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.SurfaceTexture;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;

import androidx.core.content.ContextCompat;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.SimpleBasePlayer;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;

import cn.liuguang.cinema.data.Playback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaMeta;
import tv.danmaku.ijk.media.player.misc.ITrackInfo;
import tv.danmaku.ijk.media.player.misc.IjkTrackInfo;

/** Media3 session adapter for the native IJK playback engine. Only the application looper owns state. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class IjkEngine extends SimpleBasePlayer implements SurfaceHolder.Callback, TextureView.SurfaceTextureListener {
    private static final ExecutorService RELEASES = Executors.newSingleThreadExecutor();
    private static final Commands COMMANDS = new Commands.Builder().addAll(
        COMMAND_PLAY_PAUSE, COMMAND_PREPARE, COMMAND_STOP, COMMAND_RELEASE,
        COMMAND_SET_VOLUME, COMMAND_GET_VOLUME, COMMAND_SET_SPEED_AND_PITCH, COMMAND_SET_VIDEO_SURFACE,
        COMMAND_GET_CURRENT_MEDIA_ITEM, COMMAND_GET_TIMELINE, COMMAND_GET_METADATA, COMMAND_GET_AUDIO_ATTRIBUTES,
        COMMAND_GET_TRACKS, COMMAND_SET_TRACK_SELECTION_PARAMETERS, COMMAND_GET_TEXT,
        COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, COMMAND_SEEK_TO_DEFAULT_POSITION, COMMAND_SEEK_BACK, COMMAND_SEEK_FORWARD
    ).build();

    private final Context context;
    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction()) && !released) pause();
        }
    };
    private boolean ownsFocus, resumeOnGain;
    private IjkMediaPlayer core;
    private float nominalRate;
    private final Handler outputHandler = new Handler(Looper.getMainLooper());
    private Runnable awaitingSurface;
    private IjkInput input;
    private MediaItem media;
    private PlaybackOptions settings;
    private boolean prepared, requested, firstFrame, live, released, seeking;
    private long duration = C.TIME_UNSET, position, rendered;
    private float volume = 1f;
    private int playback = STATE_IDLE;
    private PlaybackException error;
    private PlaybackParameters parameters = PlaybackParameters.DEFAULT;
    private VideoSize video = VideoSize.UNKNOWN;
    private CueGroup cues = CueGroup.EMPTY_TIME_ZERO;
    private TrackSelectionParameters selection;
    private Tracks tracks = Tracks.EMPTY;
    private SurfaceHolder holder;
    private TextureView texture;
    private Surface textureSurface, target;
    private Object output;
    private Object uid = new Object();

    public IjkEngine(Context app) {
        super(Looper.getMainLooper());
        context = app.getApplicationContext();
        selection = new TrackSelectionParameters.Builder(context).build();
        audio = context.getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(this::focusChanged, new Handler(Looper.getMainLooper())).build();
        ContextCompat.registerReceiver(context,noisy,new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),ContextCompat.RECEIVER_NOT_EXPORTED);
    }
    private void focusChanged(int change) {
        if (released || core == null || settings.getMix()) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnGain = false;
            pause();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            resumeOnGain = requested;
            if (prepared) core.pause();
            requested = false;
            invalidateState();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            core.setVolume(volume * .2f,volume * .2f);
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            core.setVolume(volume,volume);
            if (resumeOnGain) { resumeOnGain = false; play(); }
        }
    }
    private void abandon() {
        resumeOnGain = false;
        if (ownsFocus) audio.abandonAudioFocusRequest(focus);
        ownsFocus = false;
    }
    private Runnable reconfigureOnPlay;
    // IJK waits for start() before presenting its first surface frame. Keep a
    // paused decoder attached until the next real play request (including
    // external media controls), without briefly starting the old audio track.
    void reconfigureOnPlay(Runnable change) {
        reconfigureOnPlay = change;
    }
    private void runIfReady() {
        if (!requested || !prepared || core == null || reconfigureOnPlay != null) return;
        if (!settings.getMix() && !ownsFocus) {
            ownsFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (!ownsFocus) { requested = false; return; }
        }
        core.start();
    }
    // IJK's legacy selector ranks every non-OMX name below its rejection threshold.
    // Let Media3 enumerate regular non-secure, non-tunneled Codec2 hardware first.
    // Called by the native decoder thread: never touch the activity, view or session.
    private static String selectHardware(IMediaPlayer instance, String mime, int profile, int level) {
        if (!"video/avc".equals(mime) && !"video/hevc".equals(mime)) return null;
        try {
            for (MediaCodecInfo codec : MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false)) {
                if (!codec.hardwareAccelerated || codec.softwareOnly || codec.secure) continue;
                if (codec.name.regionMatches(true, 0, "c2.", 0, 3)) return codec.name;
                // Keep the upstream vendor ranking for devices that prefer OMX.
                break;
            }
        } catch (MediaCodecUtil.DecoderQueryException | RuntimeException ignored) {
            // Fall through to the original selector on older devices.
        }
        try {
            return IjkMediaPlayer.DefaultMediaCodecSelector.sInstance.onMediaCodecSelect(instance,mime,profile,level);
        } catch (RuntimeException unusable) {
            return null; // FFmpeg software decoder
        }
    }

    public void open(MediaItem item, Playback play, PlaybackOptions options, BufferPlan plan,
                     DataSource.Factory factory, long start) {
        disposeCore();
        if (released) return;
        settings = options;
        media = item;
        uid = new Object();
        live = play.getLive();
        rendered = 0;
        position = start;
        firstFrame = false;
        requested = false;
        playback = STATE_BUFFERING;
        error = null;
        duration = C.TIME_UNSET;
        video = VideoSize.UNKNOWN;
        tracks = Tracks.EMPTY;
        cues = CueGroup.EMPTY_TIME_ZERO;
        selection = new TrackSelectionParameters.Builder(context).build();
        try {
            IjkMediaPlayer.loadLibrariesOnce(null);
            IjkMediaPlayer.native_setLogLevel(IjkMediaPlayer.IJK_LOG_SILENT);
            IjkMediaPlayer mp = new IjkMediaPlayer();
            core = mp;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);
            if (target != null && target.isValid()) mp.setSurface(target);
            final int p = IjkMediaPlayer.OPT_CATEGORY_PLAYER;
            final int f = IjkMediaPlayer.OPT_CATEGORY_FORMAT;
            boolean hardware = !"soft".equals(options.getDecoder());
            if (hardware) mp.setOnMediaCodecSelectListener(IjkEngine::selectHardware);
            mp.setOption(p,"mediacodec-avc", hardware ? 1 : 0);
            mp.setOption(p,"mediacodec-hevc", hardware ? 1 : 0);
            mp.setOption(p,"mediacodec-auto-fallback",1);
            mp.setOption(p,"mediacodec-auto-rotate",1);
            mp.setOption(p,"mediacodec-handle-resolution-change",1);
            mp.setOption(p,"start-on-prepared",0);
            // Keep the demuxer consuming seek requests even when a new line opens paused.
            // Only the renderer waits for start(), so there is no brief play/pause or audio leak.
            if (!live) mp.setOption(p,"render-wait-start",1);
            mp.setOption(p,"enable-accurate-seek",1);
            mp.setOption(p,"max-accurate-seek-timeout",2200);
            mp.setOption(p,"opensles",0);
            mp.setOption(p,"soundtouch",1);
            mp.setOption(p,"subtitle",1);
            // The upstream 31 fps threshold otherwise discards non-reference frames
            // even with spare decoder capacity. Still drop genuinely late frames.
            mp.setOption(p,"max-fps",120);
            mp.setOption(p,"framedrop",1);
            mp.setOption(p,"packet-buffering",1);
            BufferPlan.NativeQueue queue = plan.ijkQueue(options.getMultiplier());
            mp.setOption(p,"max-buffer-size",queue.getBytes());
            mp.setOption(p,"first-high-water-mark-ms",queue.getFirst());
            mp.setOption(p,"next-high-water-mark-ms",queue.getNext());
            mp.setOption(p,"last-high-water-mark-ms",queue.getLast());
            mp.setOption(p,"infbuf",0);
            mp.setOption(f,"reconnect",1);
            mp.setOption(f,"reconnect_streamed",1);
            mp.setOption(f,"reconnect_at_eof",1);
            mp.setOption(f,"reconnect_delay_max",5);
            mp.setOption(f,"probesize",live ? 524288L : 2097152L);
            mp.setOption(f,"analyzeduration",live ? 800000L : 1500000L);
            mp.setOption(f,"fflags","fastseek");
            mp.setOption(f,"http-detect-range-support",1);
            mp.setOption(f,"timeout",plan.getWeak() ? 25000000L : 14000000L);
            mp.setOption(f,"rw_timeout",plan.getWeak() ? 25000000L : 14000000L);
            if (plan.getWeak()) mp.setOption(f,"dns_cache_clear",1);
            mp.setVolume(volume,volume);
            mp.setSpeed(parameters.speed);
            mp.setOnPreparedListener(sender -> {
                if (core != sender || released) return;
                prepared = true;
                duration = !live && mp.getDuration() > 0 ? mp.getDuration() : C.TIME_UNSET;
                dimensions(mp);
                nominalRate = sourceRate(mp);
                populateTracks(mp);
                playback = STATE_READY;
                if (position > 0 && duration > 0 && position < duration) {
                    seeking = true;
                    mp.seekTo(position);
                }
                runIfReady();
                invalidateState();
            });
            mp.setOnVideoSizeChangedListener((sender,w,h,sn,sd) -> {
                if (core == sender) { dimensions(mp); invalidateState(); }
            });
            mp.setOnInfoListener((sender,what,extra) -> {
                if (core != sender || released) return true;
                if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START || what == IMediaPlayer.MEDIA_INFO_VIDEO_SEEK_RENDERING_START) {
                    firstFrame = true;
                    rendered++;
                }
                if (prepared && playback != STATE_ENDED) {
                    if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_START) playback = STATE_BUFFERING;
                    if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_END || what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START ||
                            what == IMediaPlayer.MEDIA_INFO_VIDEO_SEEK_RENDERING_START)
                        playback = STATE_READY;
                }
                invalidateState();
                firstFrame = false;
                return true;
            });
            mp.setOnSeekCompleteListener(sender -> {
                if (core != sender || released) return;
                seeking = false;
                position = mp.getCurrentPosition();
                if (prepared) playback = STATE_READY;
                invalidateState();
            });
            mp.setOnCompletionListener(sender -> {
                if (core != sender || released || error != null) return;
                if (duration > 0) position = duration;
                playback = STATE_ENDED;
                seeking = false;
                abandon();
                invalidateState();
            });
            mp.setOnTimedTextListener((sender,text) -> {
                if (core != sender || released) return;
                cues = text == null || text.getText() == null ? CueGroup.EMPTY_TIME_ZERO :
                    new CueGroup(Collections.singletonList(new Cue.Builder().setText(text.getText()).build()),clock() * 1000);
                invalidateState();
            });
            mp.setOnErrorListener((sender,what,extra) -> {
                if (core == sender) fail("IJK " + what + "/" + extra, PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
                return true;
            });
            String url = (item.localConfiguration != null && item.localConfiguration.uri != null)
                ? item.localConfiguration.uri.toString() : play.getEpisode().getUrl();
            String path = Uri.parse(url).getPath();
            boolean playlist = path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
            boolean liveProtocol = url.startsWith("rtsp://") || url.startsWith("rtmp://") || url.startsWith("rtmps://");
            if (playlist || liveProtocol) {
                if (url.startsWith("rtsp://")) mp.setOption(f,"rtsp_transport","tcp");
                String agent = options.getAgent();
                for (Map.Entry<String,String> row : play.getHeaders().entrySet()) {
                    if ("User-Agent".equalsIgnoreCase(row.getKey()) && !row.getValue().contains("\n") && !row.getValue().contains("\r")) agent = row.getValue();
                    if ("Referer".equalsIgnoreCase(row.getKey()) && !row.getValue().contains("\n") && !row.getValue().contains("\r"))
                        mp.setOption(f,"referer",row.getValue());
                }
                if (!agent.isEmpty()) mp.setOption(f,"user_agent",agent);
                mp.setOption(f,"protocol_whitelist","http,https,tcp,tls,crypto,udp,rtp,rtsp,rtmp,rtmps,httpproxy");
                // Set verification even for plain HTTP: a redirect, manifest,
                // key or media segment may independently switch to HTTPS.
                mp.setOption(f,"tls_verify",1);
                prepareNetwork(mp,url,hardware && !play.getAudio());
                invalidateState();
                return;
            } else {
                input = new IjkInput(factory,Uri.parse(url));
                mp.setDataSource(input);
            }
            prepareOutput(mp,hardware && !play.getAudio());
            invalidateState();
        } catch (LinkageError e) {
            fail("IJK unavailable",PlaybackException.ERROR_CODE_DECODER_INIT_FAILED);
        } catch (Exception e) {
            fail("IJK open",PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
        }
    }
    // C2 can consume the first key frame while a temporary output is attached.
    // Bind once before prepare and never replay an old request on a replacement player.
    private void prepareOutput(IjkMediaPlayer mp, boolean video) {
        if (!video || (target != null && target.isValid())) {
            mp.prepareAsync();
            return;
        }
        awaitingSurface = new Runnable() {
            @Override public void run() {
                if (awaitingSurface != this || core != mp || released) return;
                awaitingSurface = null;
                outputHandler.removeCallbacks(this);
                try {
                    // A backgrounded session still needs audio, even if the view never attaches.
                    if (target == null || !target.isValid()) {
                        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,"mediacodec-avc",0);
                        mp.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,"mediacodec-hevc",0);
                    }
                    mp.prepareAsync();
                } catch (RuntimeException ex) {
                    fail("IJK output",PlaybackException.ERROR_CODE_DECODING_FAILED);
                }
            }
        };
        outputHandler.postDelayed(awaitingSurface,1200);
    }

    private void prepareNetwork(IjkMediaPlayer mp, String url, boolean video) {
        java.util.concurrent.Executor main = ContextCompat.getMainExecutor(context);
        java.util.concurrent.ForkJoinPool.commonPool().execute(() -> {
            final String roots;
            try { roots = IjkTrust.bundle(context); }
            catch (Exception ex) {
                main.execute(() -> {
                    if (core == mp && !released) fail("IJK trust",PlaybackException.ERROR_CODE_IO_NO_PERMISSION);
                });
                return;
            }
            main.execute(() -> {
                if (core != mp || released) return;
                try {
                    mp.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT,"ca_file",roots);
                    mp.setDataSource(url);
                    prepareOutput(mp,video);
                } catch (Exception ex) { fail("IJK open",PlaybackException.ERROR_CODE_IO_UNSPECIFIED); }
            });
        });
    }
    private void dimensions(IjkMediaPlayer mp) {
        int w = mp.getVideoWidth(), h = mp.getVideoHeight();
        if (w > 0 && h > 0) video = new VideoSize(w,h,mp.getVideoSarNum() > 0 && mp.getVideoSarDen() > 0 ?
            (float) mp.getVideoSarNum() / mp.getVideoSarDen() : 1f);
    }
    private void populateTracks(IjkMediaPlayer mp) {
        List<Tracks.Group> groups = new ArrayList<>();
        try {
            IjkTrackInfo[] available = mp.getTrackInfo();
            if (available != null) for (int i=0; i<available.length; i++) {
                IjkTrackInfo t = available[i];
                if (t == null) continue;
                int type = t.getTrackType();
                String mime;
                String label = t.getInfoInline();
                if (type == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) mime = MimeTypes.AUDIO_UNKNOWN;
                else if (type == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO) mime = MimeTypes.VIDEO_UNKNOWN;
                else if (type == ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT || type == ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE)
                    mime = MimeTypes.APPLICATION_SUBRIP;
                else continue;
                Format fmt = new Format.Builder().setId(i).setLanguage(t.getLanguage()).setLabel(label).setSampleMimeType(mime)
                    .setWidth(type == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO ? video.width : -1)
                    .setHeight(type == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO ? video.height : -1).build();
                groups.add(new Tracks.Group(new TrackGroup(Integer.toString(i),fmt),false,new int[]{C.FORMAT_HANDLED},
                    new boolean[]{mp.getSelectedTrack(type) == i}));
            }
        } catch (RuntimeException ignored) { /* Older codecs may omit stream metadata. */ }
        tracks = new Tracks(groups);
    }
    public String decoder() {
        if (core == null || !prepared) return "等待解码";
        return core.getVideoDecoder() == IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC ? "MediaCodec 硬解" : "FFmpeg 软解";
    }
    private static float sourceRate(IjkMediaPlayer mp) {
        try {
            IjkMediaMeta data = mp.getMediaInfo().mMeta;
            IjkMediaMeta.IjkStreamMeta video = data == null ? null : data.mVideoStream;
            if (video != null && video.mFpsNum > 0 && video.mFpsDen > 0)
                return (float) video.mFpsNum / video.mFpsDen;
        } catch (RuntimeException invalid) { /* Unavailable or malformed optional frame rate. */ }
        return 0;
    }
    public float sourceFps() { return nominalRate; }
    public long bitrate() { return core == null || !prepared ? 0 : core.getBitRate(); }
    public boolean hasVideoOutput() { return target != null && target.isValid() && rendered > 0; }
    public float fps() { return core == null || !prepared ? 0 : core.getVideoOutputFramesPerSecond(); }
    public long renderedEvents() { return rendered; }
    private void fail(String message, int code) {
        if (released) return;
        // Retain the user's play/pause intent until recovery, like ExoPlayer.
        error = new PlaybackException(message,input == null ? null : input.lastFailure(),code);
        playback = STATE_IDLE;
        disposeCore();
        invalidateState();
    }
    private long clock() {
        IjkMediaPlayer mp = core;
        if (!prepared || mp == null || seeking || playback == STATE_ENDED) return position;
        try { position = Math.max(0,mp.getCurrentPosition()); } catch (IllegalStateException ignored) {}
        return position;
    }
    private long buffered() {
        IjkMediaPlayer mp = core;
        return !prepared || mp == null ? 0L : Math.max(0,Math.max(mp.getVideoCachedDuration(),mp.getAudioCachedDuration()));
    }
    @Override protected State getState() {
        State.Builder builder = new State.Builder().setAvailableCommands(COMMANDS).setPlayWhenReady(requested,PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playback).setPlayerError(error).setIsLoading(playback == STATE_BUFFERING)
            .setVolume(volume).setPlaybackParameters(parameters).setTrackSelectionParameters(selection)
            .setVideoSize(video).setNewlyRenderedFirstFrame(firstFrame).setCurrentCues(cues);
        if (media != null) {
            MediaItemData item = new MediaItemData.Builder(uid).setMediaItem(media).setMediaMetadata(media.mediaMetadata)
                .setDurationUs(duration > 0 ? duration * 1000 : C.TIME_UNSET).setIsSeekable(!live && duration > 0)
                .setIsDynamic(live).setTracks(tracks).build();
            builder.setPlaylist(Collections.singletonList(item)).setCurrentMediaItemIndex(0)
                .setContentPositionMs(this::clock).setContentBufferedPositionMs(() -> clock() + buffered())
                .setTotalBufferedDurationMs(this::buffered);
        }
        return builder.build();
    }
    private static ListenableFuture<?> done() { return Futures.immediateVoidFuture(); }
    @Override protected ListenableFuture<?> handleSetPlayWhenReady(boolean value) {
        requested = value;
        if (!value) {
            abandon();
            if (prepared && core != null) core.pause();
        } else if (reconfigureOnPlay != null) {
            final Runnable change = reconfigureOnPlay;
            final IjkMediaPlayer previous = core;
            // Leave SimpleBasePlayer's state transition before detaching the
            // session. A pause, replacement, stop or release invalidates this work.
            new Handler(getApplicationLooper()).post(() -> {
                if (released || !requested || core != previous || change != reconfigureOnPlay) return;
                reconfigureOnPlay = null;
                change.run();
            });
        } else runIfReady();
        return done();
    }
    @Override protected ListenableFuture<?> handleSeek(int index, long positionMs, int command) {
        if (live) return done();
        position = Math.max(0, positionMs);
        if (prepared && core != null) {
            seeking = true;
            core.seekTo(position);
            if (playback == STATE_ENDED) { playback = STATE_READY; runIfReady(); }
        }
        return done();
    }
    @Override protected ListenableFuture<?> handleSetVolume(float value) {
        volume = value;
        if (core != null) core.setVolume(volume,volume);
        return done();
    }
    @Override protected ListenableFuture<?> handleSetPlaybackParameters(PlaybackParameters value) {
        parameters = value;
        if (core != null) core.setSpeed(value.speed);
        return done();
    }
    @Override protected ListenableFuture<?> handleSetTrackSelectionParameters(TrackSelectionParameters value) {
        selection = value;
        if (core == null || !prepared) return done();
        try {
            for (TrackSelectionOverride override : value.overrides.values()) {
                if (!override.trackIndices.isEmpty()) core.selectTrack(Integer.parseInt(override.mediaTrackGroup.id));
            }
            if (value.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                int text = core.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT);
                if (text >= 0) core.deselectTrack(text);
                cues = CueGroup.EMPTY_TIME_ZERO;
            }
            populateTracks(core);
        } catch (IllegalArgumentException e) { return Futures.immediateFailedFuture(e); }
        return done();
    }

    private void bind(Surface next) {
        if (next != null && !next.isValid()) next = null;
        if (target == next) return;
        target = next;
        if (core != null && !released) core.setSurface(next);
        if (next != null && awaitingSurface != null) awaitingSurface.run();
    }
    private void detach() {
        if (holder != null) holder.removeCallback(this);
        if (texture != null && texture.getSurfaceTextureListener() == this) texture.setSurfaceTextureListener(null);
        holder = null;
        texture = null;
        output = null;
        bind(null);
        if (textureSurface != null) { textureSurface.release(); textureSurface = null; }
    }
    @Override protected ListenableFuture<?> handleSetVideoOutput(Object next) {
        detach();
        output = next;
        if (next instanceof Surface) bind((Surface)next);
        else if (next instanceof TextureView) {
            texture = (TextureView) next;
            texture.setSurfaceTextureListener(this);
            if (texture.isAvailable() && texture.getSurfaceTexture() != null)
                onSurfaceTextureAvailable(texture.getSurfaceTexture(), texture.getWidth(), texture.getHeight());
        } else {
            holder = next instanceof SurfaceView ? ((SurfaceView) next).getHolder() : (SurfaceHolder)next;
            if (holder != null) {
                holder.addCallback(this);
                if (holder.getSurface().isValid()) bind(holder.getSurface());
            }
        }
        return done();
    }
    @Override protected ListenableFuture<?> handleClearVideoOutput(Object previous) {
        if (previous == null || previous == output) detach();
        return done();
    }
    @Override public void surfaceCreated(SurfaceHolder h) { if (holder == h) bind(h.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder h,int format,int width,int height) { if (holder == h) bind(h.getSurface()); }
    @Override public void surfaceDestroyed(SurfaceHolder h) { if (holder == h) bind(null); }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture surface,int width,int height) {
        if (textureSurface != null) textureSurface.release();
        textureSurface = new Surface(surface);
        bind(textureSurface);
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
        bind(null);
        if (textureSurface != null) textureSurface.release();
        textureSurface = null;
        return true;
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s,int width,int height) {}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture s) {}
    private void disposeCore() {
        if (awaitingSurface != null) outputHandler.removeCallbacks(awaitingSurface);
        awaitingSurface = null;
        reconfigureOnPlay = null;
        nominalRate = 0;
        IjkMediaPlayer old = core;
        IjkInput source = input;
        input = null;
        core = null;
        abandon();
        prepared = false;
        seeking = false;
        if (source != null) source.cancel();
        if (old != null) {
            old.setSurface(null);
            RELEASES.execute(() -> {
                try { old.release(); }
                finally { if (source != null) try { source.close(); } catch (java.io.IOException ignored) {} }
            });
        }
    }
    @Override protected ListenableFuture<?> handleStop() {
        disposeCore();
        playback = STATE_IDLE;
        requested = false;
        error = null;
        media = null;
        return done();
    }
    @Override protected ListenableFuture<?> handleRelease() {
        if (!released) {
            detach();
            released = true;
            disposeCore();
            context.unregisterReceiver(noisy);
        }
        return done();
    }
}
