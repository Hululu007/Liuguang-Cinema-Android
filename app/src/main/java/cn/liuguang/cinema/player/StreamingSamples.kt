package cn.liuguang.cinema.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** DefaultBandwidthMeter reports at response boundaries. A long MP4 can go
 * minutes without one, so add wall-clock windows only for sustained network
 * reads. Parallel audio and video share the same clock. Ignore cache and gaps. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class StreamingSamples : TransferListener {
    private val window = TransferWindow()
    private val clock get() = android.os.SystemClock.elapsedRealtime()
    fun latest(now: Long) = window.latest(now)
    fun reset() = window.reset(clock)

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (isNetwork) window.start(clock)
    }
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (isNetwork && bytesTransferred > 0) window.bytes(clock,bytesTransferred)
    }
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (isNetwork) window.end()
    }

    fun attach(factory: DataSource.Factory) = DataSource.Factory {
        factory.createDataSource().apply { addTransferListener(this@StreamingSamples) }
    }
}

internal class TransferWindow {
    private var open = 0
    private var since = 0L
    private var total = 0L
    private var last = -1L
    private var meter = DeliveryMeter()
    @Synchronized fun reset(now: Long) {
        since = now
        last = -1L
        total = 0
    }
    @Synchronized fun start(now: Long) {
        if (open++ == 0) { since = now; total = 0 }
    }
    @Synchronized fun end() {
        if (open > 0) open--
    }
    @Synchronized fun bytes(now: Long, bytes: Int) {
        if (open == 0 || bytes <= 0) return
        total += bytes
        val span = now - since
        if (span < 1050) return
        // The player also stops reading when its queue is full. A long gap
        // in those callbacks is not a measurement of network capacity.
        if (span <= 3500) {
            if (last < 0 || now - last > 4500) meter = DeliveryMeter()
            meter.record(now,total,span.toInt())
            last = now
        }
        total = 0
        since = now
    }
    @Synchronized fun latest(now: Long): DeliveryMeter.Reading? =
        if (last >= 0 && now - last in 0..2600) meter.read(now) else null
}
