package com.voidclient.mixin;

import com.voidclient.module.Modules;
import com.voidclient.module.world.NewChunksModule;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ChunkDeltaUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.WorldTimeUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.WorldEventS2CPacket;
import net.minecraft.network.packet.s2c.play.PlaySoundS2CPacket;
import net.minecraft.network.packet.s2c.play.EntityDamageS2CPacket;
import net.minecraft.network.packet.s2c.play.EntityStatusS2CPacket;
import com.voidclient.module.combat.DeathRecapModule;
import com.voidclient.module.world.EventLocatorModule;
import com.voidclient.util.TickRate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * New Chunks: watches block updates the server sends. Injected at TAIL so it only runs on the
 * client thread (the handlers re-schedule themselves from the network thread first).
 */
@Mixin(ClientPlayNetworkHandler.class)
public abstract class ClientPlayNetworkHandlerMixin {
    /** Player Finder (activity radar): HEAD on the client thread, so the old block is still in the world. */
    @Inject(method = "onBlockUpdate", at = @At("HEAD"), require = 0)
    private void voidclient$blockUpdateBefore(BlockUpdateS2CPacket packet, CallbackInfo ci) {
        var finder = finderOnClientThread();
        if (finder != null) finder.onBlockChange(packet.getPos(), net.minecraft.client.MinecraftClient.getInstance().world.getBlockState(packet.getPos()), packet.getState());
    }

    @Inject(method = "onChunkDeltaUpdate", at = @At("HEAD"), require = 0)
    private void voidclient$deltaUpdateBefore(ChunkDeltaUpdateS2CPacket packet, CallbackInfo ci) {
        var finder = finderOnClientThread();
        if (finder == null) return;
        var world = net.minecraft.client.MinecraftClient.getInstance().world;
        packet.visitUpdates((pos, state) -> finder.onBlockChange(pos.toImmutable(), world.getBlockState(pos), state));
    }

    private static com.voidclient.module.utility.PlayerFinderModule finderOnClientThread() {
        var mc = net.minecraft.client.MinecraftClient.getInstance();
        // the handlers run twice: first on the network thread (which reschedules), then on the client thread
        if (!mc.isOnThread() || mc.world == null) return null;
        var finder = Modules.get(com.voidclient.module.utility.PlayerFinderModule.class);
        return finder != null && finder.isEnabled() ? finder : null;
    }

    @Inject(method = "onBlockUpdate", at = @At("TAIL"))
    private void voidclient$blockUpdate(BlockUpdateS2CPacket packet, CallbackInfo ci) {
        com.voidclient.flight.VoxelWorld.onBlockChange(packet.getPos());
        NewChunksModule newChunks = Modules.get(NewChunksModule.class);
        if (newChunks != null && newChunks.isEnabled()) newChunks.onBlockUpdate(packet.getPos(), packet.getState());
    }

    @Inject(method = "onChunkDeltaUpdate", at = @At("TAIL"))
    private void voidclient$deltaUpdate(ChunkDeltaUpdateS2CPacket packet, CallbackInfo ci) {
        packet.visitUpdates((pos, state) -> com.voidclient.flight.VoxelWorld.onBlockChange(pos));
        NewChunksModule newChunks = Modules.get(NewChunksModule.class);
        if (newChunks != null && newChunks.isEnabled()) packet.visitUpdates(newChunks::onBlockUpdate);
    }

    /** The server sends the world time once per second (20 ticks): used to estimate TPS. */
    @Inject(method = "onWorldTimeUpdate", at = @At("TAIL"))
    private void voidclient$tickRate(WorldTimeUpdateS2CPacket packet, CallbackInfo ci) {
        TickRate.onTimeUpdate();
    }

    /** Event Locator: global world events (wither spawn, dragon death, end portal) carry exact coordinates. */
    @Inject(method = "onWorldEvent", at = @At("TAIL"))
    private void voidclient$worldEvent(WorldEventS2CPacket packet, CallbackInfo ci) {
        EventLocatorModule locator = Modules.get(EventLocatorModule.class);
        if (locator != null && locator.isEnabled()) locator.onWorldEvent(packet.getEventId(), packet.getPos(), packet.isGlobal());
    }

    /** Event Locator: positioned sounds (lightning, explosions, raids). */
    @Inject(method = "onPlaySound", at = @At("TAIL"))
    private void voidclient$sound(PlaySoundS2CPacket packet, CallbackInfo ci) {
        var fish = Modules.get(com.voidclient.module.utility.AutoFishModule.class);
        if (fish != null && fish.isEnabled()) fish.onSound(packet.getSound().value().id().toString(), packet.getX(), packet.getY(), packet.getZ());
        EventLocatorModule locator = Modules.get(EventLocatorModule.class);
        if (locator != null && locator.isEnabled()) {
            locator.onSound(packet.getSound().value().id().toString(), packet.getX(), packet.getY(), packet.getZ());
        }
    }

    /** Death Recap: every hit you take (type, attacker, direct source). TAIL = client thread. */
    @Inject(method = "onEntityDamage", at = @At("TAIL"), require = 0)
    private void voidclient$damage(EntityDamageS2CPacket packet, CallbackInfo ci) {
        DeathRecapModule recap = Modules.get(DeathRecapModule.class);
        if (recap != null && recap.isEnabled()) recap.onDamage(packet.entityId(), packet.sourceType(), packet.sourceCauseId(), packet.sourceDirectId());
    }

    /** Death Recap: entity status 35 on the local player = a totem of undying popped. */
    @Inject(method = "onEntityStatus", at = @At("TAIL"), require = 0)
    private void voidclient$status(EntityStatusS2CPacket packet, CallbackInfo ci) {
        var mc = net.minecraft.client.MinecraftClient.getInstance();
        if (packet.getStatus() != 35 || mc.world == null || mc.player == null || !mc.isOnThread()) return;
        if (packet.getEntity(mc.world) != mc.player) {
            var notifier = Modules.get(com.voidclient.module.utility.NotifierModule.class);
            if (notifier != null && notifier.isEnabled()) notifier.onTotemPop(packet.getEntity(mc.world));
            return;
        }
        com.voidclient.program.ProgramManager.onTotemPop();
        DeathRecapModule recap = Modules.get(DeathRecapModule.class);
        if (recap != null && recap.isEnabled()) recap.onTotemPop();
    }

    @org.spongepowered.asm.mixin.Unique
    private net.minecraft.util.math.Vec3d voidclient$beforeSetback;

    /** Elytra Fly > Server Limit: where we were before the server moved us (client thread only). */
    @Inject(method = "onPlayerPositionLook", at = @At("HEAD"), require = 0)
    private void voidclient$beforeSetback(net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket packet, CallbackInfo ci) {
        var mc = net.minecraft.client.MinecraftClient.getInstance();
        voidclient$beforeSetback = mc.isOnThread() && mc.player != null ? mc.player.getEntityPos() : null;
    }

    /** Elytra Fly > Server Limit: a position correction from the server (setback). */
    @Inject(method = "onPlayerPositionLook", at = @At("TAIL"), require = 0)
    private void voidclient$setback(net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket packet, CallbackInfo ci) {
        var mc = net.minecraft.client.MinecraftClient.getInstance();
        if (!mc.isOnThread() || mc.player == null || voidclient$beforeSetback == null) return;
        var fly = Modules.get(com.voidclient.module.movement.ElytraFlyModule.class);
        if (fly != null) fly.onSetback(voidclient$beforeSetback, mc.player.getEntityPos());
        voidclient$beforeSetback = null;
    }
}
