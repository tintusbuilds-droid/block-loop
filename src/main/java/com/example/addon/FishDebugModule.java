package com.example.addon;

import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Messmodul (Version 2): schreibt auf, was der Server beim Angel-Minispiel sendet.
 * Bossbar-Namen werden samt Formatierung (Schriftart, Farbe, Unterelemente) geloggt, aber nur wenn sie sich ändern.
 * Zusätzlich: Display-Entities in der Nähe und neue Entities. Ausgabe: fish-debug.log im Spielordner.
 */
public class FishDebugModule extends Module {
    private static final String[] LOGGED = {
        "actionbar", "title", "subtitle", "bossevent", "systemchat", "playerchat", "addentity"
    };
    private static final int MAX_ENTITY_LINES = 3000;

    private final Map<String, Integer> counts = new ConcurrentHashMap<>();
    private final Map<String, String> lastBoss = new ConcurrentHashMap<>();
    private volatile Path file;
    private volatile long tick;
    private volatile int entityLines;

    public FishDebugModule() {
        super(AddonTemplate.FISH_CATEGORY, "fish-debug",
            "Schreibt auf, was der Server beim Angel-Minispiel sendet (Datei fish-debug.log im Spielordner).");
    }

    @Override
    public void onActivate() {
        file = FabricLoader.getInstance().getGameDir().resolve("fish-debug.log");
        tick = 0;
        entityLines = 0;
        counts.clear();
        lastBoss.clear();
        write("=== Start v2 ===");
        info("Schreibe nach: %s", file.toString());
    }

    @Override
    public void onDeactivate() {
        flushCounts();
        write("=== Ende ===");
        info("Fertig. Datei: %s", file == null ? "?" : file.toString());
    }

    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        Packet<?> packet = event.packet;
        String name = packet.getClass().getSimpleName();
        counts.merge(name, 1, Integer::sum);

        if (packet instanceof ClientboundSetEntityDataPacket data) {
            logDisplayData(data);
            return;
        }

        String lower = name.toLowerCase();
        for (String key : LOGGED) {
            if (!lower.contains(key)) continue;

            String desc = describe(packet, 3);
            if (lower.contains("bossevent")) {
                int k = desc.indexOf("operation=");
                String id = k > 0 ? desc.substring(0, k) : desc;
                if (desc.equals(lastBoss.get(id))) return;
                lastBoss.put(id, desc);
            }
            write("t=" + tick + " " + name + " " + escape(desc, 6000));
            break;
        }
    }

    private void logDisplayData(ClientboundSetEntityDataPacket data) {
        try {
            if (entityLines >= MAX_ENTITY_LINES || mc.level == null || mc.player == null) return;
            Entity entity = mc.level.getEntity(data.id());
            if (!(entity instanceof Display) || entity.distanceToSqr(mc.player) > 100.0) return;
            entityLines++;
            write("t=" + tick + " DisplayData id=" + data.id() + " type=" + entity.getType()
                + " " + escape(describe(data, 4), 3000));
        } catch (Throwable ignored) {
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        tick++;
        if (tick % 20 == 0) flushCounts();
    }

    private void flushCounts() {
        if (counts.isEmpty()) return;
        StringBuilder sb = new StringBuilder("COUNTS t=").append(tick).append(": ");
        for (Map.Entry<String, Integer> entry : new TreeMap<>(counts).entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue()).append(' ');
        }
        counts.clear();
        write(sb.toString());
    }

    private String describe(Object o, int depth) {
        if (o == null) return "null";
        if (o instanceof Component c) return "\"" + c.getString() + "\" <" + c + ">";
        if (o instanceof CharSequence || o instanceof Number || o instanceof Boolean
            || o instanceof Enum<?> || o instanceof UUID) return String.valueOf(o);
        if (o instanceof Iterable<?> iterable) {
            StringBuilder sb = new StringBuilder("[");
            int n = 0;
            for (Object item : iterable) {
                if (n++ >= 40) break;
                sb.append(describe(item, depth - 1)).append("; ");
            }
            return sb.append(']').toString();
        }
        if (o.getClass().getName().startsWith("java.") || o.getClass().getName().startsWith("org.joml")) {
            return String.valueOf(o);
        }
        if (depth <= 0) return o.getClass().getSimpleName() + "(" + o + ")";

        StringBuilder sb = new StringBuilder(o.getClass().getSimpleName()).append('{');
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    sb.append(f.getName()).append('=').append(describe(f.get(o), depth - 1)).append(", ");
                } catch (Throwable ignored) {
                }
            }
        }
        return sb.append('}').toString();
    }

    private static String escape(String s, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char ch = s.charAt(i);
            if (ch < 32 || ch > 126) sb.append(String.format("\\u%04X", (int) ch));
            else sb.append(ch);
        }
        return sb.toString();
    }

    private synchronized void write(String line) {
        Path target = file;
        if (target == null) return;
        try {
            Files.writeString(target, line + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }
}
