package com.example.addon;

import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;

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

/**
 * Messmodul: schreibt auf, was der Server beim Angel-Minispiel sendet (Actionbar, Titel, Bossbars,
 * Chat) und zählt alle Pakettypen pro Sekunde. Ausgabe: fish-debug.log im Spielordner.
 */
public class FishDebugModule extends Module {
    private static final String[] LOGGED = {
        "actionbar", "title", "subtitle", "bossevent", "systemchat", "playerchat"
    };

    private final Map<String, Integer> counts = new TreeMap<>();
    private Path file;
    private long tick;

    public FishDebugModule() {
        super(AddonTemplate.FISH_CATEGORY, "fish-debug",
            "Schreibt auf, was der Server beim Angel-Minispiel sendet (Datei fish-debug.log im Spielordner).");
    }

    @Override
    public void onActivate() {
        file = FabricLoader.getInstance().getGameDir().resolve("fish-debug.log");
        tick = 0;
        counts.clear();
        write("=== Start ===");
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

        String lower = name.toLowerCase();
        for (String key : LOGGED) {
            if (lower.contains(key)) {
                write("t=" + tick + " " + name + " " + escape(describe(packet, 3)));
                break;
            }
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
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue()).append(' ');
        }
        counts.clear();
        write(sb.toString());
    }

    private String describe(Object o, int depth) {
        if (o == null) return "null";
        if (o instanceof Component c) return "\"" + c.getString() + "\"";
        if (o instanceof CharSequence || o instanceof Number || o instanceof Boolean
            || o instanceof Enum<?> || o instanceof UUID) return String.valueOf(o);
        if (depth <= 0) return o.getClass().getSimpleName();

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

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 2000; i++) {
            char ch = s.charAt(i);
            if (ch < 32 || ch > 126) sb.append(String.format("\\u%04X", (int) ch));
            else sb.append(ch);
        }
        return sb.toString();
    }

    private void write(String line) {
        if (file == null) return;
        try {
            Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }
}
