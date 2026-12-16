package cn.liuguang.cinema.ui

import android.content.Context
import android.os.*
import androidx.annotation.RequiresApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.Player
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

/** Playback haptics are armed only by importing a local track for this episode. */
internal class MovieMotor(context: Context) {
    @Suppress("DEPRECATION")
    private val motor = if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else context.getSystemService(Vibrator::class.java)
    val available = motor?.hasVibrator() == true
    private val envelopes = available && Build.VERSION.SDK_INT >= 36 && runCatching { motor!!.areEnvelopeEffectsSupported() }.getOrDefault(false)
    private val amplitude = available && motor!!.hasAmplitudeControl()
    val mode = when {
        !available -> "设备未提供振动器"
        envelopes -> "强度与锐度曲线"
        amplitude -> "强度曲线"
        else -> "短脉冲"
    }
    private var last = -10_000L
    private var activeUntil = 0L

    @RequiresApi(36)
    private fun envelope(cue: HapticCue, length: Int, strength: Float): VibrationEffect? {
        if (!envelopes || cue.duration == 0) return null
        val info = motor!!.envelopeEffectInfo
        val min = info.minControlPointDurationMillis.coerceAtLeast(20)
        val count = minOf(info.maxSize,16,(length/min).toInt())
        if (count < 2 || length > info.maxDurationMillis) return null
        val builder = VibrationEffect.BasicEnvelopeBuilder().setInitialSharpness(cue.points.first().sharpness)
        for (i in 1..count) {
            val p = cue.sample(cue.duration.toFloat()*i/count)
            val dt = (length*i/count-length*(i-1)/count).toLong()
            if (dt !in min..info.maxControlPointDurationMillis) return null
            builder.addControlPoint(if (i == count) 0f else strength*p.amplitude,p.sharpness,dt)
        }
        return builder.build()
    }

    private fun waveform(cue: HapticCue, length: Int,strength: Float): VibrationEffect {
        if (!amplitude) return VibrationEffect.createOneShot(18,VibrationEffect.DEFAULT_AMPLITUDE)
        if (cue.duration == 0) return VibrationEffect.createOneShot(22,(cue.points.first().amplitude*strength*255).roundToInt().coerceIn(1,255))
        val n = (length/14).coerceIn(1,64)
        val time = LongArray(n) { ((it+1)*length/n-it*length/n).toLong() }
        val values = IntArray(n) { (cue.sample(cue.duration*(it+.5f)/n).amplitude*strength*255).roundToInt().coerceIn(0,255) }
        return VibrationEffect.createWaveform(time,values,-1)
    }
    fun play(cue: HapticCue, speed: Float, amount: Float): Boolean {
        val actuator = motor ?: return false
        val now = SystemClock.elapsedRealtime()
        if (!available || amount <= 0 || cue.points.none { it.amplitude > 0f }) return false
        // Bound duty cycle and suppress bursts after a seek or with very dense input.
        val length = cue.length(speed)
        if (now - last < 95 || now < activeUntil+35) return false
        val strength = amount.coerceIn(.1f,.88f)
        val effect = if (Build.VERSION.SDK_INT >= 36 && envelopes) runCatching { envelope(cue,length,strength) }.getOrNull() else null
        return runCatching {
            val value = effect ?: waveform(cue,length,strength)
            if (Build.VERSION.SDK_INT >= 33) actuator.vibrate(value,VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_MEDIA).build())
            else actuator.vibrate(value)
            last = now
            activeUntil = now + if (amplitude || effect != null) length.toLong() else 18L
            true
        }.getOrDefault(false)
    }
    fun stop() {
        if (activeUntil > 0) runCatching { motor?.cancel() }
        activeUntil = 0
    }
}

@Composable internal fun FollowHaptics(state: Overlay, episode: String, visible: Boolean) {
    val score = state.hapticScore ?: return
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val player = state.player
    val motor = state.motor
    if (!visible || !motor.available || state.hapticEpisode != episode || state.hapticStrength <= 0f ||
        lifecycle != Lifecycle.State.RESUMED) return
    var changed by remember(player) { mutableIntStateOf(0) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY,Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    motor.stop()
                    changed++
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener); motor.stop() }
    }
    LaunchedEffect(score,player,changed,episode,state.hapticStrength) {
        if (!player.isPlaying) return@LaunchedEffect
        val speed = player.playbackParameters.speed.coerceIn(.25f,3f)
        var i = score.next(player.currentPosition - 30)
        try {
            while (isActive && i < score.cues.size && player.isPlaying && state.engine.current?.historyKey == episode) {
                val cue = score.cues[i]
                val pos = player.currentPosition
                val until = cue.at - pos
                if (until > 2) {
                    delay((until/speed).toLong().coerceIn(4,350))
                } else {
                    if (until >= -70*speed) motor.play(cue,speed,state.hapticStrength)
                    i = if (until < -350) maxOf(i+1,score.next(pos)) else i+1
                }
            }
        } finally { if (!isActive) motor.stop() }
    }
}

@Composable internal fun HapticOptions(state: Overlay, launch: (String) -> Unit) {
    val motor = state.motor
    if (!motor.available) { Hint(motor.mode); return }
    val score = state.hapticScore
    Text("${motor.mode} · 仅本集前台播放时生效",color = palette.onSurfaceVariant,style = typography.bodyMedium)
    Text("选择与视频配套的 HE 1.0 文件。暂停、切集或进入画中画时震感会停止。",style = typography.bodyMedium)
    Tags(listOf("关闭","轻柔","标准","强烈"),listOf(0f,.28f,.54f,.82f).indexOf(state.hapticStrength)) {
        motor.stop()
        state.hapticStrength = listOf(0f,.28f,.54f,.82f)[it]
        if (it != 0) motor.play(HapticCue(0,0,listOf(HapticPoint(0,1f,.55f))),1f,state.hapticStrength)
    }
    Action(if (score == null) "导入震感轨道" else "替换轨道",Icons.Outlined.Vibration,true) { launch("震感轨道") }
    if (score != null) {
        Entry("卸载本集震感","共 ${score.cues.size} 段",Icons.Outlined.DeleteOutline) {
            motor.stop()
            state.hapticScore = null
            state.hapticEpisode = ""
        }
    }
}
