package cn.liuguang.cinema.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import androidx.media3.common.Player
import kotlinx.coroutines.*

/** Both EXO and IJK expose the Media3 clock. Never advance while it is paused.
 * Measurement uses a separate paint on the worker. The main thread draws a bounded time slice. */
internal class DanmakuView(context: Context, private val report: (String)->Unit): View(context) {
    private val drawing = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private var player: Player? = null
    private var input = emptyList<TimedText.Cue>()
    private var style = DanmakuStyle()
    private var rules = CommentRules()
    private var plan: DanmakuPlan? = null
    private var building: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val density = resources.displayMetrics.density
    private val events = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { invalidate() }
    }

    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun configure(source: Player, cues: List<TimedText.Cue>, font: Typeface?, next: DanmakuStyle,
                  textScale: Float, filter: CommentRules) {
        if (player !== source) {
            player?.removeListener(events)
            player=source
            if (isAttachedToWindow) source.addListener(events)
        }
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, next.size*textScale,resources.displayMetrics)
        val discard = input !== cues || rules != filter
        val measure = discard || style.layoutKey()!=next.layoutKey() || drawing.textSize!=px || drawing.typeface!=font
        drawing.typeface=font
        drawing.textSize=px
        drawing.isFakeBoldText=next.bold
        input=cues
        style=next
        rules=filter
        if (discard) plan=null
        if (measure) arrange()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        player?.addListener(events)
        arrange()
    }
    override fun onDetachedFromWindow() {
        player?.removeListener(events)
        building?.cancel()
        plan=null
        super.onDetachedFromWindow()
    }
    fun release() {
        player?.removeListener(events)
        player=null
        building?.cancel()
        scope.cancel()
        plan=null
    }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        plan=null
        arrange()
    }

    private fun arrange() {
        building?.cancel()
        if (!isAttachedToWindow || width<=0 || height<=0 || input.isEmpty()) return
        val w=width
        val h=height
        val text=Paint(drawing).apply { textScaleX=1f }
        val lineHeight=maxOf(text.textSize*1.32f*style.spacing,text.descent()-text.ascent()+density*2)
        val cues=input
        val filter=rules
        val layout=style
        building=scope.launch {
            val result=try {
                withContext(Dispatchers.Default) {
                    val visible=filter.apply(cues)
                    ensureActive()
                    DanmakuPlan.build(visible,layout,w,h,lineHeight,density) { text.measureText(it) }
                }
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                ensureActive()
                plan=null
                invalidate()
                report(when (ex) {
                    is com.google.re2j.PatternSyntaxException -> "屏蔽正则无效，请在屏蔽页删除后重新添加"
                    is cn.liuguang.cinema.data.UserProblem -> ex.message ?: "请检查屏蔽规则"
                    else -> "暂时无法排版弹幕，视频可继续播放"
                })
                return@launch
            }
            ensureActive()
            plan=result
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val playback=player ?: return
        val mapped=plan ?: return
        if (mapped.rows.isEmpty()) return
        val now=style.stamp(playback.currentPosition)
        val last=mapped.lastAt(now)
        var moving=false
        var nextChange=if (last<mapped.rows.lastIndex) mapped.rows[last+1].cue.start else Long.MAX_VALUE
        if (style.shadow) drawing.setShadowLayer(1.7f*density,0f,.65f*density,Color.BLACK)
        else drawing.clearShadowLayer()
        val baseline=(mapped.lineHeight-drawing.descent()-drawing.ascent())*.5f
        for (i in last downTo 0) {
            val line=mapped.rows[i]
            if (now-line.cue.start>=mapped.maxDuration) break
            if (now>=line.end) continue
            if (line.pinned) nextChange=minOf(nextChange,line.end) else moving=true
            val fit=if (line.pinned && line.width>width) width/line.width else 1f
            drawing.textScaleX=fit
            val placement=line.placement
            val x: Float
            val y: Float
            val alpha: Int
            if (placement!=null) {
                val motion=line.cue.motion
                val elapsed=now-line.cue.start
                alpha=(style.alpha*motion.alpha(elapsed,line.duration)).toInt()
                if (alpha<=0) continue
                val fraction=motion.fraction(elapsed)
                canvas.save()
                canvas.translate(placement.centerX(fraction),placement.centerY(fraction))
                canvas.rotate(motion.rotation)
                canvas.scale(placement.scale,placement.scale)
                x=-line.width*.5f
                y=baseline-mapped.lineHeight*.5f
            } else {
                x=if (fit<1f) 0f else line.x(width,now)
                y=baseline+line.row*mapped.lineHeight
                alpha=style.alpha
            }
            if (style.outline) {
                drawing.style=Paint.Style.STROKE
                drawing.strokeWidth=(drawing.textSize/18*style.stroke).coerceAtLeast(1f)
                drawing.color=Color.BLACK
                drawing.alpha=alpha*4/5
                canvas.drawText(line.cue.text,x,y,drawing)
            }
            drawing.style=Paint.Style.FILL
            drawing.color=style.tint(line.cue.color)
            drawing.alpha=alpha
            canvas.drawText(line.cue.text,x,y,drawing)
            if (placement!=null) canvas.restore()
        }
        drawing.textScaleX=1f
        if (!playback.isPlaying || !isShown) return
        if (moving) postInvalidateOnAnimation()
        else if (nextChange!=Long.MAX_VALUE) {
            val wait=nextChange-now
            postInvalidateDelayed((wait/playback.playbackParameters.speed).toLong().coerceIn(12,500))
        }
    }
}
