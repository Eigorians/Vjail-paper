package com.eastcompany.eastsub.vjail

import io.papermc.paper.command.brigadier.BasicCommand
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.plugin.messaging.PluginMessageListener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 権限はすべて Velocity 側 (Velocity の LuckPerms) で判定する。
 * このサーバーでは OP が全権限を持ってしまうため、Paper 側では権限チェックをしない。
 */
class Vjail : JavaPlugin(), PluginMessageListener {

    companion object {
        /** Velocity 側と共通のチャンネル */
        const val CHANNEL = "vjail:state"
    }

    /** このサーバーで隔離中のプレイヤー (Velocity からの通知で更新) */
    val jailed: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** 制限はかけたが、まだ隔離地点へのテレポートなどをしていないプレイヤー */
    val pending: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** Velocity から受け取った隔離地点 */
    @Volatile
    var jailLocation: Location? = null

    /** 隔離前のゲームモードを保存するキー */
    val prevGameModeKey = NamespacedKey(this, "prev_gamemode")

    override fun onEnable() {
        saveDefaultConfig()

        server.messenger.registerIncomingPluginChannel(this, CHANNEL, this)
        server.messenger.registerOutgoingPluginChannel(this, CHANNEL)
        server.pluginManager.registerEvents(JailListener(this), this)

        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            event.registrar().register("vjailsetspawn", "隔離地点を現在地に設定し、このサーバーを隔離先にする", SetSpawnCommand(this))
        }

        // /reload などで読み込み直された場合: 前回隔離されていた人はすぐ制限し、Velocity に状態を聞き直す
        server.onlinePlayers.forEach { preJail(it); requestSync(it) }
    }

    /** 前回このサーバーで隔離されていた印 (PDC) があれば、Velocity の返事を待たずに制限をかける */
    fun preJail(player: Player) {
        if (player.persistentDataContainer.has(prevGameModeKey, PersistentDataType.STRING)) {
            jailed.add(player.uniqueId)
            pending.add(player.uniqueId)
        }
    }

    fun requestSync(player: Player) {
        player.sendPluginMessage(this, CHANNEL, "SYNC".toByteArray(Charsets.UTF_8))
    }

    override fun onDisable() {
        server.messenger.unregisterIncomingPluginChannel(this)
        server.messenger.unregisterOutgoingPluginChannel(this)
        jailed.clear()
        pending.clear()
    }

    fun isJailed(player: Player) = jailed.contains(player.uniqueId)

    fun spawnFor(player: Player): Location = jailLocation ?: player.world.spawnLocation

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel != CHANNEL) return
        val parts = String(message, Charsets.UTF_8).split('|')
        when (parts[0]) {
            // JAIL|world|x|y|z|yaw|pitch (地点未設定なら JAIL のみ)
            "JAIL" -> {
                parseLocation(parts.drop(1))?.let { jailLocation = it }
                val newlyJailed = jailed.add(player.uniqueId)
                if (pending.remove(player.uniqueId) || newlyJailed) {
                    // 通知はネットワークスレッドから来ることがあるのでプレイヤーのスケジューラで実行
                    player.scheduler.run(this, { _ -> onJailed(player) }, null)
                }
            }
            "FREE" -> {
                jailed.remove(player.uniqueId)
                pending.remove(player.uniqueId)
                player.scheduler.run(this, { _ -> onFreed(player) }, null)
            }
        }
    }

    private fun onJailed(player: Player) {
        // 隔離前のゲームモードを保存してアドベンチャーに
        val pdc = player.persistentDataContainer
        if (!pdc.has(prevGameModeKey, PersistentDataType.STRING)) {
            pdc.set(prevGameModeKey, PersistentDataType.STRING, player.gameMode.name)
        }
        player.gameMode = GameMode.ADVENTURE
        player.isFlying = false
        player.allowFlight = false

        player.teleportAsync(spawnFor(player))
        player.fireTicks = 0
        player.health = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        player.foodLevel = 20
        player.updateCommands()
        player.sendMessage(Component.text("隔離中です。しばらく頭を冷やしてください。", NamedTextColor.RED))
    }

    private fun onFreed(player: Player) {
        // 隔離前のゲームモードに戻す (隔離中にログアウトして解除された場合もここで戻る)
        val pdc = player.persistentDataContainer
        val prev = pdc.get(prevGameModeKey, PersistentDataType.STRING) ?: return
        pdc.remove(prevGameModeKey)
        runCatching { GameMode.valueOf(prev) }.getOrNull()?.let { player.gameMode = it }
        player.updateCommands()
    }

    private fun parseLocation(p: List<String>): Location? {
        if (p.size < 6) return null
        val world = server.getWorld(p[0]) ?: return null
        return Location(
            world,
            p[1].toDoubleOrNull() ?: return null,
            p[2].toDoubleOrNull() ?: return null,
            p[3].toDoubleOrNull() ?: return null,
            p[4].toFloatOrNull() ?: 0f,
            p[5].toFloatOrNull() ?: 0f,
        )
    }
}

/**
 * /vjailsetspawn : 現在地を Velocity に送り、Velocity が vjail.admin を確認してから保存する。
 * Paper 側では権限チェックしない (OP が全員持ってしまうため)。
 */
class SetSpawnCommand(private val plugin: Vjail) : BasicCommand {
    override fun execute(source: CommandSourceStack, args: Array<String>) {
        val player = source.sender as? Player
        if (player == null) {
            source.sender.sendMessage(Component.text("プレイヤーのみ実行できます。", NamedTextColor.RED))
            return
        }
        val l = player.location
        val msg = listOf("SETJAIL", l.world.name, l.x, l.y, l.z, l.yaw, l.pitch).joinToString("|")
        player.sendPluginMessage(plugin, Vjail.CHANNEL, msg.toByteArray(Charsets.UTF_8))
    }
}
