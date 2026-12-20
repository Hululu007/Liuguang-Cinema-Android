package cn.liuguang.cinema.link

import org.json.JSONObject

/** Wire bits name the endpoints, so "send" on one device is "receive" on the other. */
internal enum class SyncDirection(val bits: Int, val title: String, val hint: String) {
    NONE(0, "同步已暂停", "请选择同步方向。"),
    PHONE_TO_COMPUTER(1, "手机 → 电脑", "只更新电脑，手机上的数据保持原样。"),
    COMPUTER_TO_PHONE(2, "电脑 → 手机", "只更新手机，电脑上的数据保持原样。"),
    BOTH(3, "双向同步", "双方都允许时，两台设备都能接收更新。");

    companion object {
        val choices = listOf(PHONE_TO_COMPUTER, COMPUTER_TO_PHONE, BOTH)
        fun from(bits: Int?) = choices.firstOrNull { it.bits == bits } ?: NONE
    }
}

internal data class SyncOptions(val scopes: Int = 0, val direction: SyncDirection = SyncDirection.BOTH) {
    init { require(scopes in 0..ALL) }

    // One encrypted, atomic setting. Legacy readers see zero rather than broadening a one-way grant.
    fun encode() = if (direction == SyncDirection.BOTH) scopes.toString() else "v2:${direction.bits}:$scopes"

    fun authorize(auth: JSONObject, directional: Boolean, progress: Boolean = false) {
        val allowed = direction != SyncDirection.NONE && (directional || direction == SyncDirection.BOTH)
        auth.put("scopes", if (allowed) scopes else 0)
        if (directional) auth.put("syncDirection", direction.bits)
        if (progress && directional && allowed && scopes and HISTORY != 0) auth.put("progressSync",true)
    }

    fun agree(ready: JSONObject, directional: Boolean, progress: Boolean = false): SyncGrant {
        val chosen = when {
            directional -> SyncDirection.from(ready.opt("syncDirection") as? Int)
            !ready.has("syncDirection") && direction == SyncDirection.BOTH -> SyncDirection.BOTH
            else -> SyncDirection.NONE
        }
        val effective = if (chosen.bits and direction.bits == chosen.bits) chosen else SyncDirection.NONE
        val mask = (ready.opt("scopes") as? Int)?.takeIf {
            effective != SyncDirection.NONE && it in 0..ALL && it and scopes == it
        } ?: 0
        return SyncGrant(mask, effective, legacy = !directional,
            progress = progress && directional && mask and HISTORY != 0 && ready.opt("progressSync") == true)
    }

    companion object {
        // A missing setting on an already paired installation is not fresh consent.
        fun selected(value: String, paired: Boolean) =
            if (value.isEmpty() && !paired) SyncOptions(HISTORY) else decode(value)

        fun decode(value: String): SyncOptions {
            if (value.isEmpty()) return SyncOptions()
            value.toIntOrNull()?.takeIf { it in 0..ALL }?.let { return SyncOptions(it) }
            val parts = value.split(':',limit = 3)
            if (parts.size == 3 && parts[0] == "v2") {
                val direction = SyncDirection.from(parts[1].toIntOrNull())
                val mask = parts[2].toIntOrNull()
                if (direction != SyncDirection.NONE && mask != null && mask in 0..ALL) return SyncOptions(mask, direction)
            }
            return SyncOptions(0, SyncDirection.NONE)
        }
    }
}

internal data class SyncGrant(val scopes: Int, val direction: SyncDirection, val legacy: Boolean,
                              val progress: Boolean = false) {
    val enabled get() = scopes != 0 && direction != SyncDirection.NONE
    val send get() = enabled && direction.bits and SyncDirection.PHONE_TO_COMPUTER.bits != 0
    val receive get() = enabled && direction.bits and SyncDirection.COMPUTER_TO_PHONE.bits != 0

    val history get() = enabled && scopes and HISTORY != 0

    fun checkRequest(frame: JSONObject): Int {
        val recent = frame.has("progress")
        require(!recent || progress && history && !legacy && frame.opt("progress") == true)
        val mask = if (recent) HISTORY else scopes
        require(enabled && frame.opt("scopes") == mask)
        require(if (legacy) !frame.has("syncDirection") else frame.opt("syncDirection") == direction.bits)
        val rows = frame.getJSONArray("rows")
        require(rows.length() <= (if (recent) RECENT_ROWS else MAX_ROWS) && (receive || rows.length() == 0))
        if (recent) for (index in 0 until rows.length()) require(rows.getJSONObject(index).opt("scope") == HISTORY)
        require(!frame.has("skipReplyRows") || frame.opt("skipReplyRows") is Boolean)
        require(send || frame.opt("skipReplyRows") == true)
        return mask
    }
}
