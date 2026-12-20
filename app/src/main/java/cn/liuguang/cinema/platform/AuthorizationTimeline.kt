package cn.liuguang.cinema.platform

/** Only these local phrases may reach a notification. A repository's message,
 * login response, QR, account name and token are never notification content. */
internal enum class AuthorizationPhase(val label: String, val chip: String, val instruction: String) {
    WAITING("等待扫码","待扫码","扫描当前二维码，核对授权对象"),
    ALBUM("等待扫码","待扫码","在客户端打开「扫一扫」，从相册选图"),
    REPEAT("等待再次扫码","再次扫码","请核对当前二维码，再从相册选图"),
    SITE("等待站点确认","待确认","按站点提示扫码，完成后返回查看"),
    SCANNED("已扫码，等待确认","待确认","请在客户端核对并确认授权"),
    EXCHANGING("正在核对授权","核对中","正在等待服务端返回授权结果"),
    VERIFYING("正在验证账号","验证中","正在向官方服务验证本次登录"),
    SAVING("正在保存登录","保存中","正在将已验证的登录信息保存到本机"),
    RETRYING("网络波动，正在重试","重试中","暂时没有收到响应，正在重新查询"),
    DELAYED("等待服务响应","等待响应","查询仍在进行，可点按返回查看"),
    SITE_CHANGED("站点界面已更新","请查看","点按返回流光影院，查看下一步操作")
}

/** Elapsed time only. Repeated poll results are heartbeats, not requests to
 * repost the same notification. Never infer success from time or foreground. */
internal class AuthorizationTimeline(
    initial: AuthorizationPhase, val started: Long, remainingMs: Long? = null
) {
    data class State(val phase: AuthorizationPhase, val seconds: Int?)

    private val expires = remainingMs?.takeIf { it in 1..180_000L }?.let { started + it }
    private var lastSignal = started
    private var step = initial
    private var retry = false

    private fun rank(phase: AuthorizationPhase): Int = when (phase) {
        AuthorizationPhase.SAVING -> 4
        AuthorizationPhase.VERIFYING -> 3
        AuthorizationPhase.EXCHANGING -> 2
        AuthorizationPhase.SCANNED, AuthorizationPhase.SITE_CHANGED -> 1
        else -> 0
    }

    fun accept(phase: AuthorizationPhase, now: Long) {
        if (now < lastSignal) return
        lastSignal = now
        retry = phase == AuthorizationPhase.RETRYING && rank(step) < 3
        // Waiting after scanned is common while a provider's replicas catch up.
        // Keep the album/second-scan instructions on a generic waiting pulse.
        if (!retry && phase != AuthorizationPhase.DELAYED &&
            (rank(phase) > rank(step) || step == AuthorizationPhase.WAITING)) step = phase
    }

    fun remaining(now: Long): Long? = expires?.takeIf { rank(step) < 2 }?.let { (it-now).coerceAtLeast(0) }

    fun state(now: Long): State {
        val phase = when {
            retry -> AuthorizationPhase.RETRYING
            now - lastSignal >= 12_000L && expires != null && rank(step) < 3 -> AuthorizationPhase.DELAYED
            else -> step
        }
        // The system chronometer handles per-second updates. OEM text needs
        // only occasional changes, with finer steps near a known expiry.
        val seconds = remaining(now)?.let { ms ->
            val quantum = if (ms > 30_000) 15 else 5
            ((ms + quantum * 1000 - 1) / (quantum * 1000)).toInt() * quantum
        }
        return State(phase,seconds)
    }
}
