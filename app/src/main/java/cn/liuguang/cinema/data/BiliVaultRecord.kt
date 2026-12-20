package cn.liuguang.cinema.data

import org.json.JSONObject

/** One encrypted record for a single local login. Never include it in preferences or exports. */
internal class BiliVaultRecord(val profile: String = "", val session: String = "", val sync: String = "") {
    private val owner: Long? get() = runCatching { JSONObject(profile).optLong("id") }
        .getOrNull()?.takeIf { it > 0L }

    fun changedOwner(previous: BiliVaultRecord): Boolean =
        session.isNotEmpty() && session == previous.session && profile != previous.profile && owner != previous.owner

    fun withField(name: String, value: String): BiliVaultRecord = when (name) {
        PROFILE -> BiliVaultRecord(value, session, sync).let {
            if (it.changedOwner(this)) BiliVaultRecord(value,session) else it
        }
        SESSION -> BiliVaultRecord(profile,value,sync.takeIf { value.isNotEmpty() && value == session }.orEmpty())
        SYNC -> BiliVaultRecord(profile,session,value)
        else -> error("Unknown account field")
    }

    fun encode(): String = JSONObject().put(PROFILE,profile).put(SESSION,session).put(SYNC,sync).toString()

    companion object {
        const val KEY = "local.bili.account.v1"
        const val PROFILE = "bili.profile"
        const val SESSION = "bili.session"
        const val SYNC = "bili.sync"
        val fields = listOf(PROFILE,SESSION,SYNC)

        fun read(raw: String, legacy: (String) -> String): BiliVaultRecord {
            if (raw.isEmpty()) return BiliVaultRecord(legacy(PROFILE),legacy(SESSION),legacy(SYNC))
            // Never fill a partial or corrupt record with fields from another login.
            val json = JSONObject(raw)
            fun field(name: String) = json.get(name) as String
            return BiliVaultRecord(field(PROFILE),field(SESSION),field(SYNC))
        }
    }
}
