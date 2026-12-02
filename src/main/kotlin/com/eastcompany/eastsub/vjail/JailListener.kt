package com.eastcompany.eastsub.vjail

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.FoodLevelChangeEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerCommandSendEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent

class JailListener(private val plugin: Vjail) : Listener {

    // ---- ブロック破壊・設置の禁止 ----

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBreak(e: BlockBreakEvent) {
        if (plugin.isJailed(e.player)) e.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPlace(e: BlockPlaceEvent) {
        if (plugin.isJailed(e.player)) e.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEmpty(e: PlayerBucketEmptyEvent) {
        if (plugin.isJailed(e.player)) e.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketFill(e: PlayerBucketFillEvent) {
        if (plugin.isJailed(e.player)) e.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onHangingBreak(e: HangingBreakByEntityEvent) {
        val remover = e.remover
        if (remover is Player && plugin.isJailed(remover)) e.isCancelled = true
    }

    // ---- 無敵 ----

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDamage(e: EntityDamageEvent) {
        val p = e.entity as? Player ?: return
        if (!plugin.isJailed(p)) return
        e.isCancelled = true
        if (e.cause == EntityDamageEvent.DamageCause.VOID) {
            p.teleportAsync(plugin.spawnFor(p))
        }
    }

    /** 隔離中プレイヤーが他人を攻撃するのも禁止 */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onAttack(e: EntityDamageByEntityEvent) {
        val damager = when (val d = e.damager) {
            is Player -> d
            is Projectile -> d.shooter as? Player
            else -> null
        } ?: return
        if (plugin.isJailed(damager)) e.isCancelled = true
    }

    @EventHandler(ignoreCancelled = true)
    fun onFood(e: FoodLevelChangeEvent) {
        val p = e.entity as? Player ?: return
        if (plugin.isJailed(p) && e.foodLevel < p.foodLevel) e.isCancelled = true
    }

    // ---- 死んでも同じ座標へ ----

    @EventHandler
    fun onDeath(e: PlayerDeathEvent) {
        if (!plugin.isJailed(e.player)) return
        e.keepInventory = true
        e.drops.clear()
        e.keepLevel = true
        e.droppedExp = 0
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onRespawn(e: PlayerRespawnEvent) {
        if (plugin.isJailed(e.player)) e.respawnLocation = plugin.spawnFor(e.player)
    }

    // ---- 奈落対策・隔離地点から離れたら戻す ----

    @EventHandler(ignoreCancelled = true)
    fun onMove(e: PlayerMoveEvent) {
        val p = e.player
        if (!plugin.isJailed(p)) return
        if (p.uniqueId in plugin.pending) return // まだ隔離地点へ送る前
        val spot = plugin.spawnFor(p)
        val tooLow = e.to.y < plugin.config.getDouble("void-y", -70.0)
        val max = plugin.config.getDouble("max-distance", 3.0)
        val tooFar = max > 0 && (e.to.world != spot.world || e.to.distanceSquared(spot) > max * max)
        if (!tooLow && !tooFar) return
        p.fallDistance = 0f
        p.teleportAsync(spot)
        if (tooFar && !tooLow) p.sendActionBar(Component.text("隔離地点から離れることはできません。", NamedTextColor.RED))
    }

    // ---- ゲームモード固定 (F3+F4 などコマンド以外の変更も止める) ----

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onGameMode(e: PlayerGameModeChangeEvent) {
        if (plugin.isJailed(e.player) && e.newGameMode != GameMode.ADVENTURE) e.isCancelled = true
    }

    // ---- コマンド停止 ----

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onCommand(e: PlayerCommandPreprocessEvent) {
        if (!plugin.isJailed(e.player)) return
        // "/minecraft:tp a b" -> "tp"
        val label = e.message.removePrefix("/").substringBefore(' ').substringAfter(':').lowercase()
        val allowed = plugin.config.getStringList("allowed-commands").map { it.lowercase().removePrefix("/") }
        if (label in allowed) return
        e.isCancelled = true
        e.player.sendMessage(Component.text("隔離中はコマンドを使用できません。", NamedTextColor.RED))
    }

    /** 隔離中はタブ補完にも禁止コマンドを出さない */
    @EventHandler
    fun onCommandSend(e: PlayerCommandSendEvent) {
        if (!plugin.isJailed(e.player)) return
        val allowed = plugin.config.getStringList("allowed-commands").map { it.lowercase().removePrefix("/") }
        e.commands.removeIf { it.substringAfter(':').lowercase() !in allowed }
    }

    /** 前回隔離されていた人は、Velocity からの通知が届く前から制限する */
    @EventHandler(priority = EventPriority.LOWEST)
    fun onJoin(e: PlayerJoinEvent) {
        plugin.preJail(e.player)
    }

    @EventHandler
    fun onQuit(e: PlayerQuitEvent) {
        plugin.jailed.remove(e.player.uniqueId)
        plugin.pending.remove(e.player.uniqueId)
    }
}
