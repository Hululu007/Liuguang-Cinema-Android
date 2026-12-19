package cn.liuguang.cinema

import cn.liuguang.cinema.data.ChoiceRecord
import cn.liuguang.cinema.data.Vault
import kotlinx.coroutines.runBlocking
import org.junit.rules.ExternalResource

/** Restore the exact local settings even when setup, an assertion or a return interrupts a test. */
class PlaybackTestSettings : ExternalResource() {
    private var source: Vault? = null
    private val original = mutableMapOf<String, () -> Unit>()
    internal fun remember(vault: Vault, name: String) {
        val id = ChoiceRecord.key(name)
        original.getOrPut(id) {
            if (id in Vault.preferences) vault.checkpointForTest(id)
            else {
                val old = vault.string(name)
                val restore: () -> Unit = { if (old != vault.string(name)) vault.put(name,old) }
                restore
            }
        }
    }

    internal fun restore() {
        original.values.forEach { it() }
        original.clear()
    }

    fun set(vault: Vault, vararg settings: Pair<String, Any>) {
        check(source == null || source === vault)
        source = vault
        for ((name, value) in settings) {
            remember(vault,name)
            vault.put(name, value)
        }
    }

    override fun after() {
        val vault = source ?: return
        restore()
        runBlocking { vault.flush() }
    }
}
