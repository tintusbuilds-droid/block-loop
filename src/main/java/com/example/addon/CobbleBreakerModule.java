package com.example.addon;

import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringListSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Cobble Breaker: Linien werden wie mit dem WorldEdit-Holzbeil markiert (Linksklick = Start, Rechtsklick = Ende).
 * Die Linie ist nur der Laufweg: Er läuft sie von Start bis Ende ab, mit Sprint und dauerhaft gehaltenem Linksklick.
 * Eine einstellbare Schrittliste bestimmt den Ablauf, z. B.:
 *
 *   break 1          Linie 1 von Start bis Ende ablaufen (Sprint + Linksklick gehalten)
 *   wait 2           ca. 2 Sekunden warten (plus Zufallsversatz)
 *   /home cobble     Befehl senden
 *   wait 1
 *
 * Danach fängt er wieder von vorne an.
 */
public class CobbleBreakerModule extends Module {
    private static final int LINES = 4;

    private final BlockPos[] starts = new BlockPos[LINES];
    private final BlockPos[] ends = new BlockPos[LINES];

    private final SettingGroup sgSelect = settings.getDefaultGroup();
    private final SettingGroup sgRun = settings.createGroup("Ablauf");

    private final Setting<Boolean> wandEnabled;
    private final Setting<net.minecraft.world.item.Item> wandItem;
    private final Setting<Integer> selectedLine;
    private final Setting<Keybind> nextLineKey;
    private final Setting<List<String>> savedLines;

    private final Setting<List<String>> steps;
    private final Setting<Keybind> runKey;
    private final Setting<Double> waitOffset;
    private final Setting<Double> stepDelay;
    private final Setting<Boolean> sprint;
    private final Setting<Double> stuckTimeout;
    private final Setting<Boolean> loop;
    private final Setting<Boolean> chatInfo;

    private boolean writing;

    // Ablauf
    private long tick;
    private boolean running;
    private List<String> queue = new ArrayList<>();
    private int index;
    private long waitUntil;

    // Eine Linie ablaufen (Schritt "break")
    private boolean walking;
    private int lineIndex;
    private int phase; // 0 = zum Start gehen, 1 = Linie ablaufen
    private double lastProgress;
    private long lastProgressTick;

    public CobbleBreakerModule() {
        super(AddonTemplate.COBBLE_CATEGORY, "cobble-breaker",
            "Markiere Linien mit dem Holzbeil (links = Start, rechts = Ende). Er läuft sie mit Sprint und gehaltenem Linksklick ab.");

        wandEnabled = sgSelect.add(new BoolSetting.Builder()
            .name("wand")
            .description("Markieren mit Links-/Rechtsklick, solange du das Wand-Item in der Hand hältst.")
            .defaultValue(true)
            .build());

        wandItem = sgSelect.add(new ItemSetting.Builder()
            .name("wand-item")
            .description("Item zum Markieren. Links-/Rechtsklick damit wird abgefangen und baut/benutzt nichts.")
            .defaultValue(Items.WOODEN_AXE)
            .build());

        selectedLine = sgSelect.add(new IntSetting.Builder()
            .name("selected-line")
            .description("Welche Linie (1-4) gerade markiert wird.")
            .defaultValue(1)
            .min(1)
            .max(LINES)
            .sliderRange(1, LINES)
            .build());

        nextLineKey = sgSelect.add(new KeybindSetting.Builder()
            .name("next-line")
            .description("Wechselt zur nächsten Linie (1 -> 2 -> 3 -> 4 -> 1).")
            .defaultValue(Keybind.none())
            .action(this::nextLine)
            .build());

        savedLines = sgSelect.add(new StringListSetting.Builder()
            .name("saved-lines")
            .description("Gespeicherte Linien (Start | Ende). Löschen leert die Markierung.")
            .defaultValue(new ArrayList<>())
            .onChanged(list -> {
                if (!writing) loadLines();
            })
            .build());

        steps = sgRun.add(new StringListSetting.Builder()
            .name("steps")
            .description("Schritte der Reihe nach: break N (Linie N ablaufen), wait Sekunden, /befehl. Danach von vorne.")
            .defaultValue(new ArrayList<>(List.of("break 1", "wait 2", "/home cobble", "wait 1")))
            .build());

        runKey = sgRun.add(new KeybindSetting.Builder()
            .name("start-stop")
            .description("Startet bzw. stoppt den Ablauf.")
            .defaultValue(Keybind.none())
            .action(this::toggleRun)
            .build());

        sprint = sgRun.add(new BoolSetting.Builder()
            .name("sprint")
            .description("Beim Ablaufen der Linie sprinten.")
            .defaultValue(true)
            .build());

        waitOffset = sgRun.add(new DoubleSetting.Builder()
            .name("wait-offset")
            .description("Zufälliger Versatz: zu jedem wait kommen 0 bis X Sekunden dazu.")
            .defaultValue(0.5)
            .min(0.0)
            .max(10.0)
            .sliderRange(0.0, 5.0)
            .build());

        stepDelay = sgRun.add(new DoubleSetting.Builder()
            .name("step-delay")
            .description("Kurze Pause in Sekunden nach jedem Befehl.")
            .defaultValue(0.3)
            .min(0.0)
            .max(5.0)
            .sliderRange(0.0, 3.0)
            .build());

        stuckTimeout = sgRun.add(new DoubleSetting.Builder()
            .name("stuck-timeout")
            .description("Kommt er so lange (Sekunden) nicht voran, wird die Linie abgebrochen. 0 = aus.")
            .defaultValue(10.0)
            .min(0.0)
            .max(120.0)
            .sliderRange(0.0, 60.0)
            .build());

        loop = sgRun.add(new BoolSetting.Builder()
            .name("loop")
            .description("Nach dem letzten Schritt wieder von vorne anfangen.")
            .defaultValue(true)
            .build());

        chatInfo = sgRun.add(new BoolSetting.Builder()
            .name("chat-info")
            .description("Meldungen im Chat anzeigen.")
            .defaultValue(true)
            .build());
    }

    @Override
    public void onActivate() {
        loadLines();
        running = false;
        walking = false;
        tick = 0;
    }

    @Override
    public void onDeactivate() {
        stopRun();
    }

    // ---- Markieren (WorldEdit-Stil) ----

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        if (mc.player == null || mc.options == null || !wandEnabled.get()) return;
        if (mc.player.getMainHandItem().getItem() != wandItem.get()) return;

        boolean left = false;
        boolean right = false;
        while (mc.options.keyAttack.consumeClick()) left = true;
        while (mc.options.keyUse.consumeClick()) right = true;
        if (!left && !right) return;

        if (!(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) {
            info("Kein Block angesehen.");
            return;
        }

        BlockPos pos = hit.getBlockPos().immutable();
        int line = selectedLine.get() - 1;
        if (left) {
            starts[line] = pos;
            info("Linie %d: Start gesetzt %s.", line + 1, pos.toShortString());
        }
        if (right) {
            ends[line] = pos;
            info("Linie %d: Ende gesetzt %s.", line + 1, pos.toShortString());
        }
        if (starts[line] != null && ends[line] != null) {
            info("Linie %d: %d Blöcke lang.", line + 1, buildCells(starts[line], ends[line]).size());
        }
        writeLines();
    }

    public void nextLine() {
        int next = selectedLine.get() % LINES + 1;
        selectedLine.set(next);
        info("Aktive Linie: %d.", next);
    }

    // ---- Anzeige ----

    @EventHandler
    private void onRender3d(Render3DEvent event) {
        for (int i = 0; i < LINES; i++) {
            boolean active = i == selectedLine.get() - 1;
            if (starts[i] != null) {
                event.renderer.box(starts[i], new SettingColor(0, 255, 0, 0), new SettingColor(0, 255, 0, 255),
                    ShapeMode.Lines, 0);
            }
            if (ends[i] != null) {
                event.renderer.box(ends[i], new SettingColor(255, 0, 0, 0), new SettingColor(255, 0, 0, 255),
                    ShapeMode.Lines, 0);
            }
            if (active && starts[i] != null && ends[i] != null) {
                List<BlockPos> line = buildCells(starts[i], ends[i]);
                int step = Math.max(1, line.size() / 300);
                for (int k = 1; k < line.size() - 1; k += step) {
                    event.renderer.box(line.get(k), new SettingColor(0, 200, 255, 0), new SettingColor(0, 200, 255, 120),
                        ShapeMode.Lines, 0);
                }
            }
        }
    }

    // ---- Ablauf ----

    public void toggleRun() {
        if (running) {
            stopRun();
            if (chatInfo.get()) info("Cobble Breaker gestoppt.");
            return;
        }
        queue = new ArrayList<>(steps.get());
        if (queue.isEmpty()) {
            info("Die Schrittliste ist leer.");
            return;
        }
        index = 0;
        walking = false;
        waitUntil = tick;
        running = true;
        if (chatInfo.get()) info("Cobble Breaker gestartet (%d Schritte).", queue.size());
    }

    private void stopRun() {
        releaseKeys();
        running = false;
        walking = false;
    }

    private void releaseKeys() {
        if (mc.options == null) return;
        mc.options.keyUp.setDown(false);
        mc.options.keySprint.setDown(false);
        mc.options.keyAttack.setDown(false);
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        tick++;
        LocalPlayer player = mc.player;
        if (!running || player == null || mc.level == null) return;
        if (tick < waitUntil) return;

        if (walking) {
            tickWalk(player);
            return;
        }

        if (index >= queue.size()) {
            if (loop.get()) {
                index = 0;
                waitUntil = tick + 20;
                if (chatInfo.get()) info("Von vorne.");
            } else {
                if (chatInfo.get()) info("Fertig.");
                stopRun();
            }
            return;
        }

        if (execute(queue.get(index).trim())) index++;
    }

    /** true = weiter zum nächsten Schritt, false = Schritt läuft noch (break). */
    private boolean execute(String line) {
        if (line.isEmpty() || line.startsWith("#")) return true;

        String lower = line.toLowerCase(Locale.ROOT);

        if (line.startsWith("/")) {
            if (chatInfo.get()) info("Befehl: %s", line);
            mc.player.connection.sendCommand(line.substring(1));
            waitUntil = tick + Math.round(stepDelay.get() * 20.0);
            return true;
        }

        if (lower.startsWith("wait")) {
            String number = line.substring(4).replace(":", "").replace(',', '.').trim();
            try {
                double seconds = Double.parseDouble(number);
                seconds += ThreadLocalRandom.current().nextDouble() * waitOffset.get();
                waitUntil = tick + Math.round(seconds * 20.0);
                if (chatInfo.get()) info("Warte %.1f s.", seconds);
            } catch (NumberFormatException e) {
                info("Ungültige Wartezeit: %s", line);
            }
            return true;
        }

        int prefix = lower.startsWith("break") ? 5 : lower.startsWith("walk") ? 4 : lower.startsWith("run") ? 3 : 0;
        if (prefix > 0) {
            String number = line.substring(prefix).replace(":", "").trim();
            int lineNumber = 1;
            if (!number.isEmpty()) {
                try {
                    lineNumber = Integer.parseInt(number);
                } catch (NumberFormatException e) {
                    info("Ungültige Linie: %s", line);
                    return true;
                }
            }
            return !startWalk(lineNumber);
        }

        info("Unbekannter Schritt: %s", line);
        return true;
    }

    // ---- Eine Linie ablaufen ----

    /** true = Ablaufen gestartet (Schritt läuft weiter), false = Linie fehlt (Schritt wird übersprungen). */
    private boolean startWalk(int lineNumber) {
        int i = lineNumber - 1;
        if (i < 0 || i >= LINES || starts[i] == null || ends[i] == null) {
            info("Linie %d ist nicht vollständig markiert -> Schritt übersprungen.", lineNumber);
            waitUntil = tick + 20;
            return false;
        }

        lineIndex = i;
        phase = 0;
        lastProgress = 0.0;
        lastProgressTick = tick;
        walking = true;
        if (chatInfo.get()) info("Linie %d: ablaufen.", lineNumber);
        return true;
    }

    private void tickWalk(LocalPlayer player) {
        BlockPos a = starts[lineIndex];
        BlockPos b = ends[lineIndex];

        double ax = a.getX() + 0.5;
        double az = a.getZ() + 0.5;
        double bx = b.getX() + 0.5;
        double bz = b.getZ() + 0.5;
        double dx = bx - ax;
        double dz = bz - az;
        double len = Math.sqrt(dx * dx + dz * dz);
        double px = player.getX();
        double pz = player.getZ();

        // Phase 0: erst zum Start der Linie gehen (ohne Abbauen).
        if (phase == 0) {
            double toStart = Math.sqrt((ax - px) * (ax - px) + (az - pz) * (az - pz));
            if (toStart <= 1.0 || len < 0.5) {
                phase = 1;
                lastProgress = 0.0;
                lastProgressTick = tick;
            } else {
                mc.options.keyAttack.setDown(false);
                faceAndWalk(player, ax, az);
                return;
            }
        }

        // Fortschritt entlang der Linie (0 = Start, 1 = Ende).
        double t = len < 0.001 ? 1.0 : ((px - ax) * dx + (pz - az) * dz) / (len * len);
        double toEnd = Math.sqrt((bx - px) * (bx - px) + (bz - pz) * (bz - pz));
        if (t >= 1.0 || toEnd <= 0.8) {
            endWalk();
            return;
        }

        // Zielpunkt etwas weiter vorn auf der Linie, damit er sauber auf der Linie bleibt.
        double ahead = Math.min(1.0, Math.max(0.0, t) + 2.0 / len);
        faceAndWalk(player, ax + dx * ahead, az + dz * ahead);
        mc.options.keyAttack.setDown(true);

        // Kommt er nicht mehr voran, abbrechen.
        double progress = t * len;
        if (progress > lastProgress + 0.3) {
            lastProgress = progress;
            lastProgressTick = tick;
        } else if (stuckTimeout.get() > 0 && tick - lastProgressTick > Math.round(stuckTimeout.get() * 20.0)) {
            if (chatInfo.get()) info("Linie %d: kommt nicht voran -> abgebrochen.", lineIndex + 1);
            endWalk();
        }
    }

    private void faceAndWalk(LocalPlayer player, double tx, double tz) {
        double dx = tx - player.getX();
        double dz = tz - player.getZ();
        float targetYaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0f;
        float diff = Mth.wrapDegrees(targetYaw - player.getYRot());
        float step = Math.max(-30.0f, Math.min(30.0f, diff));
        player.setYRot(player.getYRot() + step);

        mc.options.keyUp.setDown(true);
        mc.options.keySprint.setDown(sprint.get());
    }

    private void endWalk() {
        releaseKeys();
        walking = false;
        index++;
        if (chatInfo.get()) info("Linie %d fertig.", lineIndex + 1);
    }

    /** Alle Blöcke zwischen Start und Ende (gerade Linie, beide Enden eingeschlossen). */
    private List<BlockPos> buildCells(BlockPos a, BlockPos b) {
        int dx = b.getX() - a.getX();
        int dy = b.getY() - a.getY();
        int dz = b.getZ() - a.getZ();
        int n = Math.min(2000, Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))));

        List<BlockPos> out = new ArrayList<>();
        BlockPos last = null;
        for (int k = 0; k <= n; k++) {
            double t = n == 0 ? 0.0 : (double) k / n;
            BlockPos p = new BlockPos(
                (int) Math.round(a.getX() + dx * t),
                (int) Math.round(a.getY() + dy * t),
                (int) Math.round(a.getZ() + dz * t));
            if (!p.equals(last)) {
                out.add(p);
                last = p;
            }
        }
        return out;
    }

    // ---- Speichern / Laden ----

    private void writeLines() {
        List<String> stored = savedLines.get();
        writing = true;
        stored.clear();
        for (int i = 0; i < LINES; i++) {
            stored.add((starts[i] == null ? "-" : starts[i].toShortString()) + " | "
                + (ends[i] == null ? "-" : ends[i].toShortString()));
        }
        savedLines.onChanged();
        writing = false;
    }

    private void loadLines() {
        for (int i = 0; i < LINES; i++) {
            starts[i] = null;
            ends[i] = null;
        }
        List<String> stored = savedLines.get();
        for (int i = 0; i < LINES && i < stored.size(); i++) {
            String[] parts = stored.get(i).split("\\|");
            if (parts.length < 2) continue;
            starts[i] = parsePos(parts[0]);
            ends[i] = parsePos(parts[1]);
        }
    }

    private BlockPos parsePos(String text) {
        String[] parts = text.trim().replace(" ", "").split(",");
        if (parts.length < 3) return null;
        try {
            return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
