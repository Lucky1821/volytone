package dev.volytone.api;

import meteordevelopment.meteorclient.events.entity.player.PlayerMoveEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import net.minecraft.client.option.KeyBinding;

/** What the Volytone module asks of its flight logic ({@code dev.volytone.brain.BrainImpl}). */
public interface Brain {
    /** The module was turned on. */
    void activate();

    void deactivate();

    void tick(TickEvent.Pre event);

    void move(PlayerMoveEvent event);

    void packet(PacketEvent.Receive event);

    void render(Render3DEvent event);

    /** A chunk has just come from the server. */
    default void chunk(int chunkX, int chunkZ) {
    }

    /** A block has changed. */
    default void block(int x, int y, int z) {
    }

    /** Should VolytraFly treat this key as physically held? */
    boolean holdingKey(KeyBinding key);

    String infoString();

    String statusLine();

    /** How the long route through the Nether is doing, in one line (null: there is none). */
    String routeLine();

    /** Start or redirect a goto (y == null: land). */
    void go(int x, Integer y, int z);
}
