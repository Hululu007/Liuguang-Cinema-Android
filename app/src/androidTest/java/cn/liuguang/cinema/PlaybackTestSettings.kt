package cn.liuguang.cinema

import cn.liuguang.cinema.data.Vault
import kotlinx.coroutines.runBlocking
import org.junit.rules.ExternalResource

/** Restore the exact local settings even when setup, an assertion or a return interrupts a test. */
class PlaybackTestSettings : ExternalResource() {
    private var source: Vault? = null
    private val original = mutableMapOf<String, String>()

    fun set(vault: Vault, vararg settings: Pair<String, Any>) {
        check(source == null || source === vault)
        source = vault
        for ((name, value) in settings) {
            check(name !in Vault.preferences) // Sync timestamps must not be changed by a local fixture.
            original.getOrPut(name) { vault.string(name) }
            vault.put(name, value)
        }
    }

    override fun after() {
        val vault = source ?: return
        original.forEach { (name, value) -> vault.put(name, value) }
        runBlocking { vault.flush() }
    }
}
