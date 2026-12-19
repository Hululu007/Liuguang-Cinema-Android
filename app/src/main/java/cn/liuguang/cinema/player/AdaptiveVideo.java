package cn.liuguang.cinema.player;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.source.chunk.MediaChunk;
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.upstream.BandwidthMeter;
import com.google.common.collect.ImmutableList;
import java.util.List;

/** Preserve Media3 checkpoint allocation, exclusions, TTFB, live edge and manual overrides. */
@UnstableApi
final class AdaptiveVideo extends AdaptiveTrackSelection {
    /** Each request belongs to one loaded graph. The playback thread may only
     * read the current request and report exclusions to the application thread. */
    static final class Request {
        final TrackGroup group;
        final int track;
        final String representation;
        final Runnable rejected;
        Request(TrackGroup group, int track, String representation, Runnable rejected) {
            this.representation = representation;
            this.group = group;
            this.track = track;
            this.rejected = rejected;
        }
        boolean automatic() { return group == null && representation == null; }
        // MergingMediaSource prefixes the first (video) child in the
        // selection group. The output format retains the bare manifest id.
        boolean matches(String id) {
            return representation != null && id != null &&
                    (representation.equals(id) || id.startsWith("0:") &&
                     id.length() == representation.length() + 2 && id.endsWith(representation));
        }
    }
    static final class Control {
        volatile Request request;
    }

    static final class Factory extends AdaptiveTrackSelection.Factory {
        private final BufferPlan plan;
        private final Control control;
        Factory(BufferPlan plan, Control control) {
            this.plan = plan;
            this.control = control;
        }

        @Override
        protected AdaptiveTrackSelection createAdaptiveTrackSelection(
                TrackGroup group, int[] tracks, int type, BandwidthMeter meter,
                ImmutableList<AdaptationCheckpoint> checkpoints) {
            if (group.type != C.TRACK_TYPE_VIDEO) {
                return super.createAdaptiveTrackSelection(group, tracks, type, meter, checkpoints);
            }
            return new AdaptiveVideo(group, tracks, type, meter, checkpoints, plan, control);
        }
    }

    private final BandwidthMeter meter;
    private final QualityMargin margin;
    private final Control control;
    private Request trimmed;
    private Request rejected;
    private float factor = 1f;
    private float speed = 1f;

    private AdaptiveVideo(TrackGroup group, int[] tracks, int type, BandwidthMeter meter,
                          List<AdaptationCheckpoint> checkpoints, BufferPlan plan, Control control) {
        super(group, tracks, type, meter,
                plan.getLive() ? 3200 : plan.getWeak() ? 11500 : 6200,
                plan.getLive() ? 9500 : plan.getWeak() ? 17500 : 22000,
                plan.getLive() ? 12000 : 22500, DEFAULT_MAX_WIDTH_TO_DISCARD,
                DEFAULT_MAX_HEIGHT_TO_DISCARD, plan.getFraction(),
                DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE, checkpoints, Clock.DEFAULT);
        this.meter = meter;
        this.control = control;
        margin = new QualityMargin(plan.getWeak(), plan.getLive());
    }

    @Override public void onPlaybackSpeed(float speed) {
        super.onPlaybackSpeed(speed);
        this.speed = speed;
    }

    @Override public void onRebuffer() {
        super.onRebuffer();
        margin.rebuffer(Clock.DEFAULT.elapsedRealtime());
    }

    @Override public void updateSelectedTrack(long positionUs, long bufferedUs, long availableUs,
            List<? extends MediaChunk> queue, MediaChunkIterator[] iterators) {
        factor = margin.factor(Clock.DEFAULT.elapsedRealtime(), meter.getBitrateEstimate(),
                (long) (bufferedUs / (1000f * speed)), meter.getTimeToFirstByteEstimateUs());
        super.updateSelectedTrack(positionUs, bufferedUs, availableUs, queue, iterators);
    }

    private void reject(Request request) {
        if (request != rejected) {
            rejected = request;
            request.rejected.run();
        }
    }

    private int pin(Request request) {
        if (request == null || request.automatic() || request == rejected) return C.INDEX_UNSET;
        int selected = C.INDEX_UNSET;
        if (request.representation != null) {
            // A preselected DASH rendition is known before Media3 builds the
            // TrackGroup. Use the MPD id, never the sorted bitrate position.
            for (int i = 0; i < length(); ++i) {
                if (request.matches(getFormat(i).id)) {
                    selected = i;
                    break;
                }
            }
            if (selected == C.INDEX_UNSET) reject(request);
        } else if (getTrackGroup().equals(request.group)) {
            selected = indexOf(request.track);
            if (selected == C.INDEX_UNSET) reject(request);
        } else return C.INDEX_UNSET;
        if (selected != C.INDEX_UNSET && isTrackExcluded(selected, Clock.DEFAULT.elapsedRealtime())) {
            reject(request);
            return C.INDEX_UNSET;
        }
        return selected;
    }

    @Override public int getSelectedIndex() {
        int manual = pin(control.request);
        return manual == C.INDEX_UNSET ? super.getSelectedIndex() : manual;
    }

    @Override public int getSelectionReason() {
        return pin(control.request) == C.INDEX_UNSET ? super.getSelectionReason() : C.SELECTION_REASON_MANUAL;
    }

    @Override public boolean excludeTrack(int index, long durationMs) {
        Request request = control.request;
        boolean manual = pin(request) == index;
        boolean excluded = super.excludeTrack(index, durationMs);
        if (excluded && request != null && (manual || request.automatic())) reject(request);
        return excluded;
    }

    @Override public int evaluateQueueSize(long positionUs, List<? extends MediaChunk> queue) {
        Request request = control.request;
        int index = pin(request);
        if (index == C.INDEX_UNSET) return super.evaluateQueueSize(positionUs, queue);
        // Keep samples already feeding the decoder. Replace only the unread tail
        // once, at a real chunk boundary. On a slow link keep extra headroom.
        // A pin supplied before prepare has no previous rendition to
        // replace. Never trim the fresh startup queue.
        if (request.representation != null || trimmed == request || queue.size() < 2) return queue.size();
        Format target = getFormat(index);
        long keepUs = handoverUs(queue.get(0).trackFormat.bitrate, target.bitrate,
                meter.getBitrateEstimate(), meter.getTimeToFirstByteEstimateUs(), speed);
        for (int i = 1; i < queue.size(); i++) {
            MediaChunk chunk = queue.get(i);
            if (chunk.startTimeUs < positionUs + keepUs) continue;
            if (!sameRendition(target, chunk.trackFormat)) {
                trimmed = request;
                return i;
            }
        }
        return queue.size();
    }

    // Preserve a playout reserve while the next CDN supplies the index,
    // the first segment and the following segment. A speed change affects
    // the amount of media, not the network time needed for these reads.
    static long handoverUs(int currentRate, int targetRate, long bandwidth, long ttfbUs, float speed) {
        boolean higher = currentRate <= 0 || targetRate <= 0 || targetRate > currentRate;
        boolean ample = targetRate > 0 && bandwidth >= targetRate * speed * 1.6f;
        long base = higher ? (ample ? 4_500_000L : 7_000_000L) : (ample ? 2_000_000L : 3_500_000L);
        // A cold meter returns C.TIME_UNSET, one tick above Long.MIN_VALUE.
        // Subtracting the allowance before clamping would wrap the reserve negative.
        long latency = Math.min(1_500_000L, Math.max(200_000L, ttfbUs)) - 200_000L;
        return (long) (speed * Math.min(10_000_000L, base + latency * 3));
    }

    static boolean sameRendition(Format target, Format sample) {
        if (target.equals(sample)) return true;
        // The merged period uses a child-prefixed format in the selector
        // and the original manifest format in the chunk queue.
        return target.id != null && sample.id != null && target.id.startsWith("0:lgv") &&
                target.id.length() == sample.id.length() + 2 && target.id.endsWith(sample.id) &&
                target.height == sample.height && target.width == sample.width &&
                target.bitrate == sample.bitrate && java.util.Objects.equals(target.codecs, sample.codecs);
    }

    @Override protected boolean canSelectFormat(Format format, int bitrate, long effective) {
        return super.canSelectFormat(format, bitrate, (long) (effective * factor));
    }
}
