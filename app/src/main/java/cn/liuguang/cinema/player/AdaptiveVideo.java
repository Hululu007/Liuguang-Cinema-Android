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
    static final class Factory extends AdaptiveTrackSelection.Factory {
        private final BufferPlan plan;
        Factory(BufferPlan plan) { this.plan = plan; }

        @Override
        protected AdaptiveTrackSelection createAdaptiveTrackSelection(
                TrackGroup group, int[] tracks, int type, BandwidthMeter meter,
                ImmutableList<AdaptationCheckpoint> checkpoints) {
            if (group.type != C.TRACK_TYPE_VIDEO) {
                return super.createAdaptiveTrackSelection(group, tracks, type, meter, checkpoints);
            }
            return new AdaptiveVideo(group, tracks, type, meter, checkpoints, plan);
        }
    }

    private final BandwidthMeter meter;
    private final QualityMargin margin;
    private float factor = 1f;
    private float speed = 1f;

    private AdaptiveVideo(TrackGroup group, int[] tracks, int type, BandwidthMeter meter,
                          List<AdaptationCheckpoint> checkpoints, BufferPlan plan) {
        super(group, tracks, type, meter,
                plan.getLive() ? 3200 : plan.getWeak() ? 11500 : 6200,
                plan.getLive() ? 9500 : plan.getWeak() ? 17500 : 22000,
                plan.getLive() ? 12000 : 22500, DEFAULT_MAX_WIDTH_TO_DISCARD,
                DEFAULT_MAX_HEIGHT_TO_DISCARD, plan.getFraction(),
                DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE, checkpoints, Clock.DEFAULT);
        this.meter = meter;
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

    @Override protected boolean canSelectFormat(Format format, int bitrate, long effective) {
        return super.canSelectFormat(format, bitrate, (long) (effective * factor));
    }
}
